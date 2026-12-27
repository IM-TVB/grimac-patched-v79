package ac.grim.grimac.checks.impl.multiactions;

import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemType;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import org.jetbrains.annotations.NotNull;

/**
 * Vulcan / Polar / Intave-style InventoryHack detector:
 * 1. ChestStealer / AutoArmor burst: clicking 6+ genuinely distinct container slots within <=2 ticks & <=120ms,
 *    or 0-tick (<25ms) armor equip (direct slots 5..8 OR shift-click QUICK_MOVE changing armor pieces)
 * 2. GUI-Rotate InventoryMove: rotating camera >3 deg AFTER an inventory click while continuing to click
 * 3. Sprint InventoryMove: clicking inventory slots while actively sprinting at full speed (>0.22 b/t within last 120ms)
 */
@CheckData(name = "InventoryHack", stableKey = "grim.multiactions.inventory_hack", description = "Used ChestStealer, AutoArmor, or InventoryMove")
public class InventoryHack extends Check implements PacketReceiveListener {

    private static final long INSTANT_WINDOW_NANOS = 25_000_000L; // 25ms gate for 0-tick armor (idle 1.9+ safe)
    private static final long STEALER_WINDOW_NANOS = 120_000_000L; // 120ms gate for 6+ distinct container clicks

    private boolean enabled;
    private boolean cancelFlaggedClicks;
    private boolean checkChestStealer;
    private boolean checkAutoArmor;
    private boolean checkGuiRotate;
    private boolean checkInvMoveSprint;
    private double invMoveBuffer = 0;

    private long tickCounter = 0;
    private long lastFlyingNanos = 0;
    private long ignoreBurstUntilNanos = 0;
    private long lastTickEndNanos = 0;
    private long tickEndWindowStartNanos = 0;
    private int tickEndsInWindow = 0;

    // Raw incoming rotation & position tracking
    private boolean hasLastRawRot = false;
    private float lastRawYaw = 0;
    private float lastRawPitch = 0;
    private long lastMidGuiRotateNanos = 0;

    private boolean hasLastRawPos = false;
    private double lastRawX = 0;
    private double lastRawZ = 0;
    private int activeSprintMoveTicks = 0;
    private long lastSprintMoveNanos = 0;

    // Genuinely distinct rapid container click tracking (prevents A->B ping-pong FPs & cross-window mixing)
    private long windowStartTick = 0;
    private long windowStartNanos = 0;
    private int lastStealerWindowId = -1;
    private final int[] stealerSlots = new int[8];
    private int distinctClicksInWindow = 0;
    private int lastSlot = -1;
    private long lastClickNanos = 0;

    // Direct & shift-click (QUICK_MOVE) AutoArmor state
    private long lastArmorClickTick = -100;
    private long lastArmorClickNanos = 0;
    private int lastArmorSlot = -1;
    private ItemType lastHelmetType = null;
    private ItemType lastChestType = null;
    private ItemType lastLegsType = null;
    private ItemType lastBootsType = null;
    private boolean hasArmorSnapshot = false;
    private long lastArmorChangeTick = -100;
    private long lastArmorChangeNanos = 0;
    private int lastArmorChangePiece = -1;

    private double rotateClickBuffer = 0;

    public InventoryHack(GrimPlayer player) {
        super(player);
    }

    private static ItemType itemType(ItemStack item) {
        return item != null ? item.getType() : null;
    }

    private void resetTransientState() {
        lastMidGuiRotateNanos = 0;
        lastClickNanos = 0;
        lastSlot = -1;
        activeSprintMoveTicks = 0;
        lastSprintMoveNanos = 0;
        lastArmorClickTick = -100;
        lastArmorClickNanos = 0;
        lastArmorSlot = -1;
        lastArmorChangeTick = -100;
        lastArmorChangeNanos = 0;
        lastArmorChangePiece = -1;
        distinctClicksInWindow = 0;
        lastStealerWindowId = -1;
        hasArmorSnapshot = false;
    }

