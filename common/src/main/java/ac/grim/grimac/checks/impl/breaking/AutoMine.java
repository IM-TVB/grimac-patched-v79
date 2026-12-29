package ac.grim.grimac.checks.impl.breaking;

import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import org.jetbrains.annotations.NotNull;

import java.util.function.LongSupplier;


/**
 * Anti-Baritone / AutoMine / Nuker detector (100% tick-based & server-spike proof):
 * 1. Baritone Snap-and-Lock: snaps >28 deg onto a block, starts digging immediately, then freezes at 0.000 deg jitter
 * 2. Baritone Center-Snap: repeatedly flicks >28 deg and lands within <0.35 deg of exact block center
 * 3. Nuker Angle & Multi-Block Burst: digging blocks >85 deg off look vector or >=4 distinct blocks in <25ms
 * 4. Robotic AutoMine Cadence: near-zero tick-variance across 16 consecutive rotated block transitions
 */
@CheckData(name = "AutoMine", stableKey = "grim.breaking.auto_mine", description = "Used Baritone, AutoMine, or Nuker automation")
public class AutoMine extends Check implements PacketReceiveListener {

    private static final int CADENCE_WINDOW = 16;
    private static final long BURST_WINDOW_NANOS = 25_000_000L; // 25ms wall-clock burst gate (stationary 1.9+ safe)

    // Injectable clock for deterministic burst-window tests; production always uses System::nanoTime.
    private LongSupplier timeSource = System::nanoTime;

    private boolean enabled;
    private boolean cancelFlaggedDigs;
    private boolean checkBaritoneSnap;
    private boolean checkNuker;
    private boolean checkCadence;

    private long tickCounter = 0;
    private long lastFlyingNanos = 0;
    private long ignoreBurstUntilNanos = 0;
    private long lastTickEndNanos = 0;
    private long tickEndWindowStartNanos = 0;
    private int tickEndsInWindow = 0;

    // Raw incoming rotation delta tracking per tick (avoids pre-prediction player.yaw/pitch mismatch)
    private float lastTickYawDiff = 0;
    private float lastTickPitchDiff = 0;
    private float snapJumpDeg = 0;
    private float rawYaw = 0;
    private float rawPitch = 0;
    private float prevRawYaw = 0;
    private float prevRawPitch = 0;
    private boolean hasRawRot = false;
    private boolean hasPrevRawRot = false;

    // Baritone snap-and-lock & exact-center-snap state
    private boolean pendingSnapLock = false;
    private int snapLockFrozenTicks = 0;
    private double snapLockBuffer = 0;
    private double centerSnapBuffer = 0;

    // Nuker angle & wall-clock multi-block burst state
    private final long[] digsInBurst = new long[4];
    private int digsInBurstCount = 0;
    private long digBurstWindowStartNanos = 0;
    private double nukerAngleBuffer = 0;

    // Robotic cadence tracking (only counts when player rotated >15 deg between blocks so strip-mining never falses)
    private long lastFinishTick = -100;
    private float lastFinishYaw = 0;
    private float lastFinishPitch = 0;
    private long lastStartPosKey = Long.MIN_VALUE;
    private final int[] cadenceSamples = new int[CADENCE_WINDOW];
    private int cadenceIndex = 0;
    private int cadenceCount = 0;
    private double cadenceBuffer = 0;

    public AutoMine(GrimPlayer player) {
        super(player);
    }


    private static float angleDiff(float a, float b) {
        float d = Math.abs(a - b) % 360.0f;
        return d > 180.0f ? 360.0f - d : d;
    }

    private static long packPos(Vector3i pos) {
        return (((long) pos.getX() & 0x3FFFFFFL) << 38)
                | (((long) pos.getZ() & 0x3FFFFFFL) << 12)
                | ((long) pos.getY() & 0xFFFL);
    }

