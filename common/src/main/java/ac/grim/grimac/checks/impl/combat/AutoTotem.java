package ac.grim.grimac.checks.impl.combat;

import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.checks.type.PacketSendListener;
import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityStatus;
import org.jetbrains.annotations.NotNull;

import java.util.function.LongSupplier;


@CheckData(name = "AutoTotem", stableKey = "grim.combat.autototem", description = "Automatically equipped a Totem of Undying into the offhand")
public class AutoTotem extends Check implements PacketReceiveListener, PacketSendListener {

    private static final int ENTITY_STATUS_TOTEM_POP = 35;
    private static final int OFFHAND_SLOT = 45;
    private static final int OFFHAND_SWAP_BUTTON = 40;
    private static final long INSTANT_WINDOW_NANOS = 25_000_000L; // 25ms wall-clock gate (idle 1.9+ safe)
    private static final long FLASH_CLOSE_WINDOW_NANOS = 15_000_000L; // <15ms click->close GUI flash gate
    private LongSupplier timeSource = System::nanoTime; // Injectable clock for deterministic tests

    private boolean enabled;
    private boolean cancelFlaggedSwaps;
    private long minInventoryRefillMs;
    private boolean checkInstantClick;
    private boolean checkHotbarMacro;
    private boolean checkGuiRotateOrAttack;

    // Latency-compensated totem pop timestamp (stamped when client receives EntityStatus 35)
    private volatile long lastPopReceivedNanos = 0;
    private volatile boolean awaitingRefill = false;

    // Consistent refill timing window (catches AutoTotem with a fixed delay slider like 150-700ms)
    private final long[] recentRefillMs = new long[4];
    private int refillCount = 0;
    private int refillIndex = 0;
    private final long[] recentSlowRefillMs = new long[5];
    private int slowRefillCount = 0;
    private int slowRefillIndex = 0;
    private double flashCloseBuffer = 0;

    // Per-tick & wall-clock state tracking (safe for stationary 1.9+ clients and 1.21.2+ CLIENT_TICK_END)
    private long tickCounter = 0;
    private long lastFlyingNanos = 0;
    private long ignoreBurstUntilNanos = 0;
    private long lastTickEndNanos = 0;
    private long tickEndWindowStartNanos = 0;
    private int tickEndsInWindow = 0;

    private long lastSlotChangeTick = -100;
    private long lastSlotChangeNanos = 0;
    private long lastOffhandTotemSwapTick = -100;
    private boolean swappedToTotemAndOffhandedThisTick = false;

    private long lastClickTick = -100;
    private long lastClickNanos = 0;
    private int lastClickSlot = -1;
    private long lastTotemOffhandClickTick = -100;
    private long lastTotemOffhandClickNanos = 0;
    private long lastAttackTick = -100;
    private long lastAttackNanos = 0;

    // Raw incoming rotation tracking (only flags rotation that happens AFTER an inventory click)
    private boolean hasLastRawRot = false;
    private float lastRawYaw = 0;
    private float lastRawPitch = 0;
    private long lastMidGuiRotateNanos = 0;
    private double guiRotateBuffer = 0;
    private double fastRefillBuffer = 0;
    private double hotbarMacroBuffer = 0;

    public AutoTotem(GrimPlayer player) {
        super(player);
    }

    private static boolean isTotem(ItemStack item) {
        if (item == null || item.getType() == null) return false;
        String key = item.getType().getName().getKey();
        return endsWithIgnoreCase(key, "totem_of_undying");
    }

