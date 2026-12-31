package ac.grim.grimac.checks.impl.combat;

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
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import org.jetbrains.annotations.NotNull;

@CheckData(name = "Criticals", stableKey = "grim.combat.criticals", description = "Spoofed mini-hops or airborne state to force critical hits")
public class Criticals extends Check implements PacketReceiveListener {

    private boolean enabled;
    private boolean cancelFlaggedHits;
    private boolean checkPacketHop;
    private boolean checkGroundSpoof;

    private long tickCounter = 0;
    private long lastFlyingNanos = 0;
    private long ignoreBurstUntilNanos = 0;
    private long lastTickEndNanos = 0;
    private long tickEndWindowStartNanos = 0;
    private int tickEndsInWindow = 0;
    private long lastExemptTick = -100;
    private boolean hasLastY = false;
    private double lastY = 0;
    private double lastDy = 0;
    private double lastPositionDy = 0;
    private long lastPositionTick = -100;
    private double prevDy = 0;
    private boolean lastPacketOnGround = true;
    private boolean prevPacketOnGround = true;

    // Symmetrical micro-hop criticals state (e.g. +0.0625 then -0.0625 right before attack)
    private long lastMicroHopTick = -100;
    private double lastMicroHopAmp = 0;
    private double groundSpoofBuffer = 0;

    public Criticals(GrimPlayer player) {
        super(player);
    }


    private boolean isExemptEnv() {
        return player.inRealVehicle()
                || player.isGliding
                || player.isFlying
                || player.wasTouchingWater
                || player.wasTouchingLava
                || player.isClimbing
                || player.uncertaintyHandler.isSteppingOnSlime
                || player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(10)
                || player.firstBreadKB != null
                || player.likelyKB != null
                || player.firstBreadExplosion != null
                || player.likelyExplosions != null
                || isSpearDashMacroExempt(1000L);
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        if (!enabled || player.disableGrim || isBedrockPlayer()) return;
        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR) return;

        final PacketTypeCommon type = event.getPacketType();

        // Advance tickCounter on validated CLIENT_TICK_END for 1.21.2+ clients (>=30ms spacing, <=22/sec)
        if (type == PacketType.Play.Client.CLIENT_TICK_END && player.supportsEndTick()) {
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

        if (WrapperPlayClientPlayerFlying.isFlying(type)) {
            if (isExemptEnv()) {
                lastExemptTick = tickCounter;
                lastMicroHopTick = -100;
                lastPositionDy = 0;
            }
            long now = System.nanoTime();
            if (lastFlyingNanos != 0 && (now - lastFlyingNanos) > 250_000_000L) {
                ignoreBurstUntilNanos = now + 150_000_000L;
                lastMicroHopTick = -100;
                lastPositionDy = 0;
                hasLastY = false;
            }
            lastFlyingNanos = now;
            WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);
            boolean onGround = flying.isOnGround();

            if (flying.hasPositionChanged()) {
                double y = flying.getLocation().getY();
                if (hasLastY && (tickCounter - lastExemptTick) > 10) {
                    double dy = y - lastY;
                    boolean freshPositionDy = (tickCounter - lastPositionTick) <= 2;
                    // Detect symmetrical packet-criticals micro-hop: small up (0.0001..0.11) followed by matching down
                    // Must violate vanilla gravity ((lastDy - 0.08) * 0.98) and originate from ground/flat motion
                    // so legit jump-crits at jump apex / Jump Boost / low ceilings NEVER false
                    double expectedGravityDy = (lastPositionDy - 0.08) * 0.98;
                    boolean violatesGravity = Math.abs(dy - expectedGravityDy) > 0.015;
                    boolean startedFromGround = prevPacketOnGround || Math.abs(prevDy) < 0.005;
                    if (checkPacketHop
                            && freshPositionDy
                            && !onGround && !lastPacketOnGround
                            && startedFromGround
                            && violatesGravity
                            && lastPositionDy > 0.0001 && lastPositionDy < 0.11
                            && dy < -0.0001 && dy > -0.11
                            && Math.abs(lastPositionDy + dy) < 0.015) {
                        lastMicroHopTick = tickCounter;
                        lastMicroHopAmp = lastPositionDy;
                    }
                    prevDy = lastDy;
                    lastDy = dy;
                    lastPositionDy = onGround ? 0 : dy;
                    lastPositionTick = onGround ? -100 : tickCounter;
                } else {
                    prevDy = 0;
                    lastDy = 0;
                    lastPositionDy = 0;
                    lastPositionTick = -100;
                }
                lastY = y;
                hasLastY = true;
            } else {
                // Rotation-only flying packets must not erase a fresh real Y delta (clients may interleave
                // a look packet between the up and down hop), but grounded or stale (>2 ticks) deltas must clear.
                prevDy = lastDy;
                lastDy = 0;
                if (onGround || (tickCounter - lastPositionTick) > 2) {
                    lastPositionDy = 0;
                    lastPositionTick = -100;
                }
            }

            prevPacketOnGround = lastPacketOnGround;
            lastPacketOnGround = onGround;
            if (!player.supportsEndTick()) {
                tickCounter++;
            }
            return;
        }