    private void syncArmorSnapshot() {
        lastHelmetType = itemType(player.inventory.getHelmet());
        lastChestType = itemType(player.inventory.getChestplate());
        lastLegsType = itemType(player.inventory.getLeggings());
        lastBootsType = itemType(player.inventory.getBoots());
        hasArmorSnapshot = true;
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        if (!enabled || player.disableGrim || isBedrockPlayer()) return;
        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR) return;

        // Advance tickCounter on validated CLIENT_TICK_END for 1.21.2+ clients (>=30ms spacing, <=22/sec)
        if (event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END && player.supportsEndTick()) {
            long now = System.nanoTime();
            if (tickEndWindowStartNanos == 0 || (now - tickEndWindowStartNanos) >= 1_000_000_000L) {
                tickEndWindowStartNanos = now;
                tickEndsInWindow = 0;
            }
            if (tickEndsInWindow < 22 && (lastTickEndNanos == 0 || (now - lastTickEndNanos) >= 30_000_000L)) {
                lastTickEndNanos = now;
                tickEndsInWindow++;
                tickCounter++;
                if (lastSprintMoveNanos != 0 && (now - lastSprintMoveNanos) > 120_000_000L) {
                    activeSprintMoveTicks = 0;
                }
                if (lastMidGuiRotateNanos != 0 && (now - lastMidGuiRotateNanos) > 250_000_000L) {
                    rotateClickBuffer = Math.max(0, rotateClickBuffer - 0.25);
                }
            }
            return;
        }

        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);
            long now = System.nanoTime();
            if (lastFlyingNanos != 0 && (now - lastFlyingNanos) > 250_000_000L) {
                ignoreBurstUntilNanos = now + 150_000_000L;
                resetTransientState();
            }
            lastFlyingNanos = now;

            if (player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) {
                hasLastRawPos = false;
                hasLastRawRot = false;
                resetTransientState();
            } else {
                if (flying.hasRotationChanged()) {
                    float ryaw = flying.getLocation().getYaw();
                    float rpitch = flying.getLocation().getPitch();
                    if (hasLastRawRot && !player.inRealVehicle()) {
                        float rawDyaw = Math.abs(ryaw - lastRawYaw) % 360.0f;
                        float dyaw = rawDyaw > 180.0f ? 360.0f - rawDyaw : rawDyaw;
                        float dpitch = Math.abs(rpitch - lastRawPitch);
                        // Only record rotation if it happened AFTER an inventory click (never from turning before opening chest)
                        if ((dyaw > 3.0f || dpitch > 3.0f)
                                && lastClickNanos != 0 && (now - lastClickNanos) <= 250_000_000L) {
                            lastMidGuiRotateNanos = now;
                        }
                    }
                    lastRawYaw = ryaw;
                    lastRawPitch = rpitch;
                    hasLastRawRot = true;
                }
                if (flying.hasPositionChanged()) {
                    double rx = flying.getLocation().getX();
                    double rz = flying.getLocation().getZ();
                    if (hasLastRawPos && player.isSprinting && !player.inRealVehicle() && !player.isGliding
                            && !player.isRiptidePose
                            && player.firstBreadKB == null && player.likelyKB == null
                            && player.firstBreadExplosion == null && player.likelyExplosions == null
                            && fastHypot(rx - lastRawX, rz - lastRawZ) > 0.22) {
                        activeSprintMoveTicks = Math.min(10, activeSprintMoveTicks + 1);
                        lastSprintMoveNanos = now;
                    } else {
                        activeSprintMoveTicks = 0;
                    }
                    lastRawX = rx;
                    lastRawZ = rz;
                    hasLastRawPos = true;
                } else {
                    activeSprintMoveTicks = 0;
                }
            }
            if (activeSprintMoveTicks == 0) {
                invMoveBuffer = Math.max(0, invMoveBuffer - 0.5);
            }
            if (!player.supportsEndTick()) {
                tickCounter++;
            }
            return;
        }

        if (event.getPacketType() != PacketType.Play.Client.CLICK_WINDOW || event.isCancelled()) return;
        if (player.serverOpenedInventoryThisTick) {
            syncArmorSnapshot();
            return;
        }

        WrapperPlayClientClickWindow click = new WrapperPlayClientClickWindow(event);
        WrapperPlayClientClickWindow.WindowClickType clickType = click.getWindowClickType();
        // Exempt drag-splitting (QUICK_CRAFT) and pickup-all (PICKUP_ALL) so legit crafting never falses
        if (clickType == WrapperPlayClientClickWindow.WindowClickType.QUICK_CRAFT
                || clickType == WrapperPlayClientClickWindow.WindowClickType.PICKUP_ALL) {
            syncArmorSnapshot();
            return;
        }

        long now = System.nanoTime();
        int slot = click.getSlot();
        int windowId = click.getWindowId();

        // 0. Matrix/Vulcan InvMove: clicking inventory slots while actively sprinting at full speed (>=3 ticks >0.22 b/t
        //    with a live sprint packet within the last 120ms, lag-flush & explosion/riptide safe)
        if (checkInvMoveSprint && now >= ignoreBurstUntilNanos
                && player.isSprinting && activeSprintMoveTicks >= 3
                && lastSprintMoveNanos != 0 && (now - lastSprintMoveNanos) <= 120_000_000L
                && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) {
            invMoveBuffer += 1.0;
            if (invMoveBuffer >= 4.0) {
                invMoveBuffer = 1.5;
                lastClickNanos = now;
                lastSlot = slot;
                syncArmorSnapshot();
                cancelAndFlag(event, "inv-move(sprinting)");
                return;
            }
        } else {
            invMoveBuffer = Math.max(0, invMoveBuffer - 0.5);
        }

        // 1. GUI-Rotate InventoryMove: clicking inventory after turning camera mid-GUI (vehicle & lag-flush safe)
        if (checkGuiRotate && slot >= 0 && now >= ignoreBurstUntilNanos && !player.inRealVehicle()
                && lastMidGuiRotateNanos != 0 && (now - lastMidGuiRotateNanos) <= 150_000_000L) {
            lastMidGuiRotateNanos = 0;
            rotateClickBuffer += 1.0;
            if (rotateClickBuffer >= 2.0) {
                rotateClickBuffer = 1.0;
                // Do not re-arm rotation window on the flagged click itself
                lastClickNanos = 0;
                lastSlot = slot;
                syncArmorSnapshot();
                cancelAndFlag(event, "gui-rotate(slot=" + slot + ")");
                return;
            }
        } else {
            rotateClickBuffer = Math.max(0, rotateClickBuffer - 0.5);
        }

        // 2. 0-tick AutoArmor: direct armor slots (5..8) OR shift-click QUICK_MOVE equipping multiple armor pieces in <25ms
        if (checkAutoArmor && windowId == 0) {
            // 2a. Direct clicks on armor slots 5..8
            if (slot >= 5 && slot <= 8) {
                if (lastArmorClickTick == tickCounter && lastArmorSlot != -1 && lastArmorSlot != slot
                        && (now - lastArmorClickNanos) < INSTANT_WINDOW_NANOS && now >= ignoreBurstUntilNanos) {
                    int prevArmorSlot = lastArmorSlot;
                    lastArmorClickTick = tickCounter;
                    lastArmorClickNanos = now;
                    lastArmorSlot = slot;
                    lastClickNanos = now;
                    lastSlot = slot;
                    syncArmorSnapshot();
                    cancelAndFlag(event, "auto-armor(0-tick " + prevArmorSlot + "->" + slot + ")");
                    return;
                }
                lastArmorClickTick = tickCounter;
                lastArmorClickNanos = now;
                lastArmorSlot = slot;
            }

            // 2b. Shift-click (QUICK_MOVE) AutoArmor from hotbar/main inventory changing multiple armor slots in <25ms
            if (clickType == WrapperPlayClientClickWindow.WindowClickType.QUICK_MOVE && slot >= 9 && slot <= 44) {
                ItemType ht = itemType(player.inventory.getHelmet());
                ItemType ct = itemType(player.inventory.getChestplate());
                ItemType lt = itemType(player.inventory.getLeggings());
                ItemType bt = itemType(player.inventory.getBoots());

                int changedPiece = -1;
                if (hasArmorSnapshot) {
                    if (ht != lastHelmetType) changedPiece = 5;
                    else if (ct != lastChestType) changedPiece = 6;
                    else if (lt != lastLegsType) changedPiece = 7;
                    else if (bt != lastBootsType) changedPiece = 8;
                }

                lastHelmetType = ht;
                lastChestType = ct;
                lastLegsType = lt;
                lastBootsType = bt;
                hasArmorSnapshot = true;

                if (changedPiece != -1) {
                    if (lastArmorChangeTick == tickCounter && lastArmorChangePiece != -1 && lastArmorChangePiece != changedPiece
                            && (now - lastArmorChangeNanos) < INSTANT_WINDOW_NANOS && now >= ignoreBurstUntilNanos) {
                        int prevPiece = lastArmorChangePiece;
                        lastArmorChangeTick = tickCounter;
                        lastArmorChangeNanos = now;
                        lastArmorChangePiece = changedPiece;
                        lastClickNanos = now;
                        lastSlot = slot;
                        cancelAndFlag(event, "auto-armor(0-tick quick-move " + prevPiece + "->" + changedPiece + ")");
                        return;
                    }
                    lastArmorChangeTick = tickCounter;
                    lastArmorChangeNanos = now;
                    lastArmorChangePiece = changedPiece;
                }
            }
        }

        // 3. ChestStealer / Rapid Container Looting: 6+ genuinely distinct non-drag slots in <=2 ticks AND <=120ms
        if (checkChestStealer && windowId != 0 && slot >= 0 && now >= ignoreBurstUntilNanos) {
            if (windowId != lastStealerWindowId
                    || (tickCounter - windowStartTick) > 2
                    || (now - windowStartNanos) > STEALER_WINDOW_NANOS) {
                lastStealerWindowId = windowId;
                windowStartTick = tickCounter;
                windowStartNanos = now;
                stealerSlots[0] = slot;
                distinctClicksInWindow = 1;
            } else {
                boolean seen = false;
                int limit = Math.min(distinctClicksInWindow, stealerSlots.length);
                for (int i = 0; i < limit; i++) {
                    if (stealerSlots[i] == slot) {
                        seen = true;
                        break;
                    }
                }
                if (!seen) {
                    if (distinctClicksInWindow < stealerSlots.length) {
                        stealerSlots[distinctClicksInWindow] = slot;
                    }
                    distinctClicksInWindow++;
                    if (distinctClicksInWindow >= 6) {
                        distinctClicksInWindow = 0;
                        windowStartNanos = now;
                        windowStartTick = tickCounter;
                        lastClickNanos = now;
                        lastSlot = slot;
                        syncArmorSnapshot();
                        cancelAndFlag(event, "chest-stealer(distinct>=6/120ms)");
                        return;
                    }
                }
            }
        }

        syncArmorSnapshot();
        lastClickNanos = now;
        lastSlot = slot;
    }

    private void cancelAndFlag(PacketReceiveEvent event, String verbose) {
        if (shouldModifyPackets() && cancelFlaggedClicks) {
            event.setCancelled(true);
            player.onPacketCancel();
        }
        flag(verbose);
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        this.enabled = config.getBooleanElse("InventoryHack.enabled", true);
        this.cancelFlaggedClicks = config.getBooleanElse("InventoryHack.cancel-flagged-clicks", true);
        this.checkChestStealer = config.getBooleanElse("InventoryHack.check-chest-stealer", true);
        this.checkAutoArmor = config.getBooleanElse("InventoryHack.check-auto-armor", true);
        this.checkGuiRotate = config.getBooleanElse("InventoryHack.check-gui-rotate", true);
        this.checkInvMoveSprint = config.getBooleanElse("InventoryHack.check-invmove-sprint", true);
    }
}
