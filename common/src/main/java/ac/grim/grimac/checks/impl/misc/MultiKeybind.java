package ac.grim.grimac.checks.impl.misc;

import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.configuration.client.WrapperConfigClientPluginMessage;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEntityAction;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPluginMessage;
import org.jetbrains.annotations.NotNull;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Alert-only Multi-Keybind Mod detector (never kicks, never bans, never cancels packets):
 * 1. Mod Channel / Register Scan: detects known multi-keybind mod plugin channels (multikeybind, multibind, nmuk, amecs, etc.)
 * 2. Same-Tick (<15ms) Paired Action Correlation: detects repeatedly firing 2 bound actions in the exact same client tick
 *    from a single keypress (slot+attack, slot+use, offhand+attack, offhand+use, attack+use, sneak+swap)
 * 3. Non-Adjacent Same-Tick Multi-Slot Jump: detects jumping between non-adjacent hotbar slots in <15ms repeatedly (scroll-wheel safe)
 */
@CheckData(name = "MultiKeybind", stableKey = "grim.misc.multi_keybind", description = "Detected probable Multi-Keybind mod usage (alert-only)")
public class MultiKeybind extends Check implements PacketReceiveListener {

    private static final long PAIR_WINDOW_NANOS = 15_000_000L; // 15ms wall-clock same-tick gate (stationary 1.9+ safe)
    private static final String[] MOD_SIGNATURES = new String[]{
            "multikeybind", "multi_keybind", "multibind", "multi_bind",
            "nmuk", "amecs", "keybindfix", "macrokey", "quickmacro", "keybindmod"
    };

    private boolean enabled;
    private boolean checkChannels;
    private boolean checkKeyPairs;
    private boolean checkMultiSlot;

    private boolean flaggedChannel = false;

    // Tick & lag-flush tracking
    private long tickCounter = 0;
    private long lastFlyingNanos = 0;
    private long ignoreBurstUntilNanos = 0;
    private long lastTickEndNanos = 0;
    private long tickEndWindowStartNanos = 0;
    private int tickEndsInWindow = 0;

    // Per-action timestamps & ticks
    private long lastSlotTick = -100;
    private long lastSlotNanos = 0;
    private int lastSlot = -1;

    private long lastAttackTick = -100;
    private long lastAttackNanos = 0;

    private long lastUseTick = -100;
    private long lastUseNanos = 0;

    private long lastOffhandTick = -100;
    private long lastOffhandNanos = 0;

    private long lastSneakTick = -100;
    private long lastSneakNanos = 0;

    // Repeated same-pair buffers (high thresholds so accidental simultaneous keypresses never alert)
    private double slotAttackBuf = 0;
    private double slotUseBuf = 0;
    private double offhandAttackBuf = 0;
    private double offhandUseBuf = 0;
    private double attackUseBuf = 0;
    private double sneakSwapBuf = 0;
    private double multiSlotBuf = 0;

    public MultiKeybind(GrimPlayer player) {
        super(player);
    }

    private static boolean isAdjacentHotbar(int a, int b) {
        if (a < 0 || b < 0 || a > 8 || b > 8) return true;
        int diff = Math.abs(a - b);
        return diff <= 1 || (a == 0 && b == 8) || (a == 8 && b == 0);
    }

