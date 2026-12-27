package ac.grim.grimac.checks.impl.combat;

import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.checks.type.PacketSendListener;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.collisions.datatypes.SimpleCollisionBox;
import ac.grim.grimac.utils.data.packetentity.PacketEntity;
import ac.grim.grimac.utils.math.Vector3dm;
import ac.grim.grimac.utils.math.VectorUtils;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAttack;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import org.jetbrains.annotations.NotNull;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AutoCrystal (CrystalAura) & AutoAnchor (AnchorMacro) detector:
 * 1. Crystal Spawn-Reaction & Consistent-Delay Macro: attacking newly spawned End Crystals in <50ms or constant-delay spread <=15ms
 * 2. Crystal 0-Tick Place->Break Macro: placing and breaking an End Crystal in <25ms repeatedly
 * 3. Crystal Off-Angle & Silent-Snap: hitting End Crystals >70 deg off look vector or silent-snapping >35 deg and back
 * 4. 0/1-Tick AutoAnchor Combo: Place Anchor -> Charge Glowstone -> Detonate on same block in <=1 tick (<85ms wall-clock)
 * 5. 0-Tick Anchor Charge+Detonate Macro: Charge -> Hotbar Swap -> Detonate in 0 ticks (<25ms wall-clock)
 * 6. Off-Angle Anchor Placement/Detonation (>75 deg off look vector)
 */
@CheckData(name = "CrystalAnchor", stableKey = "grim.combat.crystal_anchor", description = "Used AutoCrystal, CrystalAura, or AutoAnchor macro")
public class CrystalAnchor extends Check implements PacketReceiveListener, PacketSendListener {

    private static final long INSTANT_WINDOW_NANOS = 25_000_000L; // 25ms wall-clock gate (stationary 1.9+ safe)
    private static final long ANCHOR_COMBO_WINDOW_NANOS = 85_000_000L;

    private boolean enabled;
    private boolean cancelFlaggedActions;
    private boolean checkCrystalReaction;
    private boolean checkCrystalAngle;
    private boolean checkCrystalSnap;
    private boolean checkAnchorMacro;
    private boolean checkAnchorAngle;
    private long minCrystalReactionMs;

    private long tickCounter = 0;
    private long lastFlyingNanos = 0;
    private long ignoreBurstUntilNanos = 0;
    private long lastTickEndNanos = 0;
    private long tickEndWindowStartNanos = 0;
    private int tickEndsInWindow = 0;

    // Raw incoming rotation tracking
    private float rawYaw = 0;
    private float rawPitch = 0;
    private float prevRawYaw = 0;
    private float prevRawPitch = 0;
    private boolean hasRawRot = false;
    private boolean hasPrevRawRot = false;

    // Latency-compensated End Crystal spawn receive timestamps (entityId -> nanos when client received spawn)
    private final Map<Integer, Long> crystalSpawnNanos = new ConcurrentHashMap<>();
    private final long[] recentCrystalReactMs = new long[4];
    private int crystalReactCount = 0;
    private int crystalReactIndex = 0;
    private long lastCrystalPlaceNanos = 0;
    private double crystalReactionBuffer = 0;
    private double crystalZeroTickBuffer = 0;
    private double crystalAngleBuffer = 0;

    // Silent-snap CrystalAura tracking
    private float preCrystalSnapYaw = 0;
    private long crystalSnapTick = -100;
    private double crystalSnapBuffer = 0;

    // AutoAnchor combo state (tick + wall-clock gated, stationary 1.9+ & server-spike proof)
    private long lastAnchorPlacePos = Long.MIN_VALUE;
    private long lastAnchorPlaceTick = -100;
    private long lastAnchorPlaceNanos = 0;
    private long lastAnchorChargePos = Long.MIN_VALUE;
    private long lastAnchorChargeTick = -100;
    private long lastAnchorChargeNanos = 0;
    private long lastSlotChangeTick = -100;
    private long lastSlotChangeNanos = 0;
    private double anchorMacroBuffer = 0;
    private double anchorAngleBuffer = 0;

