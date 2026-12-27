package ac.grim.grimac.checks.impl.flight;

import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.impl.combat.KillAura;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import org.jetbrains.annotations.NotNull;

/**
 * Mitigates GrimAC Issue #2634 and Wurst/Meteor Freecam / Air-Blink mid-air freeze
 * across 1.8 - 26.3 (including 1.16.5 via ViaVersion):
 * Vanilla Java clients send PLAYER_FLYING every 50ms even when standing still.
 * When Freecam or Air-Blink suppresses PLAYER_FLYING while keep-alives, transactions,
 * or action packets keep arriving, this check cancels actions and pulls the player
 * down with a gravity-simulated violation setback.
 */
@CheckData(name = "MidAirFreeze", stableKey = "grim.flight.mid_air_freeze", description = "Froze movement packets (Freecam / Blink) while airborne or interacting", setback = 1)
public class MidAirFreeze extends Check implements PacketReceiveListener {

    private boolean enabled;
    private long maxAirStallMs;
    private boolean cancelActionsWhileFrozen;

    private long lastFlyingNanos = 0;
    private long lastSetbackNanos = 0;
    private long lastTickEndNanos = 0;
    private long tickEndWindowStartNanos = 0;
    private int tickEndsInWindow = 0;
    private int flyingPacketsReceived = 0;
    private boolean triggeredSinceLastFlying = false;
    private int stalledPacketsSinceFlying = 0;
    private long firstStalledHeartbeatNanos = 0;

    public MidAirFreeze(GrimPlayer player) {
        super(player);
    }


    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        if (!enabled || player.disableGrim || isBedrockPlayer()) return;

        PacketTypeCommon type = event.getPacketType();
        // On 1.21.2+, stationary clients (e.g. typing in chat/sign/book) send CLIENT_TICK_END every 50ms
        // instead of PLAYER_FLYING. Refresh the idle clock while grounded so long typing never falses.
        if (type == PacketType.Play.Client.CLIENT_TICK_END && player.supportsEndTick()) {
            long now = System.nanoTime();
            if (tickEndWindowStartNanos == 0 || (now - tickEndWindowStartNanos) >= 1_000_000_000L) {
                tickEndWindowStartNanos = now;
                tickEndsInWindow = 0;
            }
            if (tickEndsInWindow < 22 && (lastTickEndNanos == 0 || (now - lastTickEndNanos) >= 30_000_000L)) {
                tickEndsInWindow++;
                lastTickEndNanos = now;
                if (player.onGround || player.clientClaimsLastOnGround) {
                    lastFlyingNanos = now;
                    triggeredSinceLastFlying = false;
                    stalledPacketsSinceFlying = 0;
                    firstStalledHeartbeatNanos = 0;
                }
            }
            return;
        }

        if (WrapperPlayClientPlayerFlying.isFlying(type)) {
            lastFlyingNanos = System.nanoTime();
            triggeredSinceLastFlying = false;
            stalledPacketsSinceFlying = 0;
            firstStalledHeartbeatNanos = 0;
            if (flyingPacketsReceived < 60) {
                flyingPacketsReceived++;
            }
            return;
        }

        // Wait until player has cleanly joined and sent at least 2 seconds of movement packets
        if (flyingPacketsReceived < 40 || lastFlyingNanos == 0) return;
        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR) return;
        if (player.isFlying || player.isGliding || player.inRealVehicle()
                || player.wasTouchingWater || player.wasTouchingLava || player.isClimbing
                || player.getSetbackTeleportUtil().insideUnloadedChunk()) {
            return;
        }

        // Only exempt recent teleports if we did NOT cause that teleport via our own MidAirFreeze setback
        // (while frozen, lastTeleportTicks never increments because no flying packets arrive!)
        if (!triggeredSinceLastFlying && player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(20)) {
            return;
        }

        boolean isActionPacket = type == PacketType.Play.Client.ATTACK
                || type == PacketType.Play.Client.INTERACT_ENTITY
                || type == PacketType.Play.Client.PLAYER_DIGGING
                || type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT
                || type == PacketType.Play.Client.USE_ITEM;

        boolean isHeartbeatPacket = type == PacketType.Play.Client.KEEP_ALIVE
                || type == PacketType.Play.Client.PONG
                || type == PacketType.Play.Client.WINDOW_CONFIRMATION;

        if (!isActionPacket && !isHeartbeatPacket) return;

        long now = System.nanoTime();
        long stallMs = (now - lastFlyingNanos) / 1_000_000L;
        if (stallMs <= maxAirStallMs) return;

        // Require >= 2 stalled heartbeats spread >= 250ms apart (with zero PLAYER_FLYING between them)
        // so a JVM GC pause flushing multiple PONG/KEEP_ALIVE packets in 1ms before queued PLAYER_FLYING NEVER falses
        if (!isActionPacket) {
            stalledPacketsSinceFlying++;
            if (firstStalledHeartbeatNanos == 0) {
                firstStalledHeartbeatNanos = now;
                return;
            }
            if (stalledPacketsSinceFlying < 2 || (now - firstStalledHeartbeatNanos) < 250_000_000L) {
                return;
            }
        }

        // Check !player.onGround ONLY (do NOT exempt player.lastOnGround, because jumping and
        // enabling Freecam on tick 1 leaves lastOnGround=true forever while frozen!)
        boolean airborne = !player.inVehicle() && (!player.onGround || !player.clientClaimsLastOnGround);

        // On ground: only flag/cancel if player is actively attacking/digging/placing/interacting while frozen (Freecam)
        if (!airborne && !isActionPacket) {
            return;
        }

        // Cancel attacks/digging/placing immediately while frozen
        if (isActionPacket && cancelActionsWhileFrozen && shouldModifyPackets()) {
            event.setCancelled(true);
            player.onPacketCancel();
        }

        // Rate-limit flag + gravity-simulated setback to once per 500ms
        if (now - lastSetbackNanos >= 500_000_000L) {
            lastSetbackNanos = now;
            triggeredSinceLastFlying = true;

            String reason = airborne
                    ? "air-freeze(stall=" + stallMs + "ms)"
                    : "freecam-action(stall=" + stallMs + "ms)";

            if (flag(reason)) {
                KillAura killAura = player.checkManager.get(KillAura.class);
                if (killAura != null) killAura.triggerDamageSuppression();
                if (airborne && shouldSetback()) {
                    // Use executeViolationSetback() (simulate=true) so Grim applies gravity and pulls them down
                    player.getSetbackTeleportUtil().executeViolationSetback();
                }
            }
        }
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        this.enabled = config.getBooleanElse("MidAirFreeze.enabled", true);
        this.maxAirStallMs = config.getLongElse("MidAirFreeze.max-air-stall-ms", 2000L);
        this.cancelActionsWhileFrozen = config.getBooleanElse("MidAirFreeze.cancel-actions-while-frozen", true);
    }
}