    private void inspectChannelPayload(String channel, byte[] data) {
        if (!checkChannels || flaggedChannel || channel == null) return;
        String chLower = channel.toLowerCase(Locale.ROOT);
        for (String sig : MOD_SIGNATURES) {
            if (chLower.contains(sig)) {
                flaggedChannel = true;
                flag("mod-channel(" + sig + ")");
                return;
            }
        }
        if ((chLower.equals("minecraft:register") || chLower.equals("register"))
                && data != null && data.length > 0 && data.length <= 4096) {
            String payload = new String(data, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            for (String sig : MOD_SIGNATURES) {
                if (payload.contains(sig)) {
                    flaggedChannel = true;
                    flag("mod-channel(" + sig + ")");
                    return;
                }
            }
        }
    }

    private boolean isSameTickPair(long otherTick, long otherNanos, long now) {
        return otherTick == tickCounter && otherNanos != 0L && (now - otherNanos) < PAIR_WINDOW_NANOS;
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        if (!enabled || player.disableGrim) return;

        // 1. Plugin channel / REGISTER scan (works in both Configuration and Play states)
        if (event.getPacketType() == PacketType.Play.Client.PLUGIN_MESSAGE) {
            WrapperPlayClientPluginMessage msg = new WrapperPlayClientPluginMessage(event);
            inspectChannelPayload(msg.getChannelName(), msg.getData());
            return;
        }
        if (event.getPacketType() == PacketType.Configuration.Client.PLUGIN_MESSAGE) {
            WrapperConfigClientPluginMessage msg = new WrapperConfigClientPluginMessage(event);
            inspectChannelPayload(msg.getChannelName(), msg.getData());
            return;
        }

        if (isBedrockPlayer()) return;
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
            }
            return;
        }

        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            long now = System.nanoTime();
            if (lastFlyingNanos != 0 && (now - lastFlyingNanos) > 250_000_000L) {
                ignoreBurstUntilNanos = now + 150_000_000L;
                lastSlotTick = -100;
                lastAttackTick = -100;
                lastUseTick = -100;
                lastOffhandTick = -100;
                lastSneakTick = -100;
            }
            lastFlyingNanos = now;
            if (!player.supportsEndTick()) {
                tickCounter++;
            }
            return;
        }

        if (event.isCancelled()) return;
        final PacketTypeCommon type = event.getPacketType();
        if (type != PacketType.Play.Client.ENTITY_ACTION
                && type != PacketType.Play.Client.HELD_ITEM_CHANGE
                && type != PacketType.Play.Client.PLAYER_DIGGING
                && type != PacketType.Play.Client.ATTACK
                && type != PacketType.Play.Client.INTERACT_ENTITY
                && type != PacketType.Play.Client.USE_ITEM
                && type != PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            return;
        }
        long now = System.nanoTime();
        boolean burstSafe = now >= ignoreBurstUntilNanos && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5);

        // Track Sneak start
        if (event.getPacketType() == PacketType.Play.Client.ENTITY_ACTION) {
            WrapperPlayClientEntityAction.Action act = new WrapperPlayClientEntityAction(event).getAction();
            if (act == WrapperPlayClientEntityAction.Action.START_SNEAKING) {
                boolean pairedOffhand = isSameTickPair(lastOffhandTick, lastOffhandNanos, now);
                boolean pairedSlot = isSameTickPair(lastSlotTick, lastSlotNanos, now);
                if (checkKeyPairs && burstSafe && (pairedOffhand || pairedSlot)) {
                    // Consume the paired action so a third action in the same tick cannot double-count it
                    if (pairedOffhand) lastOffhandTick = -100;
                    if (pairedSlot) lastSlotTick = -100;
                    sneakSwapBuf += 1.0;
                    if (sneakSwapBuf >= 4.0) {
                        sneakSwapBuf = 1.5;
                        flag("multi-keybind(sneak+swap)");
                    }
                } else {
                    sneakSwapBuf = Math.max(0, sneakSwapBuf - 0.2);
                }
                lastSneakTick = tickCounter;
                lastSneakNanos = now;
            }
            return;
        }

        // Track Hotbar Slot Switch (HELD_ITEM_CHANGE)
        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            int newSlot = new WrapperPlayClientHeldItemChange(event).getSlot();
            if (checkMultiSlot && burstSafe && isSameTickPair(lastSlotTick, lastSlotNanos, now)
                    && !isAdjacentHotbar(lastSlot, newSlot)) {
                multiSlotBuf += 1.0;
                if (multiSlotBuf >= 4.0) {
                    multiSlotBuf = 1.5;
                    flag("multi-keybind(multi-slot " + lastSlot + "->" + newSlot + ")");
                }
            } else if (lastSlotTick != tickCounter) {
                multiSlotBuf = Math.max(0, multiSlotBuf - 0.15);
            }

            if (checkKeyPairs && burstSafe && isSameTickPair(lastSneakTick, lastSneakNanos, now)) {
                lastSneakTick = -100;
                sneakSwapBuf += 1.0;
                if (sneakSwapBuf >= 4.0) {
                    sneakSwapBuf = 1.5;
                    flag("multi-keybind(sneak+slot)");
                }
            }

            lastSlot = newSlot;
            lastSlotTick = tickCounter;
            lastSlotNanos = now;
            return;
        }

        // Track Offhand Swap (F key: SWAP_ITEM_WITH_OFFHAND)
        if (event.getPacketType() == PacketType.Play.Client.PLAYER_DIGGING) {
            WrapperPlayClientPlayerDigging dig = new WrapperPlayClientPlayerDigging(event);
            if (dig.getAction() == DiggingAction.SWAP_ITEM_WITH_OFFHAND) {
                if (checkKeyPairs && burstSafe) {
                    if (isSameTickPair(lastAttackTick, lastAttackNanos, now)) {
                        lastAttackTick = -100;
                        offhandAttackBuf += 1.0;
                        if (offhandAttackBuf >= 3.0) {
                            offhandAttackBuf = 1.0;
                            flag("multi-keybind(attack+offhand)");
                        }
                    } else {
                        offhandAttackBuf = Math.max(0, offhandAttackBuf - 0.25);
                    }
                    if (isSameTickPair(lastUseTick, lastUseNanos, now)) {
                        lastUseTick = -100;
                        offhandUseBuf += 1.0;
                        if (offhandUseBuf >= 3.0) {
                            offhandUseBuf = 1.0;
                            flag("multi-keybind(use+offhand)");
                        }
                    } else {
                        offhandUseBuf = Math.max(0, offhandUseBuf - 0.25);
                    }
                    if (isSameTickPair(lastSneakTick, lastSneakNanos, now)) {
                        lastSneakTick = -100;
                        sneakSwapBuf += 1.0;
                        if (sneakSwapBuf >= 4.0) {
                            sneakSwapBuf = 1.5;
                            flag("multi-keybind(sneak+offhand)");
                        }
                    }
                }
                lastOffhandTick = tickCounter;
                lastOffhandNanos = now;
            }
            return;
        }

        // Track Attacks (ATTACK / INTERACT_ENTITY ATTACK)
        boolean isAttack = event.getPacketType() == PacketType.Play.Client.ATTACK;
        if (!isAttack && event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            WrapperPlayClientInteractEntity interact = new WrapperPlayClientInteractEntity(event);
            isAttack = interact.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK;
        }
        if (isAttack) {
            if (checkKeyPairs && burstSafe) {
                if (isSameTickPair(lastSlotTick, lastSlotNanos, now)) {
                    slotAttackBuf += 1.0;
                    if (slotAttackBuf >= 4.0) {
                        slotAttackBuf = 1.5;
                        flag("multi-keybind(slot+attack)");
                    }
                } else {
                    slotAttackBuf = Math.max(0, slotAttackBuf - 0.2);
                }

                if (isSameTickPair(lastOffhandTick, lastOffhandNanos, now)) {
                    lastOffhandTick = -100;
                    offhandAttackBuf += 1.0;
                    if (offhandAttackBuf >= 3.0) {
                        offhandAttackBuf = 1.0;
                        flag("multi-keybind(offhand+attack)");
                    }
                } else {
                    offhandAttackBuf = Math.max(0, offhandAttackBuf - 0.25);
                }

                if (isSameTickPair(lastUseTick, lastUseNanos, now)) {
                    lastUseTick = -100;
                    attackUseBuf += 1.0;
                    if (attackUseBuf >= 3.0) {
                        attackUseBuf = 1.0;
                        flag("multi-keybind(use+attack)");
                    }
                } else {
                    attackUseBuf = Math.max(0, attackUseBuf - 0.25);
                }
            }
            lastAttackTick = tickCounter;
            lastAttackNanos = now;
            return;
        }

        // Track Use Item / Block Place
        if (event.getPacketType() == PacketType.Play.Client.USE_ITEM
                || event.getPacketType() == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            if (checkKeyPairs && burstSafe && !isFastExpPacket(event)) {
                if (isSameTickPair(lastSlotTick, lastSlotNanos, now)) {
                    slotUseBuf += 1.0;
                    if (slotUseBuf >= 4.0) {
                        slotUseBuf = 1.5;
                        flag("multi-keybind(slot+use)");
                    }
                } else {
                    slotUseBuf = Math.max(0, slotUseBuf - 0.2);
                }

                if (isSameTickPair(lastOffhandTick, lastOffhandNanos, now)) {
                    lastOffhandTick = -100;
                    offhandUseBuf += 1.0;
                    if (offhandUseBuf >= 3.0) {
                        offhandUseBuf = 1.0;
                        flag("multi-keybind(offhand+use)");
                    }
                } else {
                    offhandUseBuf = Math.max(0, offhandUseBuf - 0.25);
                }

                if (isSameTickPair(lastAttackTick, lastAttackNanos, now)) {
                    lastAttackTick = -100;
                    attackUseBuf += 1.0;
                    if (attackUseBuf >= 3.0) {
                        attackUseBuf = 1.0;
                        flag("multi-keybind(attack+use)");
                    }
                } else {
                    attackUseBuf = Math.max(0, attackUseBuf - 0.25);
                }
            }
            lastUseTick = tickCounter;
            lastUseNanos = now;
        }
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        this.enabled = config.getBooleanElse("MultiKeybind.enabled", true);
        this.checkChannels = config.getBooleanElse("MultiKeybind.check-channels", true);
        this.checkKeyPairs = config.getBooleanElse("MultiKeybind.check-key-pairs", true);
        this.checkMultiSlot = config.getBooleanElse("MultiKeybind.check-multi-slot", true);
    }
}
