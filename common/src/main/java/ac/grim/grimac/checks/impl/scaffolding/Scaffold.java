package ac.grim.grimac.checks.impl.scaffolding;

import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.potion.PotionTypes;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import org.jetbrains.annotations.NotNull;

/**
 * Vulcan / Matrix / Intave-style Scaffold detector:
 * 1. Pitch-Snap Scaffold (snaps pitch down to place under feet, then snaps right back up in 1-2 ticks)
 * 2. Sprint-Scaffold (continuous bridging over air under feet while sprinting horizontally with 0 sneak)
 * 3. Impossible Downward Place Angle (placing blocks directly under feet while looking straight/up)
 * 4. ChestAura (opening a container while looking >75 deg away using both current & previous tick rotation)
 * 5. FastPlace (wall-clock & CLIENT_TICK_END safe rapid placement burst detector)
 */
@CheckData(name = "Scaffold", stableKey = "grim.scaffolding.scaffold", description = "Used automated Scaffold / AutoBridge placement")
public class Scaffold extends Check implements PacketReceiveListener {

    private static final long FAST_PLACE_BURST_NANOS = 60_000_000L; // 60ms burst window (stationary 1.9+ safe)

    private boolean enabled;
    private boolean cancelFlaggedPlaces;
    private boolean checkPitchSnap;
    private boolean checkSprintBridge;
    private boolean checkInvalidPitch;
    private boolean checkFastPlace;
    private boolean checkChestAura;

    private long tickCounter = 0;
    private double lastX = 0;
    private double lastZ = 0;
    private boolean hasLastPos = false;
    private double lastHorizSpeed = 0;

    // Raw incoming rotation tracking (pre-prediction safe)
    private boolean hasRawRot = false;
    private float rawYaw = 0;
    private float rawPitch = 0;
    private float prevRawYaw = 0;
    private float prevRawPitch = 0;

    // Pitch snap-back tracking (separate from bridge streak tick so normal places don't block decay)
    private float prePlacePitch = 0;
    private float placePitch = 0;
    private long lastSnapCandidateTick = -100;
    private long lastBridgePlaceTick = -100;
    private double snapBuffer = 0;

    // Continuous sprint-bridging tracking
    private int sprintBridgeStreak = 0;
    private double invalidPitchBuffer = 0;

    // FastPlace & CLIENT_TICK_END tracking
    private int placesThisTick = 0;
    private long burstStartNanos = 0;
    private final int[] recentPlaceTicks = new int[20];
    private int placeRingIdx = 0;
    private int placesIn20Ticks = 0;
    private double chestAuraBuffer = 0;
    private double fastPlaceBuffer = 0;
    private long lastFlyingNanos = 0;
    private long ignoreBurstUntilNanos = 0;
    private long lastTickEndNanos = 0;
    private long tickEndWindowStartNanos = 0;
    private int tickEndsInWindow = 0;

    public Scaffold(GrimPlayer player) {
        super(player);
    }

    private void rollTickWindow() {
        int oldIdx = placeRingIdx % 20;
        placesIn20Ticks -= recentPlaceTicks[oldIdx];
        recentPlaceTicks[oldIdx] = placesThisTick;
        placesIn20Ticks += placesThisTick;
        placeRingIdx++;
        if (placesThisTick == 0) {
            fastPlaceBuffer = Math.max(0, fastPlaceBuffer - 0.1);
        }
        placesThisTick = 0;
        tickCounter++;
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        if (!enabled || player.disableGrim || isBedrockPlayer()) return;
        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR) return;