    public CrystalAnchor(GrimPlayer player) {
        super(player);
    }


    private static boolean isItemKey(ItemStack item, String expected) {
        if (item == null || item.getType() == null) return false;
        String key = item.getType().getName().getKey();
        return key != null && expected.equalsIgnoreCase(key);
    }

    private static boolean isAnchorBlock(StateType type) {
        if (type == null) return false;
        return endsWithIgnoreCase(type.getName(), "respawn_anchor");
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

    private static Vector3i offsetByFace(Vector3i pos, BlockFace face) {
        if (face == null) return pos;
        return switch (face) {
            case UP -> new Vector3i(pos.getX(), pos.getY() + 1, pos.getZ());
            case DOWN -> new Vector3i(pos.getX(), pos.getY() - 1, pos.getZ());
            case NORTH -> new Vector3i(pos.getX(), pos.getY(), pos.getZ() - 1);
            case SOUTH -> new Vector3i(pos.getX(), pos.getY(), pos.getZ() + 1);
            case WEST -> new Vector3i(pos.getX() - 1, pos.getY(), pos.getZ());
            case EAST -> new Vector3i(pos.getX() + 1, pos.getY(), pos.getZ());
            default -> pos;
        };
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

    private double angleToBlock(Vector3i pos) {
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
        if (dist <= 0.75) return 0.0;

        double ang = angleFromRot(vx, vy, vz, dist, player.yaw, player.pitch);
        if (hasRawRot) {
            ang = Math.min(ang, angleFromRot(vx, vy, vz, dist, rawYaw, rawPitch));
        }
        if (hasPrevRawRot) {
            ang = Math.min(ang, angleFromRot(vx, vy, vz, dist, prevRawYaw, prevRawPitch));
        }
        return ang;
    }

    @Override
    public void onPacketSend(final PacketSendEvent event) {
        if (!enabled || player.disableGrim || isBedrockPlayer() || !checkCrystalReaction) return;

        if (event.getPacketType() == PacketType.Play.Server.SPAWN_ENTITY) {
            WrapperPlayServerSpawnEntity spawn = new WrapperPlayServerSpawnEntity(event);
            if (spawn.getEntityType() == EntityTypes.END_CRYSTAL) {
                final int entityId = spawn.getEntityId();
                player.latencyUtils.addRealTimeTask(player.lastTransactionSent.get(), () -> {
                    if (crystalSpawnNanos.size() > 64) {
                        crystalSpawnNanos.clear();
                    }
                    crystalSpawnNanos.put(entityId, System.nanoTime());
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
            WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);
            long now = System.nanoTime();
            if (lastFlyingNanos != 0 && (now - lastFlyingNanos) > 250_000_000L) {
                ignoreBurstUntilNanos = now + 150_000_000L;
                lastCrystalPlaceNanos = 0;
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
                crystalSnapTick = -100;
                lastAnchorPlacePos = Long.MIN_VALUE;
                lastAnchorPlaceTick = -100;
                lastAnchorPlaceNanos = 0;
                lastAnchorChargePos = Long.MIN_VALUE;
                lastAnchorChargeTick = -100;
                lastAnchorChargeNanos = 0;
                lastCrystalPlaceNanos = 0;
                crystalSpawnNanos.clear();
                hasRawRot = false;
                hasPrevRawRot = false;
                return;
            }

            // Evaluate CrystalAura silent-snap return (snapped >35 deg to hit crystal, then snapped right back)
            if (checkCrystalSnap && crystalSnapTick >= 0) {
                long dt = tickCounter - crystalSnapTick;
                float curYaw = hasRawRot ? rawYaw : player.yaw;
                if (dt >= 1 && dt <= 2) {
                    if (angleDiff(curYaw, preCrystalSnapYaw) < 10.0f) {
                        crystalSnapTick = -100;
                        crystalSnapBuffer += 1.0;
                        if (crystalSnapBuffer >= 2.0) {
                            crystalSnapBuffer = 1.0;
                            flagAndSuppress("crystal-snap(silent-aim)");
                        }
                    }
                } else if (dt > 2) {
                    crystalSnapTick = -100;
                    crystalSnapBuffer = Math.max(0, crystalSnapBuffer - 0.25);
                }
            }
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            lastSlotChangeTick = tickCounter;
            lastSlotChangeNanos = System.nanoTime();
            return;
        }

        if (event.isCancelled()) return;

        // --- A. End Crystal Attack Checks (AutoCrystal / CrystalAura) ---
        int attackedId = -1;
        if (event.getPacketType() == PacketType.Play.Client.ATTACK) {
            attackedId = new WrapperPlayClientAttack(event).getEntityId();
        } else if (event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            WrapperPlayClientInteractEntity interact = new WrapperPlayClientInteractEntity(event);
            if (interact.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
                attackedId = interact.getEntityId();
            }
        }

        if (attackedId != -1) {
            PacketEntity target = player.compensatedEntities.entityMap.get(attackedId);
            if (target != null && target.getType() == EntityTypes.END_CRYSTAL) {
                long now = System.nanoTime();

                // 1. Latency-compensated superhuman reaction time (<50ms from crystal spawn) + constant-delay macro
                if (checkCrystalReaction && now >= ignoreBurstUntilNanos) {
                    Long spawnNanos = crystalSpawnNanos.remove(attackedId);
                    if (spawnNanos != null) {
                        long reactMs = (now - spawnNanos) / 1_000_000L;
                        if (reactMs >= 0 && reactMs < minCrystalReactionMs) {
                            crystalReactionBuffer += 1.0;
                            if (crystalReactionBuffer >= 4.0) {
                                crystalReactionBuffer = 2.0;
                                cancelFlagAndSuppress(event, "crystal-reaction(" + reactMs + "ms)");
                                return;
                            }
                        } else {
                            crystalReactionBuffer = Math.max(0, crystalReactionBuffer - 0.5);
                        }

                        // Robotic fixed-delay AutoCrystal slider (4 reactions in min..200ms with <=15ms spread)
                        if (reactMs >= minCrystalReactionMs && reactMs <= 200L) {
                            recentCrystalReactMs[crystalReactIndex] = reactMs;
                            crystalReactIndex = (crystalReactIndex + 1) % recentCrystalReactMs.length;
                            if (crystalReactCount < recentCrystalReactMs.length) crystalReactCount++;
                            if (crystalReactCount == recentCrystalReactMs.length) {
                                long min = Long.MAX_VALUE, max = Long.MIN_VALUE, sum = 0;
                                for (long v : recentCrystalReactMs) {
                                    min = Math.min(min, v);
                                    max = Math.max(max, v);
                                    sum += v;
                                }
                                if ((max - min) <= 15L) {
                                    crystalReactCount = 0;
                                    cancelFlagAndSuppress(event, "crystal-macro(avg=" + (sum / recentCrystalReactMs.length) + "ms, spread=" + (max - min) + "ms)");
                                    return;
                                }
                            }
                        } else if (reactMs > 240L) {
                            crystalReactCount = 0;
                        }
                    }

                    // 2. 0-tick Place -> Break End Crystal macro (<25ms)
                    if (lastCrystalPlaceNanos > 0 && (now - lastCrystalPlaceNanos) < INSTANT_WINDOW_NANOS) {
                        lastCrystalPlaceNanos = 0;
                        crystalZeroTickBuffer += 1.0;
                        if (crystalZeroTickBuffer >= 3.0) {
                            crystalZeroTickBuffer = 1.5;
                            cancelFlagAndSuppress(event, "crystal-0tick(place->break)");
                            return;
                        }
                    } else {
                        crystalZeroTickBuffer = Math.max(0, crystalZeroTickBuffer - 0.5);
                    }
                }

                // 3. Behind-back / Off-Angle CrystalAura (>70 deg from look vector to closest crystal hitbox point)
                if (checkCrystalAngle && !player.inRealVehicle() && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) {
                    SimpleCollisionBox box = target.getPossibleCollisionBoxes();
                    if (box != null) {
                        double eyeX = player.x;
                        double eyeY = player.y + player.getEyeHeight();
                        double eyeZ = player.z;
                        Vector3dm closest = VectorUtils.cutBoxToVector(eyeX, eyeY, eyeZ, box);
                        double vx = closest.getX() - eyeX;
                        double vy = closest.getY() - eyeY;
                        double vz = closest.getZ() - eyeZ;
                        double dist = Math.sqrt(vx * vx + vy * vy + vz * vz);
                        if (dist > 0.75) {
                            double angleDeg = angleFromRot(vx, vy, vz, dist, player.yaw, player.pitch);
                            if (hasRawRot) {
                                angleDeg = Math.min(angleDeg, angleFromRot(vx, vy, vz, dist, rawYaw, rawPitch));
                            }
                            if (hasPrevRawRot) {
                                angleDeg = Math.min(angleDeg, angleFromRot(vx, vy, vz, dist, prevRawYaw, prevRawPitch));
                            }
                            if (angleDeg > 70.0) {
                                crystalAngleBuffer += 1.0;
                                if (crystalAngleBuffer >= 2.0) {
                                    crystalAngleBuffer = 1.0;
                                    cancelFlagAndSuppress(event, String.format("crystal-angle(deg=%.1f)", angleDeg));
                                    return;
                                }
                            } else {
                                crystalAngleBuffer = Math.max(0, crystalAngleBuffer - 0.5);
                            }
                        }
                    }
                }

                // 4. Arm silent-snap detection for CrystalAura
                if (checkCrystalSnap && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(3)) {
                    float curYaw = hasRawRot ? rawYaw : player.yaw;
                    float prevYaw = hasPrevRawRot ? prevRawYaw : player.lastYaw;
                    if (angleDiff(curYaw, prevYaw) > 35.0f) {
                        preCrystalSnapYaw = prevYaw;
                        crystalSnapTick = tickCounter;
                    }
                }
            }
            return;
        }

        // --- B. Respawn Anchor Checks (AutoAnchor / AnchorMacro) ---
        if (event.getPacketType() != PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) return;
        if (player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) return;

        long now = System.nanoTime();
        WrapperPlayClientPlayerBlockPlacement place = new WrapperPlayClientPlayerBlockPlacement(event);
        BlockFace face = place.getFace();
        Vector3i clickedPos = place.getBlockPosition();
        if (face == null || face == BlockFace.OTHER || clickedPos == null) return;

        InteractionHand hand = place.getHand();
        ItemStack usedItem = hand != null ? player.inventory.getItemInHand(hand) : player.inventory.getHeldItem();
        if (isItemKey(usedItem, "end_crystal")) {
            lastCrystalPlaceNanos = now;
            return;
        }

        boolean holdingAnchor = isItemKey(usedItem, "respawn_anchor");
        boolean holdingGlowstone = isItemKey(usedItem, "glowstone");

        StateType clickedType = player.compensatedWorld.getBlockType(clickedPos.getX(), clickedPos.getY(), clickedPos.getZ());
        boolean clickedAnchor = isAnchorBlock(clickedType) || (packPos(clickedPos) == lastAnchorPlacePos && (tickCounter - lastAnchorPlaceTick) <= 10);

        if (holdingAnchor && !clickedAnchor) {
            Vector3i placedPos = offsetByFace(clickedPos, face);
            if (checkAnchorAngle && !player.inRealVehicle()) {
                double ang = angleToBlock(clickedPos);
                if (ang > 75.0) {
                    anchorAngleBuffer += 1.0;
                    if (anchorAngleBuffer >= 2.0) {
                        anchorAngleBuffer = 1.0;
                        cancelFlagAndSuppress(event, String.format("anchor-angle(deg=%.1f)", ang));
                        return;
                    }
                } else {
                    anchorAngleBuffer = Math.max(0, anchorAngleBuffer - 0.5);
                }
            }
            lastAnchorPlacePos = packPos(placedPos);
            lastAnchorPlaceTick = tickCounter;
            lastAnchorPlaceNanos = now;
            return;
        }

        if (clickedAnchor) {
            long anchorKey = packPos(clickedPos);

            if (checkAnchorAngle && !player.inRealVehicle()) {
                double ang = angleToBlock(clickedPos);
                if (ang > 75.0) {
                    anchorAngleBuffer += 1.0;
                    if (anchorAngleBuffer >= 2.0) {
                        anchorAngleBuffer = 1.0;
                        cancelFlagAndSuppress(event, String.format("anchor-angle(deg=%.1f)", ang));
                        return;
                    }
                } else {
                    anchorAngleBuffer = Math.max(0, anchorAngleBuffer - 0.5);
                }
            }

            if (holdingGlowstone) {
                lastAnchorChargePos = anchorKey;
                lastAnchorChargeTick = tickCounter;
                lastAnchorChargeNanos = now;
            } else if (checkAnchorMacro && anchorKey == lastAnchorChargePos && now >= ignoreBurstUntilNanos) {
                long chargeToDetonateTicks = tickCounter - lastAnchorChargeTick;
                long placeToDetonateTicks = (anchorKey == lastAnchorPlacePos) ? (tickCounter - lastAnchorPlaceTick) : 999L;

                // 5. Full 3-step AutoAnchor combo (Place -> Charge -> Detonate) on same block in <=1 tick & <85ms
                if (placeToDetonateTicks <= 1 && lastAnchorPlaceNanos > 0
                        && (now - lastAnchorPlaceNanos) < ANCHOR_COMBO_WINDOW_NANOS) {
                    lastAnchorChargePos = Long.MIN_VALUE;
                    lastAnchorPlacePos = Long.MIN_VALUE;
                    cancelFlagAndSuppress(event, "anchor-0tick(combo=" + placeToDetonateTicks + "t)");
                    return;
                }

                // 6. 0-tick Charge -> Hotbar Swap -> Detonate macro on same anchor (<25ms wall-clock)
                if (chargeToDetonateTicks == 0 && lastSlotChangeTick == tickCounter
                        && lastAnchorChargeNanos > 0 && (now - lastAnchorChargeNanos) < INSTANT_WINDOW_NANOS
                        && (now - lastSlotChangeNanos) < INSTANT_WINDOW_NANOS) {
                    lastAnchorChargePos = Long.MIN_VALUE;
                    anchorMacroBuffer += 1.0;
                    if (anchorMacroBuffer >= 2.0) {
                        anchorMacroBuffer = 1.0;
                        cancelFlagAndSuppress(event, "anchor-macro(0-tick)");
                    }
                } else {
                    anchorMacroBuffer = Math.max(0, anchorMacroBuffer - 0.5);
                }
            }
        }
    }

    private void flagAndSuppress(String verbose) {
        if (flag(verbose)) {
            KillAura killAura = player.checkManager.get(KillAura.class);
            if (killAura != null) killAura.triggerDamageSuppression();
        }
    }

    private void cancelFlagAndSuppress(PacketReceiveEvent event, String verbose) {
        if (shouldModifyPackets() && cancelFlaggedActions) {
            event.setCancelled(true);
            player.onPacketCancel();
        }
        flagAndSuppress(verbose);
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        this.enabled = config.getBooleanElse("CrystalAnchor.enabled", true);
        this.cancelFlaggedActions = config.getBooleanElse("CrystalAnchor.cancel-flagged-actions", true);
        this.checkCrystalReaction = config.getBooleanElse("CrystalAnchor.check-crystal-reaction", true);
        this.checkCrystalAngle = config.getBooleanElse("CrystalAnchor.check-crystal-angle", true);
        this.checkCrystalSnap = config.getBooleanElse("CrystalAnchor.check-crystal-snap", true);
        this.checkAnchorMacro = config.getBooleanElse("CrystalAnchor.check-anchor-macro", true);
        this.checkAnchorAngle = config.getBooleanElse("CrystalAnchor.check-anchor-angle", true);
        this.minCrystalReactionMs = config.getLongElse("CrystalAnchor.min-crystal-reaction-ms", 50L);
    }
}