    @Override
    public void onPacketSend(final PacketSendEvent event) {
        if (!enabled || player.disableGrim || isBedrockPlayer()) return;

        if (event.getPacketType() == PacketType.Play.Server.ENTITY_STATUS) {
            WrapperPlayServerEntityStatus status = new WrapperPlayServerEntityStatus(event);
            if (status.getEntityId() == player.entityID && status.getStatus() == ENTITY_STATUS_TOTEM_POP) {
                player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get(), () -> {
                    lastPopReceivedNanos = timeSource.getAsLong();
                    awaitingRefill = true;
                });
            }
        }
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        if (!enabled || player.disableGrim || isBedrockPlayer()) return;
        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR) return;

        // Advance tickCounter on validated CLIENT_TICK_END for 1.21.2+ clients (>=30ms spacing, <=22/sec)
        if (event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END && player.supportsEndTick()) {
            long now = timeSource.getAsLong();
            if (tickEndWindowStartNanos == 0 || (now - tickEndWindowStartNanos) >= 1_000_000_000L) {
                tickEndWindowStartNanos = now;
                tickEndsInWindow = 0;
            }
            if (tickEndsInWindow < 22 && (lastTickEndNanos == 0 || (now - lastTickEndNanos) >= 30_000_000L)) {
                lastTickEndNanos = now;
                tickEndsInWindow++;
                tickCounter++;
                swappedToTotemAndOffhandedThisTick = false;
            }
            return;
        }

        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);
            long now = timeSource.getAsLong();
            if (lastFlyingNanos != 0 && (now - lastFlyingNanos) > 250_000_000L) {
                ignoreBurstUntilNanos = now + 150_000_000L;
                lastMidGuiRotateNanos = 0;
                lastClickNanos = 0;
                lastTotemOffhandClickTick = -100;
                lastTotemOffhandClickNanos = 0;
                swappedToTotemAndOffhandedThisTick = false;
            }
            lastFlyingNanos = now;

            if (player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) {
                hasLastRawRot = false;
                lastMidGuiRotateNanos = 0;
                lastClickNanos = 0;
                lastTotemOffhandClickTick = -100;
                lastTotemOffhandClickNanos = 0;
            } else if (flying.hasRotationChanged()) {
                float ryaw = flying.getLocation().getYaw();
                float rpitch = flying.getLocation().getPitch();
                if (hasLastRawRot) {
                    float rawDyaw = Math.abs(ryaw - lastRawYaw) % 360.0f;
                    float dyaw = rawDyaw > 180.0f ? 360.0f - rawDyaw : rawDyaw;
                    float dpitch = Math.abs(rpitch - lastRawPitch);
                    // Only record rotation as suspicious if it occurred shortly AFTER an inventory click
                    if ((dyaw > 3.0f || dpitch > 3.0f)
                            && lastClickNanos != 0 && (now - lastClickNanos) <= 250_000_000L) {
                        lastMidGuiRotateNanos = now;
                    }
                }
                lastRawYaw = ryaw;
                lastRawPitch = rpitch;
                hasLastRawRot = true;
            }
            if (!player.supportsEndTick()) {
                tickCounter++;
                swappedToTotemAndOffhandedThisTick = false;
            }
            return;
        }

        // Track attacks to catch attacking + inventory totem-clicking in the exact same tick (<25ms), in either order
        if (event.getPacketType() == PacketType.Play.Client.ATTACK) {
            if (!event.isCancelled()) {
                long now = System.nanoTime();
                if (checkGuiRotateOrAttack && now >= ignoreBurstUntilNanos
                        && lastTotemOffhandClickTick == tickCounter
                        && (now - lastTotemOffhandClickNanos) < INSTANT_WINDOW_NANOS) {
                    lastTotemOffhandClickTick = -100;
                    cancelFlagAndSuppress(event, "attack-refill(click->attack)");
                }
                lastAttackTick = tickCounter;
                lastAttackNanos = now;
            }
            return;
        }
        if (event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            if (!event.isCancelled()) {
                WrapperPlayClientInteractEntity interact = new WrapperPlayClientInteractEntity(event);
                if (interact.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
                    long now = System.nanoTime();
                    if (checkGuiRotateOrAttack && now >= ignoreBurstUntilNanos
                            && lastTotemOffhandClickTick == tickCounter
                            && (now - lastTotemOffhandClickNanos) < INSTANT_WINDOW_NANOS) {
                        lastTotemOffhandClickTick = -100;
                        cancelFlagAndSuppress(event, "attack-refill(click->attack)");
                    }
                    lastAttackTick = tickCounter;
                    lastAttackNanos = now;
                }
            }
            return;
        }

        // 1. Hotbar AutoTotem macro: HELD_ITEM_CHANGE(totem) -> SWAP_ITEM_WITH_OFFHAND -> HELD_ITEM_CHANGE(back) in 0 ticks (<25ms)
        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            long now = System.nanoTime();
            if (checkHotbarMacro && swappedToTotemAndOffhandedThisTick
                    && lastOffhandTotemSwapTick == tickCounter
                    && (now - lastSlotChangeNanos) < INSTANT_WINDOW_NANOS
                    && now >= ignoreBurstUntilNanos) {
                swappedToTotemAndOffhandedThisTick = false;
                flagAndSuppress("hotbar-macro(0-tick)");
            }
            lastSlotChangeTick = tickCounter;
            lastSlotChangeNanos = now;
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.PLAYER_DIGGING) {
            WrapperPlayClientPlayerDigging dig = new WrapperPlayClientPlayerDigging(event);
            if (dig.getAction() == DiggingAction.SWAP_ITEM_WITH_OFFHAND) {
                long now = System.nanoTime();
                if (isTotem(player.inventory.getOffHand()) || isTotem(player.inventory.getHeldItem())) {
                    boolean instantSlotSwap = lastSlotChangeTick == tickCounter
                            && (now - lastSlotChangeNanos) < INSTANT_WINDOW_NANOS;
                    if (instantSlotSwap) {
                        lastOffhandTotemSwapTick = tickCounter;
                        swappedToTotemAndOffhandedThisTick = true;
                    }
                    // Superhuman 0-tick post-pop hotbar swap (<35ms after pop + same-tick slot switch, buffered)
                    if (checkHotbarMacro && awaitingRefill && lastPopReceivedNanos > 0 && now >= ignoreBurstUntilNanos) {
                        long elapsedMs = (now - lastPopReceivedNanos) / 1_000_000L;
                        if (instantSlotSwap && elapsedMs >= 0 && elapsedMs < 35L) {
                            hotbarMacroBuffer += 1.0;
                            if (hotbarMacroBuffer >= 2.0) {
                                hotbarMacroBuffer = 1.0;
                                flagAndSuppress("hotbar-macro(" + elapsedMs + "ms)");
                            }
                        } else {
                            hotbarMacroBuffer = Math.max(0, hotbarMacroBuffer - 0.5);
                        }
                    }
                    awaitingRefill = false;
                }
            }
            return;
        }

        // 2. Inventory AutoTotem via CLICK_WINDOW & instant GUI-flash CLOSE_WINDOW detection
        if (event.getPacketType() == PacketType.Play.Client.CLOSE_WINDOW && !event.isCancelled()) {
            long now = timeSource.getAsLong();
            if (checkInstantClick && now >= ignoreBurstUntilNanos
                    && lastTotemOffhandClickTick == tickCounter
                    && lastTotemOffhandClickNanos != 0
                    && (now - lastTotemOffhandClickNanos) < FLASH_CLOSE_WINDOW_NANOS) {
                lastTotemOffhandClickTick = -100;
                flashCloseBuffer += 1.0;
                if (flashCloseBuffer >= 2.0) {
                    flashCloseBuffer = 1.0;
                    flagAndSuppress(String.format("gui-flash-close(%dms)", (now - lastTotemOffhandClickNanos) / 1_000_000L));
                }
            } else {
                flashCloseBuffer = Math.max(0, flashCloseBuffer - 0.5);
            }
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.CLICK_WINDOW && !event.isCancelled()) {
            long now = timeSource.getAsLong();
            WrapperPlayClientClickWindow click = new WrapperPlayClientClickWindow(event);
            if (click.getWindowId() != 0) {
                lastClickTick = tickCounter;
                lastClickNanos = now;
                lastClickSlot = click.getSlot();
                return;
            }

            int slot = click.getSlot();
            int button = click.getButton();
            WrapperPlayClientClickWindow.WindowClickType type = click.getWindowClickType();

            boolean targetsOffhand = (slot == OFFHAND_SLOT)
                    || (type == WrapperPlayClientClickWindow.WindowClickType.SWAP && button == OFFHAND_SWAP_BUTTON);

            // CompensatedInventory runs before AutoTotem, so getOffHand() reflects the totem actually placed into offhand
            boolean offhandHasTotem = isTotem(player.inventory.getOffHand());

            if (targetsOffhand && offhandHasTotem) {
                lastTotemOffhandClickTick = tickCounter;
                lastTotemOffhandClickNanos = now;

                // 2a. Impossible 0-tick multi-slot inventory click (e.g. PICKUP(totem) -> PICKUP(45) in <25ms)
                if (checkInstantClick && lastClickTick == tickCounter && lastClickSlot != -1 && lastClickSlot != slot
                        && (now - lastClickNanos) < INSTANT_WINDOW_NANOS && now >= ignoreBurstUntilNanos) {
                    cancelFlagAndSuppress(event, "instant-click(0-tick " + lastClickSlot + "->" + slot + ")");
                    recordClick(now, slot);
                    awaitingRefill = false;
                    return;
                }

                // 2b. Equipping totem from inventory while attacking (<25ms) or rotating camera mid-GUI (buffered)
                if (checkGuiRotateOrAttack && now >= ignoreBurstUntilNanos) {
                    boolean attackSameTick = lastAttackTick == tickCounter && (now - lastAttackNanos) < INSTANT_WINDOW_NANOS;
                    boolean rotatedMidGui = lastMidGuiRotateNanos != 0 && (now - lastMidGuiRotateNanos) <= 150_000_000L;
                    if (attackSameTick) {
                        cancelFlagAndSuppress(event, "attack-refill");
                        recordClick(now, slot);
                        awaitingRefill = false;
                        return;
                    }
                    if (rotatedMidGui) {
                        lastMidGuiRotateNanos = 0;
                        guiRotateBuffer += 1.0;
                        if (guiRotateBuffer >= 2.0) {
                            guiRotateBuffer = 1.0;
                            cancelFlagAndSuppress(event, "gui-rotate-refill");
                            recordClick(now, slot);
                            awaitingRefill = false;
                            return;
                        }
                    } else {
                        guiRotateBuffer = Math.max(0, guiRotateBuffer - 0.5);
                    }
                }

                // 2c. Latency-compensated impossible post-pop inventory refill speed
                if (awaitingRefill && lastPopReceivedNanos > 0) {
                    long elapsedMs = (now - lastPopReceivedNanos) / 1_000_000L;
                    awaitingRefill = false;

                    if (elapsedMs >= 0 && elapsedMs < minInventoryRefillMs) {
                        // Instant cancel only for superhuman <45ms refills; buffer 45-110ms so 1 pre-hovered refill never kills a legit player
                        if (elapsedMs < 45L) {
                            cancelFlagAndSuppress(event, "fast-refill(" + elapsedMs + "ms)");
                            recordClick(now, slot);
                            return;
                        }
                        fastRefillBuffer += 1.0;
                        if (fastRefillBuffer >= 2.0) {
                            fastRefillBuffer = 1.0;
                            cancelFlagAndSuppress(event, "fast-refill(" + elapsedMs + "ms)");
                            recordClick(now, slot);
                            return;
                        }
                    } else {
                        fastRefillBuffer = Math.max(0, fastRefillBuffer - 0.5);
                    }

                    // 2d. Robotic fixed-delay AutoTotem slider (110..239ms over 4 pops, <=30ms spread;
                    //     OR delayed 240..700ms slider over 5 pops with <=18ms spread)
                    if (elapsedMs >= minInventoryRefillMs && elapsedMs < 240) {
                        slowRefillCount = 0;
                        recentRefillMs[refillIndex] = elapsedMs;
                        refillIndex = (refillIndex + 1) % recentRefillMs.length;
                        if (refillCount < recentRefillMs.length) refillCount++;

                        if (refillCount == recentRefillMs.length) {
                            long min = Long.MAX_VALUE, max = Long.MIN_VALUE, sum = 0;
                            for (long v : recentRefillMs) {
                                min = Math.min(min, v);
                                max = Math.max(max, v);
                                sum += v;
                            }
                            if ((max - min) <= 30) {
                                refillCount = 0;
                                cancelFlagAndSuppress(event, "consistent-refill(avg=" + (sum / recentRefillMs.length) + "ms, spread=" + (max - min) + "ms)");
                                recordClick(now, slot);
                                return;
                            }
                        }
                    } else if (elapsedMs >= 240 && elapsedMs <= 700) {
                        refillCount = 0;
                        recentSlowRefillMs[slowRefillIndex] = elapsedMs;
                        slowRefillIndex = (slowRefillIndex + 1) % recentSlowRefillMs.length;
                        if (slowRefillCount < recentSlowRefillMs.length) slowRefillCount++;

                        if (slowRefillCount == recentSlowRefillMs.length) {
                            long min = Long.MAX_VALUE, max = Long.MIN_VALUE, sum = 0;
                            for (long v : recentSlowRefillMs) {
                                min = Math.min(min, v);
                                max = Math.max(max, v);
                                sum += v;
                            }
                            if ((max - min) <= 18) {
                                slowRefillCount = 0;
                                cancelFlagAndSuppress(event, "consistent-slow-refill(avg=" + (sum / recentSlowRefillMs.length) + "ms, spread=" + (max - min) + "ms)");
                                recordClick(now, slot);
                                return;
                            }
                        }
                    } else if (elapsedMs > 700) {
                        refillCount = 0;
                        slowRefillCount = 0;
                    }
                }
            }

            recordClick(now, slot);
        }
    }

    private void recordClick(long now, int slot) {
        this.lastClickTick = tickCounter;
        this.lastClickNanos = now;
        this.lastClickSlot = slot;
    }

    private void flagAndSuppress(String verbose) {
        if (flag(verbose)) {
            KillAura killAura = player.checkManager.get(KillAura.class);
            if (killAura != null) killAura.triggerDamageSuppression();
        }
    }

    private void cancelFlagAndSuppress(PacketReceiveEvent event, String verbose) {
        if (flag(verbose)) {
            if (shouldModifyPackets() && cancelFlaggedSwaps) {
                event.setCancelled(true);
                player.onPacketCancel();
            }
            KillAura killAura = player.checkManager.get(KillAura.class);
            if (killAura != null) killAura.triggerDamageSuppression();
        }
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        this.enabled = config.getBooleanElse("AutoTotem.enabled", true);
        this.cancelFlaggedSwaps = config.getBooleanElse("AutoTotem.cancel-flagged-swaps", true);
        this.minInventoryRefillMs = config.getLongElse("AutoTotem.min-inventory-refill-ms", 110L);
        this.checkInstantClick = config.getBooleanElse("AutoTotem.check-instant-click", true);
        this.checkHotbarMacro = config.getBooleanElse("AutoTotem.check-hotbar-macro", true);
        this.checkGuiRotateOrAttack = config.getBooleanElse("AutoTotem.check-gui-rotate-or-attack", true);
    }
}