        // Advance tick window on validated CLIENT_TICK_END (1.21.2+) so stationary right-clickers never false FastPlace
        if (event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END && player.supportsEndTick()) {
            long now = System.nanoTime();
            if (tickEndWindowStartNanos == 0 || (now - tickEndWindowStartNanos) >= 1_000_000_000L) {
                tickEndWindowStartNanos = now;
                tickEndsInWindow = 0;
            }
            if (tickEndsInWindow < 22 && (lastTickEndNanos == 0 || (now - lastTickEndNanos) >= 30_000_000L)) {
                tickEndsInWindow++;
                lastTickEndNanos = now;
                lastHorizSpeed = 0;
                rollTickWindow();
            }
            return;
        }

        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            long now = System.nanoTime();
            if (lastFlyingNanos != 0 && (now - lastFlyingNanos) > 250_000_000L) {
                ignoreBurstUntilNanos = now + 400_000_000L;
                placesThisTick = 0;
            }
            lastFlyingNanos = now;
            WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);

            boolean recentTeleport = player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5);
            if (recentTeleport) {
                hasLastPos = false;
                lastHorizSpeed = 0;
                lastSnapCandidateTick = -100;
                placePitch = 0;
                sprintBridgeStreak = 0;
            } else if (flying.hasPositionChanged()) {
                double x = flying.getLocation().getX();
                double z = flying.getLocation().getZ();
                if (hasLastPos) {
                    lastHorizSpeed = fastHypot(x - lastX, z - lastZ);
                } else {
                    lastHorizSpeed = 0;
                }
                lastX = x;
                lastZ = z;
                hasLastPos = true;
            } else {
                // Player did not move this tick; clear stale speed so stopping on a bridge never falses sprint-bridge
                lastHorizSpeed = 0;
            }

            if (flying.hasRotationChanged()) {
                float nyaw = flying.getLocation().getYaw();
                float npitch = flying.getLocation().getPitch();
                if (hasRawRot) {
                    prevRawYaw = rawYaw;
                    prevRawPitch = rawPitch;
                } else {
                    prevRawYaw = nyaw;
                    prevRawPitch = npitch;
                    hasRawRot = true;
                }
                rawYaw = nyaw;
                rawPitch = npitch;
            } else if (hasRawRot) {
                prevRawYaw = rawYaw;
                prevRawPitch = rawPitch;
            }

            // 1. Check for Pitch Snap-Back right after placing a bridge block under feet (teleport-safe)
            if (checkPitchSnap && !recentTeleport && hasRawRot && lastSnapCandidateTick >= 0 && placePitch > 65.0f) {
                long dt = tickCounter - lastSnapCandidateTick;
                if (dt >= 1 && dt <= 2) {
                    float pitchRise = placePitch - rawPitch;
                    if (pitchRise > 35.0f && Math.abs(rawPitch - prePlacePitch) < 12.0f) {
                        float downPitch = placePitch;
                        lastSnapCandidateTick = -100;
                        placePitch = 0;
                        snapBuffer += 1.0;
                        if (snapBuffer >= 3.0) {
                            snapBuffer = 1.5;
                            flag(String.format("pitch-snap(down=%.1f, up=%.1f)", downPitch, rawPitch));
                        }
                    }
                } else if (dt > 2) {
                    lastSnapCandidateTick = -100;
                    placePitch = 0;
                    snapBuffer = Math.max(0, snapBuffer - 0.25);
                }
            }

            if ((tickCounter - lastBridgePlaceTick) > 25) {
                sprintBridgeStreak = 0;
            }

            if (!player.supportsEndTick()) {
                rollTickWindow();
            }
            return;
        }

        if (event.getPacketType() != PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT
                || event.isCancelled()
                || isFastExpPacket(event)
                || isSpearDashMacroExempt(400L)) {
            return;
        }

        WrapperPlayClientPlayerBlockPlacement place = new WrapperPlayClientPlayerBlockPlacement(event);
        BlockFace face = place.getFace();
        if (face == null || face == BlockFace.OTHER) return;

        Vector3i pos = place.getBlockPosition();
        if (pos == null) return;

        long now = System.nanoTime();
        float curYaw = hasRawRot ? rawYaw : player.yaw;
        float curPitch = hasRawRot ? rawPitch : player.pitch;
        float prevYaw = hasRawRot ? prevRawYaw : player.lastYaw;
        float prevPitch = hasRawRot ? prevRawPitch : player.lastPitch;

        // 0a. Vulcan/Matrix ChestAura: opening a container while looking >75 deg away (checks both cur & prev tick rotation)
        StateType targetBlock = player.compensatedWorld.getBlockType(pos.getX(), pos.getY(), pos.getZ());
        boolean isContainer = targetBlock == StateTypes.CHEST || targetBlock == StateTypes.TRAPPED_CHEST
                || targetBlock == StateTypes.BARREL || targetBlock == StateTypes.ENDER_CHEST
                || (targetBlock != null && endsWithIgnoreCase(targetBlock.getName(), "shulker_box"));
        if (checkChestAura && isContainer && !player.inRealVehicle()
                && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) {
            double eyeX = player.x, eyeY = player.y + player.getEyeHeight(), eyeZ = player.z;
            double cx = Math.max(pos.getX(), Math.min(eyeX, pos.getX() + 1.0));
            double cy = Math.max(pos.getY(), Math.min(eyeY, pos.getY() + 1.0));
            double cz = Math.max(pos.getZ(), Math.min(eyeZ, pos.getZ() + 1.0));
            double vx = cx - eyeX, vy = cy - eyeY, vz = cz - eyeZ;
            double dist = Math.sqrt(vx * vx + vy * vy + vz * vz);
            if (dist > 0.75) {
                double angleCur = lookAngleDeg(vx, vy, vz, dist, curYaw, curPitch);
                double anglePrev = lookAngleDeg(vx, vy, vz, dist, prevYaw, prevPitch);
                double minAngle = Math.min(angleCur, anglePrev);
                if (minAngle > 75.0) {
                    chestAuraBuffer += 1.0;
                    if (chestAuraBuffer >= 2.0) {
                        chestAuraBuffer = 1.0;
                        cancelAndFlag(event, String.format("chest-aura(deg=%.1f)", minAngle));
                        return;
                    }
                } else {
                    chestAuraBuffer = Math.max(0, chestAuraBuffer - 0.5);
                }
            }
        }

        // 0b. Vulcan/Matrix FastPlace (wall-clock burst gated so stationary 1.9+ players never false)
        if (checkFastPlace && !isContainer && now >= ignoreBurstUntilNanos) {
            if (burstStartNanos == 0 || (now - burstStartNanos) > FAST_PLACE_BURST_NANOS) {
                burstStartNanos = now;
                placesThisTick = 1;
            } else {
                placesThisTick++;
            }
            if (placesThisTick >= 4 || (placesIn20Ticks + placesThisTick) >= 24) {
                fastPlaceBuffer += 1.0;
                if (fastPlaceBuffer >= 3.0) {
                    fastPlaceBuffer = 1.5;
                    cancelAndFlag(event, "fast-place(tick=" + placesThisTick + ", 20t=" + (placesIn20Ticks + placesThisTick) + ")");
                    return;
                }
            }
        }

        // Bridging checks below only apply to horizontal side-face placements (not UP/DOWN)
        if (face == BlockFace.UP || face == BlockFace.DOWN) return;

        // Check if player is placing a horizontal side-face block directly beneath their feet (bridging)
        double dyBelowFeet = player.y - (pos.getY() + 1.0);
        double horizDist = fastHypot((pos.getX() + 0.5) - player.x, (pos.getZ() + 0.5) - player.z);
        boolean isUnderFeetBridge = dyBelowFeet >= -0.2 && dyBelowFeet <= 1.15 && horizDist <= 2.2;
        if (!isUnderFeetBridge) return;

        // 2. Impossible upward/straight pitch while placing a bridge block strictly below feet
        //    Requires standing/sneaking eye height (>=1.2) so crawling/swimming (0.4 eye height) never falses
        if (checkInvalidPitch && dyBelowFeet >= 0.0
                && player.getEyeHeight() >= 1.2 && !player.isSwimming && !player.isGliding
                && curPitch < 10.0f && prevPitch < 10.0f && !player.inRealVehicle()) {
            invalidPitchBuffer += 1.0;
            if (invalidPitchBuffer >= 2.0) {
                invalidPitchBuffer = 1.0;
                cancelAndFlag(event, String.format("invalid-pitch(pitch=%.1f)", curPitch));
                return;
            }
        } else {
            invalidPitchBuffer = Math.max(0, invalidPitchBuffer - 0.5);
        }

        // 3. Continuous full-speed sprint-bridging over air/void with zero sneaking
        //    Scales with Speed potion, exempts Ice/Slime, and verifies the placed block is actually over air (not road/floor building)
        int speedAmp = player.compensatedEntities.getPotionLevelForPlayer(PotionTypes.SPEED).orElse(-1);
        double speedMult = speedAmp >= 0 ? (1.0 + 0.2 * (speedAmp + 1)) : 1.0;
        StateType belowPlaced = player.compensatedWorld.getBlockType(
                pos.getX() + face.getModX(),
                pos.getY() + face.getModY() - 1,
                pos.getZ() + face.getModZ());
        boolean overAir = belowPlaced == StateTypes.AIR || belowPlaced == StateTypes.CAVE_AIR || belowPlaced == StateTypes.VOID_AIR;

        if (checkSprintBridge && dyBelowFeet >= 0.0 && overAir
                && player.isSprinting && !player.isSneaking
                && lastHorizSpeed > 0.23 * speedMult
                && curPitch > 45.0f && player.onGround
                && !player.isGliding && !player.inRealVehicle()
                && !player.uncertaintyHandler.isSteppingOnIce
                && !player.uncertaintyHandler.isSteppingOnSlime) {
            if ((tickCounter - lastBridgePlaceTick) <= 12) {
                sprintBridgeStreak++;
            } else {
                sprintBridgeStreak = 1;
            }
            if (sprintBridgeStreak >= 7) {
                int reported = sprintBridgeStreak;
                sprintBridgeStreak = 3;
                cancelAndFlag(event, String.format("sprint-bridge(streak=%d, spd=%.2f)", reported, lastHorizSpeed));
                return;
            }
        } else if (player.isSneaking || !player.isSprinting || !overAir) {
            sprintBridgeStreak = Math.max(0, sprintBridgeStreak - 2);
        }

        // Record pitch state for snap-back check using raw pre-prediction pitch
        if (curPitch - prevPitch > 30.0f && curPitch > 65.0f) {
            prePlacePitch = prevPitch;
            placePitch = curPitch;
            lastSnapCandidateTick = tickCounter;
        }
        lastBridgePlaceTick = tickCounter;
    }

    private static double lookAngleDeg(double vx, double vy, double vz, double dist, float yaw, float pitch) {
        double yawRad = Math.toRadians(yaw);
        double pitchRad = Math.toRadians(pitch);
        double lx = -Math.sin(yawRad) * Math.cos(pitchRad);
        double ly = -Math.sin(pitchRad);
        double lz = Math.cos(yawRad) * Math.cos(pitchRad);
        double dot = Math.max(-1.0, Math.min(1.0, (vx * lx + vy * ly + vz * lz) / dist));
        return Math.toDegrees(Math.acos(dot));
    }

    private void cancelAndFlag(PacketReceiveEvent event, String verbose) {
        if (shouldModifyPackets() && cancelFlaggedPlaces) {
            event.setCancelled(true);
            player.onPacketCancel();
        }
        flag(verbose);
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        this.enabled = config.getBooleanElse("Scaffold.enabled", true);
        this.cancelFlaggedPlaces = config.getBooleanElse("Scaffold.cancel-flagged-places", true);
        this.checkPitchSnap = config.getBooleanElse("Scaffold.check-pitch-snap", true);
        this.checkSprintBridge = config.getBooleanElse("Scaffold.check-sprint-bridge", true);
        this.checkInvalidPitch = config.getBooleanElse("Scaffold.check-invalid-pitch", true);
        this.checkFastPlace = config.getBooleanElse("Scaffold.check-fast-place", true);
        this.checkChestAura = config.getBooleanElse("Scaffold.check-chest-aura", true);
    }
}