        if (event.isCancelled()) return;

        // Exempt 10 ticks after a legit Lunge/Dash Spear STAB so dash micro-arcs never false Criticals
        if (event.getPacketType() == PacketType.Play.Client.PLAYER_DIGGING
                && new WrapperPlayClientPlayerDigging(event).getAction() == DiggingAction.STAB) {
            lastExemptTick = tickCounter;
            return;
        }

        boolean isAttack = event.getPacketType() == PacketType.Play.Client.ATTACK;
        if (!isAttack && event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            WrapperPlayClientInteractEntity interact = new WrapperPlayClientInteractEntity(event);
            isAttack = interact.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK;
        }

        if (!isAttack) return;
        if (isExemptEnv()) {
            lastExemptTick = tickCounter;
            lastMicroHopTick = -100;
            lastPositionDy = 0;
            return;
        }
        if ((tickCounter - lastExemptTick) <= 10 || System.nanoTime() < ignoreBurstUntilNanos) return;

        // 1. Packet micro-hop Criticals (Wurst / Meteor / LiquidBounce packet crits)
        if (checkPacketHop && (tickCounter - lastMicroHopTick) <= 2) {
            lastMicroHopTick = -100;
            cancelFlagAndSuppress(event, String.format("packet-hop(dy=%.4f)", lastMicroHopAmp));
            return;
        }

        // 2. Ground-spoof Criticals: claiming airborne with dy == 0 while simulation knows player is on solid ground
        if (checkGroundSpoof
                && !lastPacketOnGround
                && !player.clientClaimsLastOnGround
                && player.onGround
                && player.lastOnGround
                && Math.abs(lastDy) < 1e-6) {
            groundSpoofBuffer += 1.0;
            if (groundSpoofBuffer >= 2.0) {
                groundSpoofBuffer = 1.0;
                cancelFlagAndSuppress(event, "ground-spoof(dy=0)");
            }
        } else {
            groundSpoofBuffer = Math.max(0, groundSpoofBuffer - 0.5);
        }
    }

    private void cancelFlagAndSuppress(PacketReceiveEvent event, String verbose) {
        if (flag(verbose)) {
            if (shouldModifyPackets() && cancelFlaggedHits) {
                event.setCancelled(true);
                player.onPacketCancel();
            }
            KillAura killAura = player.checkManager.get(KillAura.class);
            if (killAura != null) killAura.triggerDamageSuppression();
        }
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        this.enabled = config.getBooleanElse("Criticals.enabled", true);
        this.cancelFlaggedHits = config.getBooleanElse("Criticals.cancel-flagged-hits", true);
        this.checkPacketHop = config.getBooleanElse("Criticals.check-packet-hop", true);
        this.checkGroundSpoof = config.getBooleanElse("Criticals.check-ground-spoof", true);
    }
}