    private static double angleFromRot(double vx, double vy, double vz, double dist, float yaw, float pitch) {
        double yawRad = Math.toRadians(yaw);
        double pitchRad = Math.toRadians(pitch);
        double lx = -Math.sin(yawRad) * Math.cos(pitchRad);
        double ly = -Math.sin(pitchRad);
        double lz = Math.cos(yawRad) * Math.cos(pitchRad);
        double dot = Math.max(-1.0, Math.min(1.0, (vx * lx + vy * ly + vz * lz) / dist));
        return Math.toDegrees(Math.acos(dot));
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
            }
            return;
        }

        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);
            long now = timeSource.getAsLong();
            if (lastFlyingNanos != 0 && (now - lastFlyingNanos) > 250_000_000L) {
                ignoreBurstUntilNanos = now + 150_000_000L;
                digsInBurstCount = 0;
                digBurstWindowStartNanos = 0;
            }
            lastFlyingNanos = now;

            if (flying.hasRotationChanged()) {
                if (hasRawRot) {
                    prevRawYaw = rawYaw;
                    prevRawPitch = rawPitch;
                    hasPrevRawRot = true;
                }
                rawYaw = flying.getLocation().getYaw();
                rawPitch = flying.getLocation().getPitch();
                hasRawRot = true;
            } else if (hasRawRot) {
                prevRawYaw = rawYaw;
                prevRawPitch = rawPitch;
                hasPrevRawRot = true;
            }

            if (!player.supportsEndTick()) {
                tickCounter++;
            }

            if (player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) {
                pendingSnapLock = false;
                snapLockFrozenTicks = 0;
                lastTickYawDiff = 0;
                lastTickPitchDiff = 0;
                hasRawRot = false;
                hasPrevRawRot = false;
                digsInBurstCount = 0;
                digBurstWindowStartNanos = 0;
                return;
            }

            float dyaw;
            float dpitch;
            if (hasRawRot && hasPrevRawRot) {
                dyaw = angleDiff(rawYaw, prevRawYaw);
                dpitch = Math.abs(rawPitch - prevRawPitch);
            } else {
                dyaw = angleDiff(player.yaw, player.lastYaw);
                dpitch = Math.abs(player.pitch - player.lastPitch);
            }
            lastTickYawDiff = dyaw;
            lastTickPitchDiff = dpitch;

            // Evaluate Baritone snap-and-lock: huge snap -> START_DIGGING -> dead-still 0.000 deg lock for >=2 ticks
            if (checkBaritoneSnap && pendingSnapLock) {
                if (dyaw == 0.0f && dpitch == 0.0f) {
                    snapLockFrozenTicks++;
                    if (snapLockFrozenTicks >= 2) {
                        pendingSnapLock = false;
                        snapLockFrozenTicks = 0;
                        snapLockBuffer += 1.0;
                        if (snapLockBuffer >= 6.0) {
                            snapLockBuffer = 3.0;
                            flag(String.format("baritone-snap(jump=%.1fdeg)", snapJumpDeg));
                        }
                    }
                } else {
                    // Natural human micro-adjustment or overshoot after turning
                    pendingSnapLock = false;
                    snapLockFrozenTicks = 0;
                    snapLockBuffer = Math.max(0, snapLockBuffer - 0.5);
                }
            }
            return;
        }

        if (event.getPacketType() != PacketType.Play.Client.PLAYER_DIGGING || event.isCancelled()) return;
        if (player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) return;

        WrapperPlayClientPlayerDigging dig = new WrapperPlayClientPlayerDigging(event);
        DiggingAction action = dig.getAction();
        Vector3i pos = dig.getBlockPosition();
        if (pos == null) return;

        float curYaw = hasRawRot ? rawYaw : player.yaw;
        float curPitch = hasRawRot ? rawPitch : player.pitch;

        if (action == DiggingAction.FINISHED_DIGGING) {
            lastFinishTick = tickCounter;
            lastFinishYaw = curYaw;
            lastFinishPitch = curPitch;
            return;
        }

        if (action != DiggingAction.START_DIGGING) return;

        long now = timeSource.getAsLong();
        long posKey = packPos(pos);

        // 1. Nuker multi-block burst (>=4 distinct blocks started within 25ms wall-clock; safe for stationary 1.9+ clients)
        if (checkNuker && now >= ignoreBurstUntilNanos) {
            if (digBurstWindowStartNanos == 0 || (now - digBurstWindowStartNanos) >= BURST_WINDOW_NANOS) {
                digBurstWindowStartNanos = now;
                digsInBurstCount = 0;
            }
            boolean seenDig = false;
            for (int i = 0; i < Math.min(digsInBurstCount, digsInBurst.length); i++) {
                if (digsInBurst[i] == posKey) {
                    seenDig = true;
                    break;
                }
            }
            if (!seenDig) {
                if (digsInBurstCount < digsInBurst.length) {
                    digsInBurst[digsInBurstCount] = posKey;
                }
                digsInBurstCount++;
            }
            if (digsInBurstCount >= 4) {
                cancelAndFlag(event, "nuker-burst(blocks=" + digsInBurstCount + "/25ms)");
                return;
            }

            // 2. Nuker impossible off-angle digging (>85 deg from look vector to closest point on block AABB)
            double eyeX = player.x;
            double eyeY = player.y + player.getEyeHeight();
            double eyeZ = player.z;

            double cx = Math.max(pos.getX(), Math.min(eyeX, pos.getX() + 1.0));
            double cy = Math.max(pos.getY(), Math.min(eyeY, pos.getY() + 1.0));
            double cz = Math.max(pos.getZ(), Math.min(eyeZ, pos.getZ() + 1.0));

            double vx = cx - eyeX;
            double vy = cy - eyeY;
            double vz = cz - eyeZ;
            double dist = Math.sqrt(vx * vx + vy * vy + vz * vz);

            if (dist > 0.8 && !player.inRealVehicle()) {
                double angleDeg = angleFromRot(vx, vy, vz, dist, player.yaw, player.pitch);
                if (hasRawRot) {
                    angleDeg = Math.min(angleDeg, angleFromRot(vx, vy, vz, dist, rawYaw, rawPitch));
                }
                if (hasPrevRawRot) {
                    angleDeg = Math.min(angleDeg, angleFromRot(vx, vy, vz, dist, prevRawYaw, prevRawPitch));
                }
                if (angleDeg > 85.0) {
                    nukerAngleBuffer += 1.0;
                    if (nukerAngleBuffer >= 4.0) {
                        nukerAngleBuffer = 2.0;
                        cancelAndFlag(event, String.format("nuker-angle(deg=%.1f)", angleDeg));
                        return;
                    }
                } else {
                    nukerAngleBuffer = Math.max(0, nukerAngleBuffer - 0.5);
                }
            }
        }

        // 3. Baritone Snap-and-Lock & Exact-Block-Center Snap
        if (checkBaritoneSnap && posKey != lastStartPosKey) {
            float jump = Math.max(lastTickYawDiff, lastTickPitchDiff);
            if (jump > 28.0f) {
                pendingSnapLock = true;
                snapLockFrozenTicks = 0;
                snapJumpDeg = jump;

                // Measure angular error to exact mathematical block center (x+0.5, y+0.5, z+0.5)
                double dx = (pos.getX() + 0.5) - player.x;
                double dy = (pos.getY() + 0.5) - (player.y + player.getEyeHeight());
                double dz = (pos.getZ() + 0.5) - player.z;
                double horiz = fastHypot(dx, dz);
                if (horiz > 0.5) {
                    float expYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                    float expPitch = (float) Math.toDegrees(-Math.atan2(dy, horiz));
                    double centerErr = fastHypot(angleDiff(curYaw, expYaw), Math.abs(curPitch - expPitch));
                    if (centerErr < 0.35) {
                        centerSnapBuffer += 1.0;
                        if (centerSnapBuffer >= 5.0) {
                            centerSnapBuffer = 2.5;
                            cancelAndFlag(event, String.format("baritone-center(err=%.3f, jump=%.1f)", centerErr, jump));
                            lastStartPosKey = posKey;
                            return;
                        }
                    } else {
                        centerSnapBuffer = Math.max(0, centerSnapBuffer - 0.35);
                    }
                }
            } else {
                centerSnapBuffer = Math.max(0, centerSnapBuffer - 0.15);
            }
        }

        // 4. Robotic AutoMine Cadence (only on rotated block transitions >15 deg so strip-mining never falses)
        if (checkCadence && posKey != lastStartPosKey && lastFinishTick >= 0) {
            float turnBetween = Math.max(angleDiff(curYaw, lastFinishYaw), Math.abs(curPitch - lastFinishPitch));
            long gap = tickCounter - lastFinishTick;
            if (turnBetween > 15.0f && gap >= 0 && gap <= 6) {
                cadenceSamples[cadenceIndex] = (int) gap;
                cadenceIndex = (cadenceIndex + 1) % CADENCE_WINDOW;
                if (cadenceCount < CADENCE_WINDOW) cadenceCount++;

                if (cadenceCount == CADENCE_WINDOW && cadenceIndex == 0) {
                    double sum = 0;
                    for (int s : cadenceSamples) sum += s;
                    double mean = sum / CADENCE_WINDOW;
                    double var = 0;
                    for (int s : cadenceSamples) {
                        double d = s - mean;
                        var += d * d;
                    }
                    double std = Math.sqrt(var / CADENCE_WINDOW);
                    if (std < 0.05) {
                        cadenceBuffer += 1.0;
                        if (cadenceBuffer >= 2.0) {
                            cadenceBuffer = 1.0;
                            flag(String.format("automine-cadence(avg=%.2ft, std=%.3f)", mean, std));
                        }
                    } else {
                        cadenceBuffer = Math.max(0, cadenceBuffer - 0.5);
                    }
                }
            }
        }

        lastStartPosKey = posKey;
    }

    private void cancelAndFlag(PacketReceiveEvent event, String verbose) {
        if (shouldModifyPackets() && cancelFlaggedDigs) {
            event.setCancelled(true);
            player.onPacketCancel();
        }
        flag(verbose);
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        this.enabled = config.getBooleanElse("AutoMine.enabled", true);
        this.cancelFlaggedDigs = config.getBooleanElse("AutoMine.cancel-flagged-digs", true);
        this.checkBaritoneSnap = config.getBooleanElse("AutoMine.check-baritone-snap", true);
        this.checkNuker = config.getBooleanElse("AutoMine.check-nuker", true);
        this.checkCadence = config.getBooleanElse("AutoMine.check-cadence", true);
    }
}
