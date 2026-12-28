// This file was designed and is an original check for GrimAC
// Copyright (C) 2021 DefineOutside
//
// This program is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published by
// the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program.  If not, see <http://www.gnu.org/licenses/>.
package ac.grim.grimac.checks.impl.combat;

import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.api.storage.verbose.Verbose;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.collisions.HitboxData;
import ac.grim.grimac.utils.collisions.datatypes.CollisionBox;
import ac.grim.grimac.utils.collisions.datatypes.SimpleCollisionBox;
import ac.grim.grimac.utils.data.HitData;
import ac.grim.grimac.utils.data.packetentity.PacketEntity;
import ac.grim.grimac.utils.data.packetentity.PacketEntitySizeable;
import ac.grim.grimac.utils.data.packetentity.dragon.PacketEntityEnderDragonPart;
import ac.grim.grimac.utils.enums.Pose;
import ac.grim.grimac.utils.math.Vector3dm;
import ac.grim.grimac.utils.math.VectorUtils;
import ac.grim.grimac.utils.nmsutil.GetBoundingBox;
import ac.grim.grimac.utils.nmsutil.ReachUtils;
import ac.grim.grimac.utils.nmsutil.WorldRayTrace;
import ac.grim.grimac.utils.viaversion.ViaVersionUtil;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemAttackRange;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAttack;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.viaversion.viaversion.api.Via;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

// You may not copy the check unless you are licensed under GPL
@CheckData(name = "Reach", stableKey = "grim.combat.reach", description = "Attacked an entity from too far away")
public class Reach extends Check implements PacketReceiveListener {
    private static final Verbose V = Verbose.of("{f64:%.5f} blocks, type={entity}");

    private static final List<EntityType> blacklisted = Arrays.asList(
            EntityTypes.BOAT,
            EntityTypes.CHEST_BOAT,
            EntityTypes.SHULKER);
    private static final CheckResult NONE = new CheckResult(ResultType.NONE, 0, 0, false, "");
    // Only one flag per reach attack, per entity, per tick.
    // We store position because lastX isn't reliable on teleports.
    private final Int2ObjectMap<InteractionData> playerAttackQueue = new Int2ObjectOpenHashMap<>();

    private boolean cancelImpossibleHits;
    private double threshold;
    private double cancelBuffer; // Aggressively cancel impossible hits after flagging
    private double maxCancelBuffer;
    private double cancelBufferDecay;

    // Hardened hitbox & reach bypass mitigations (tuned for zero false positives)
    private boolean strictEyeHeight;
    private int eyeHeightTransitionTicks;
    private boolean strictLookVectors;
    private boolean checkInVehicle;
    private double vehicleExtraReach;
    private double vehicleExtraHitbox;
    private boolean blockBlatantHitbox;
    private double blatantHitboxCancelMargin;
    private boolean checkWallHit;
    private double wallHitMargin;
    private double strictBufferThreshold;
    private int strictWindowHits;
    private int strictWindowMaxMisses;
    private int closetReachWindowMax;
    private int maxBacktrackPingDiff;
    private double backtrackServerExtraReach;
    private double maxServerReachCap;

    // Pose transition tracking to close the 1.22-block eye-height loophole
    private long movementTickCounter = 0;
    private long lastStandingTick = -100;
    private long lastSneakingTick = -100;
    private long lastLowPoseTick = -100;

    // Secondary buffers & rolling statistical windows for subtle hitbox/reach & backtrack abuse
    private double strictHitboxBuffer = 0;
    private double strictReachBuffer = 0;
    private double liveHitboxBuffer = 0;
    private double verticalHitboxBuffer = 0;
    private double tightReachBuffer = 0;
    private double backtrackBuffer = 0;
    private double tightReachBufferThreshold;
    private boolean[] strictMissHistory = new boolean[20];
    private boolean[] closetReachHistory = new boolean[20];
    private int historyIndex = 0;
    private int historyCount = 0;

    public Reach(GrimPlayer player) {
        super(player);
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        final PacketTypeCommon type = event.getPacketType();
        if (!player.disableGrim && !event.isCancelled()) {
            if (type == PacketType.Play.Client.ATTACK) {
                WrapperPlayClientAttack packet = new WrapperPlayClientAttack(event);
                onInteract(event, packet.getEntityId(), InteractionHand.MAIN_HAND);
            } else if (type == PacketType.Play.Client.INTERACT_ENTITY) {
                WrapperPlayClientInteractEntity packet = new WrapperPlayClientInteractEntity(event);
                onInteract(event, packet.getEntityId(), packet.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK ? InteractionHand.MAIN_HAND : packet.getHand());
            }
        }

        if (WrapperPlayClientPlayerFlying.isFlying(type)) {
            updatePoseTracking();
        }

        // If the player set their look, or we know they have a new tick
        if (isUpdate(type)) {
            // Transactions can arrive between ATTACK and the tick's movement packet, where the look is still a
            // tick behind. Look-vector checks are only reliable once a movement packet / tick end arrived.
            boolean lookCurrent = WrapperPlayClientPlayerFlying.isFlying(type)
                    || (type == PacketType.Play.Client.CLIENT_TICK_END && player.supportsEndTickPreVia());
            tickBetterReachCheckWithAngle(lookCurrent);
        }
    }

    private static float angleDiff(float a, float b) {
        float diff = Math.abs(a - b) % 360.0f;
        return diff > 180.0f ? 360.0f - diff : diff;
    }

    private void updatePoseTracking() {
        movementTickCounter++;
        Pose pose = player.pose;
        if (pose == Pose.STANDING && !player.isSneaking) {
            lastStandingTick = movementTickCounter;
        }
        if (pose == Pose.CROUCHING || pose == Pose.NINE_CROUCHING || player.isSneaking) {
            lastSneakingTick = movementTickCounter;
        }
        if (pose == Pose.SWIMMING || pose == Pose.FALL_FLYING || pose == Pose.SPIN_ATTACK
                || player.isGliding || player.wasTouchingWater || player.isRiptidePose) {
            lastLowPoseTick = movementTickCounter;
        }
    }

    private double[] getScopedEyeHeights() {
        if (!strictEyeHeight
                || movementTickCounter < 10
                || player.getClientVersion().isOlderThan(ClientVersion.V_1_9)
                || player.inRealVehicle()
                || isBedrockPlayer()) {
            return player.getPossibleEyeHeights();
        }

        double scale = player.compensatedEntities.self.getAttributeValue(Attributes.SCALE);
        double primary = player.getEyeHeight();
        double standing = 1.62 * scale;
        double sneaking = (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_14) ? 1.27 : 1.54) * scale;
        double lowPose = 0.4 * scale;

        double[] heights = new double[3];
        int count = 0;
        heights[count++] = primary;

        if (movementTickCounter - lastStandingTick <= eyeHeightTransitionTicks && Math.abs(standing - primary) > 1e-4) {
            heights[count++] = standing;
        }
        if (movementTickCounter - lastSneakingTick <= eyeHeightTransitionTicks && Math.abs(sneaking - primary) > 1e-4) {
            boolean dup = false;
            for (int i = 0; i < count; i++) {
                if (Math.abs(heights[i] - sneaking) <= 1e-4) {
                    dup = true;
                    break;
                }
            }
            if (!dup) heights[count++] = sneaking;
        }
        if (movementTickCounter - lastLowPoseTick <= eyeHeightTransitionTicks && Math.abs(lowPose - primary) > 1e-4) {
            boolean dup = false;
            for (int i = 0; i < count; i++) {
                if (Math.abs(heights[i] - lowPose) <= 1e-4) {
                    dup = true;
                    break;
                }
            }
            if (!dup) heights[count++] = lowPose;
        }

        return count == heights.length ? heights : Arrays.copyOf(heights, count);
    }

    private void onInteract(PacketReceiveEvent event, int entityId, InteractionHand hand) {
        // Don't let the player teleport to bypass reach
        if (player.getSetbackTeleportUtil().shouldBlockMovement()) {
            event.setCancelled(true);
            player.onPacketCancel();
            return;
        }

        PacketEntity entity = player.compensatedEntities.entityMap.get(entityId);
        // Stop people from freezing transactions before an entity spawns to bypass reach
        // TODO: implement dragon parts?
        if (entity == null || entity instanceof PacketEntityEnderDragonPart) {
            // Only cancel if and only if we are tracking this entity
            // This is because we don't track paintings.
            if (shouldModifyPackets() && player.compensatedEntities.serverPositionsMap.containsKey(entityId)) {
                event.setCancelled(true);
                player.onPacketCancel();
            }
            return;
        }

        // Dead entities cause false flags (https://github.com/GrimAnticheat/Grim/issues/546)
        if (entity.isDead) return;

        // TODO: Remove when in front of via
        if (entity.getType() == EntityTypes.ARMOR_STAND && player.getClientVersion().isOlderThan(ClientVersion.V_1_8))
            return;
        // Prevents Happy Ghast Reach false on 1.21.6+ servers with ViaBackwards set up
        if (entity.getType() == EntityTypes.HAPPY_GHAST && player.getClientVersion().isOlderThan(ClientVersion.V_1_21_6))
            return;
        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR)
            return;

        boolean inVehicleContext = player.inRealVehicle() || (entity.riding != null && entity.riding.isRealVehicle());
        if (inVehicleContext && !checkInVehicle) return;

        ItemStack currentStack = player.inventory.getItemInHand(hand);
        ItemStack startStack = player.inventory.getStartOfTickStack();

        boolean hasRange = false;
        float maxReach = 0f;
        float hitboxMargin = 0f;
        Vector3dm attackRangeMovement = null;

        boolean clientAttackRangeExists = player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_21_11);
        boolean clientAndServerAgrees = clientAttackRangeExists && ATTACK_RANGE_COMPONENT_EXISTS;

        boolean viaVersionAvailable = false;
        if (USE_1_8_HITBOX_MARGIN && ViaVersionUtil.isAvailable) {
            viaVersionAvailable = Via.getConfig().getValues().containsKey("use-1_8-hitbox-margin") && Via.getConfig().use1_8HitboxMargin();
        }

        boolean clientAndViaVersion = clientAttackRangeExists && viaVersionAvailable;
        if (clientAndServerAgrees || clientAndViaVersion) {
            ItemAttackRange startRange = startStack.getComponentOr(ComponentTypes.ATTACK_RANGE, null);
            ItemAttackRange currentRange = currentStack.getComponentOr(ComponentTypes.ATTACK_RANGE, null);

            if (clientAndViaVersion) {
                if (startStack != ItemStack.EMPTY) {
                    startRange = new ItemAttackRange(0F, 3F, 0F, 4F, 0.1F, 1F);
                }

                if (currentStack != ItemStack.EMPTY) {
                    currentRange = new ItemAttackRange(0F, 3F, 0F, 4F, 0.1F, 1F);
                }
            }

            // If the start stack has no range component, the client defaults to vanilla reach behavior,
            // regardless of what the current stack is (No Range -> X = No Range used).
            if (startRange != null) {
                hasRange = true;
                if (currentRange == null) {
                    // Range (Start) -> No Range (Current)
                    // Client logic uses Start Range, including the attack_range movement projection.
                    if (!clientAndViaVersion) {
                        attackRangeMovement = player.clientVelocity.clone();
                    }
                    maxReach = startRange.getMaxRange();
                    hitboxMargin = startRange.getHitboxMargin();
                } else {
                    // Range (Start) -> Range (Current)
                    // Client logic requires satisfying BOTH constraints
                    maxReach = Math.min(startRange.getMaxRange(), currentRange.getMaxRange());
                    hitboxMargin = Math.min(startRange.getHitboxMargin(), currentRange.getHitboxMargin());
                }
            }
        }

        boolean tooManyAttacks = playerAttackQueue.size() > 10;
        if (!tooManyAttacks) {
            playerAttackQueue.put(entityId, new InteractionData(
                    player.x, player.y, player.z,
                    hasRange, maxReach, hitboxMargin, attackRangeMovement, inVehicleContext
            )); // Queue for next tick for very precise check
        }

        boolean hasNonZeroRangeProj = attackRangeMovement != null && attackRangeMovement.lengthSquared() > 1e-6;
        boolean knownInvalid = !hasNonZeroRangeProj && isKnownInvalid(entity, hasRange, maxReach, hitboxMargin, inVehicleContext);

        if ((shouldModifyPackets() && cancelImpossibleHits && knownInvalid) || tooManyAttacks) {
            event.setCancelled(true);
            player.onPacketCancel();
        }
    }

    // Finds impossible reach, blatant hitbox/killaura misses, and flagged repeat-offender hits in real-time
    private boolean isKnownInvalid(PacketEntity reachEntity, boolean hasAttackRange, float itemMaxReach, float itemHitboxMargin, boolean inVehicleContext) {
        // If the entity doesn't exist, or if it is exempt, or if it is dead
        if ((blacklisted.contains(reachEntity.getType()) || !reachEntity.isLivingEntity) && reachEntity.getType() != EntityTypes.END_CRYSTAL)
            return false; // exempt

        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR)
            return false;
        if (inVehicleContext && !checkInVehicle) return false;

        // Filter out what we assume to be cheats
        if (cancelBuffer > 0) {
            CheckResult result = checkReach(reachEntity, player.x, player.y, player.z, hasAttackRange, itemMaxReach, itemHitboxMargin, null, inVehicleContext, true);
            return result.isFlag();
        } else {
            SimpleCollisionBox targetBox = getTargetBox(reachEntity);
            double maxReach = applyReachModifiers(targetBox, hasAttackRange, itemMaxReach, itemHitboxMargin, !player.packetStateData.didLastMovementIncludePosition, inVehicleContext);
            if (ReachUtils.getMinReachToBox(player, targetBox) > maxReach) {
                cancelBuffer = maxCancelBuffer;
                return true;
            }

            // Instant hit-#1 cancel for blatant Wurst / ViaBackwards reach abusing 3-step interpolation bloat
            // Generous margin (+0.75 + 8.5 b/s * RTT) so knocked-back / sprinting / Speed-II targets never false
            if (tightReachBufferThreshold > 0 && !inVehicleContext && !isBedrockPlayer()
                    && !player.isGliding
                    && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)
                    && !isSpearDashMacroExempt(400L)
                    && player.getTransactionPing() < 180) {
                int transPing = Math.max(0, player.getTransactionPing());
                Vector3d livePos = reachEntity.trackedServerPosition.getPos();
                SimpleCollisionBox liveBox;
                if (reachEntity.getType() == EntityTypes.END_CRYSTAL) {
                    liveBox = new SimpleCollisionBox(livePos.subtract(1, 0, 1), livePos.add(1, 2, 1));
                } else {
                    liveBox = new SimpleCollisionBox(livePos.x, livePos.y, livePos.z, livePos.x, livePos.y, livePos.z, false);
                    GetBoundingBox.expandBoundingBoxByEntityDimensions(liveBox, player, reachEntity);
                }
                double vanillaMargin = hasAttackRange ? itemHitboxMargin : (player.getClientVersion().isOlderThan(ClientVersion.V_1_9) ? 0.1f : 0.0);
                liveBox.expand(vanillaMargin + 0.20);
                double liveDist = getMinReachToBoxAt(player.x, player.y, player.z, liveBox);
                if (liveDist > maxReach + 0.75 + (transPing / 1000.0) * 8.5) {
                    return true;
                }
            }

            // Blatant off-target hitbox/killaura hits are evaluated post-look in tickBetterReachCheckWithAngle:
            // ATTACK is sent before the tick's movement/look packet, so player.yaw/pitch are a tick behind here
            // and evaluating look vectors at this point false-cancels normal players who turn/flick while attacking.
            return false;
        }
    }

    private void tickBetterReachCheckWithAngle(boolean lookCurrent) {
        for (Int2ObjectMap.Entry<InteractionData> attack : playerAttackQueue.int2ObjectEntrySet()) {
            PacketEntity reachEntity = player.compensatedEntities.entityMap.get(attack.getIntKey());
            if (reachEntity == null) continue;

            InteractionData interactionData = attack.getValue();
            CheckResult result = checkReach(
                    reachEntity,
                    interactionData.x, interactionData.y, interactionData.z,
                    interactionData.hasAttackRange, interactionData.maxReach, interactionData.hitboxMargin,
                    interactionData.attackRangeMovement, interactionData.inVehicleContext, false
            );
            switch (result.type()) {
                case REACH -> {
                    if (flag(
                            V.write(verbose()).f64(result.minDistance()).uint(Math.max(0, reachEntity.getType().getId(PacketEvents.getAPI().getServerManager().getVersion().toClientVersion()))),
                            () -> {
                                String added = ", type=" + reachEntity.getType().getName().getKey();
                                if (reachEntity instanceof PacketEntitySizeable sizeable) {
                                    added += ", size=" + sizeable.size;
                                }
                                return result.verbose() + added;
                            })) {
                        KillAura killAura = player.checkManager.get(KillAura.class);
                        if (killAura != null) killAura.triggerDamageSuppression();
                    }
                }
                case HITBOX -> {
                    String added = "type=" + reachEntity.getType().getName().getKey();
                    if (reachEntity instanceof PacketEntitySizeable sizeable) {
                        added += ", size=" + sizeable.size;
                    }
                    if (player.checkManager.get(Hitboxes.class).flag(result.tag() + added)) {
                        KillAura killAura = player.checkManager.get(KillAura.class);
                        if (killAura != null) killAura.triggerDamageSuppression();
                    }
                }
                case NONE -> {
                    // Post-look blatant off-target hitbox/killaura check. The look vectors are only reliable once
                    // this tick's movement packet (or tick end) arrived, so this runs here instead of at ATTACK time.
                    if (lookCurrent && isBlatantOffTargetHit(reachEntity, interactionData)) {
                        String added = "blatant-hitbox, type=" + reachEntity.getType().getName().getKey();
                        if (reachEntity instanceof PacketEntitySizeable sizeable) {
                            added += ", size=" + sizeable.size;
                        }
                        if (player.checkManager.get(Hitboxes.class).flag(added)) {
                            KillAura killAura = player.checkManager.get(KillAura.class);
                            if (killAura != null) killAura.triggerDamageSuppression();
                        }
                    }
                }
            }
        }

        playerAttackQueue.clear();
    }

    private boolean isBlatantOffTargetHit(PacketEntity reachEntity, InteractionData interactionData) {
        if (!blockBlatantHitbox || interactionData.inVehicleContext() || isBedrockPlayer()
                || player.isGliding
                || player.getTransactionPing() >= 250
                || player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)
                || isSpearDashMacroExempt(400L)) {
            return false;
        }

        SimpleCollisionBox targetBox = getTargetBox(reachEntity);
        double maxReach = applyReachModifiers(targetBox, interactionData.hasAttackRange(), interactionData.maxReach(), interactionData.hitboxMargin(), !player.packetStateData.didLastMovementIncludePosition, interactionData.inVehicleContext());
        float yawDelta = angleDiff(player.yaw, player.lastYaw);
        double baseMargin = Math.max(blatantHitboxCancelMargin, 0.95);
        double flickCushion = yawDelta > 10.0f ? 0.35 : 0.0;
        SimpleCollisionBox paddedBox = targetBox.copy().expand(baseMargin + flickCushion);
        double rayDistance = maxReach + 3;
        double[] eyeHeights = getScopedEyeHeights();
        double x = interactionData.x();
        double y = interactionData.y();
        double z = interactionData.z();
        Vector3dm[] lookDirs = new Vector3dm[3];
        int lookDirCount = 0;
        lookDirs[lookDirCount++] = ReachUtils.getLook(player, player.yaw, player.pitch);
        if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_8)) {
            lookDirs[lookDirCount++] = ReachUtils.getLook(player, player.lastYaw, player.pitch);
            lookDirs[lookDirCount++] = ReachUtils.getLook(player, player.lastYaw, player.lastPitch);
        }

        for (int li = 0; li < lookDirCount; li++) {
            Vector3dm lookVec = lookDirs[li];
            lookVec.multiply(rayDistance);
            for (double eye : eyeHeights) {
                double eyeY = y + eye;
                if (ReachUtils.isVecInside(paddedBox, x, eyeY, z)) {
                    return false;
                }
                if (ReachUtils.calculateIntercept(paddedBox, x, eyeY, z,
                        x + lookVec.getX(), eyeY + lookVec.getY(), z + lookVec.getZ()).first() != null) {
                    return false;
                }
            }
        }
        return true;
    }

    @NotNull
    private CheckResult checkReach(PacketEntity reachEntity, double x, double y, double z, boolean hasAttackRange, float itemMaxReach, float itemHitboxMargin, Vector3dm attackRangeMovement, boolean inVehicleContext, boolean isPrediction) {
        SimpleCollisionBox targetBox = getTargetBox(reachEntity);

        double movementAllowance = attackRangeMovement == null ? 0 : getAttackRangeMovementAllowance(attackRangeMovement);
        double maxReach = applyReachModifiers(targetBox, hasAttackRange, itemMaxReach, itemHitboxMargin, !player.packetStateData.didLastLastMovementIncludePosition, inVehicleContext) + movementAllowance;
        double minDistance = Double.MAX_VALUE;
        boolean hadUnobstructedHit = false;

        // https://bugs.mojang.com/browse/MC-67665
        List<Vector3dm> possibleLookDirs = new ArrayList<>(Collections.singletonList(ReachUtils.getLook(player, player.yaw, player.pitch)));

        // If we are a tick behind, we don't know their next look so don't bother doing this
        if (!isPrediction) {
            // 1.7 players do not have any of these issues! They are always on the latest look vector
            if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_8)) {
                possibleLookDirs.add(ReachUtils.getLook(player, player.lastTickYaw, player.pitch));

                // On 1.21.2+ Java clients with ClientTickEnd (!canSkipTicks), lastTickYaw/lastTickPitch is not needed
                // when strictLookVectors is enabled, closing a full tick of silent-aim/hitbox lenience.
                if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_9)
                        && (!strictLookVectors || player.canSkipTicks() || isBedrockPlayer())) {
                    possibleLookDirs.add(ReachUtils.getLook(player, player.lastTickYaw, player.lastTickPitch));
                }
            }
        }

        // +3 would be 3 + 3 = 6, which is the pre-1.20.5 behaviour, preventing "Missed Hitbox"
        final double distance = maxReach + 3;

        final double[] possibleEyeHeights = getScopedEyeHeights();
        // Only run wall-hit occlusion after the tick's look packet arrives (!isPrediction) to avoid corner-peek FPs
        final boolean shouldCheckWalls = !isPrediction && checkWallHit && !inVehicleContext;

        for (Vector3dm lookVec : possibleLookDirs) {
            lookVec.multiply(distance);

            for (double eye : possibleEyeHeights) {
                double eyeY = y + eye;

                if (ReachUtils.isVecInside(targetBox, x, eyeY, z)) {
                    minDistance = 0;
                    hadUnobstructedHit = true;
                    break;
                }

                Vector3d intercept = ReachUtils.calculateIntercept(targetBox, x, eyeY, z, x + lookVec.getX(), eyeY + lookVec.getY(), z + lookVec.getZ()).first();

                if (intercept != null) {
                    double hitDist = VectorUtils.distance(x, eyeY, z, intercept);
                    minDistance = Math.min(hitDist, minDistance);

                    if (shouldCheckWalls && !hadUnobstructedHit && hitDist <= maxReach) {
                        if (!isOccludedByFullBlock(x, eyeY, z, intercept, hitDist)) {
                            hadUnobstructedHit = true;
                        }
                    }
                }
            }
        }

        // if the entity is not exempt and the entity is alive
        if ((!blacklisted.contains(reachEntity.getType()) && reachEntity.isLivingEntity) || reachEntity.getType() == EntityTypes.END_CRYSTAL) {
            if (minDistance == Double.MAX_VALUE) {
                cancelBuffer = Math.min(maxCancelBuffer, cancelBuffer + 1.5);
                return new CheckResult(ResultType.HITBOX, 0, 0, false, "");
            } else if (minDistance > maxReach) {
                cancelBuffer = maxCancelBuffer;
                return new CheckResult(ResultType.REACH, minDistance, movementAllowance, attackRangeMovement != null, "");
            } else if (shouldCheckWalls && !hadUnobstructedHit) {
                cancelBuffer = Math.min(maxCancelBuffer, cancelBuffer + 1.5);
                return new CheckResult(ResultType.HITBOX, minDistance, 0, false, "wall-hit, ");
            } else {
                // Check for backtrack (single or dual packet delay) and persistent subtle hitbox/closet-reach abuse
                if (!isPrediction && !inVehicleContext && !isBedrockPlayer() && !player.isGliding) {
                    CheckResult secondary = checkSecondaryBypasses(reachEntity, x, y, z, hasAttackRange, itemMaxReach, itemHitboxMargin, maxReach);
                    if (secondary.isFlag()) {
                        return secondary;
                    }
                }
                cancelBuffer = Math.max(0, cancelBuffer - cancelBufferDecay);
            }
        }

        return NONE;
    }

    private double getMinReachToBoxAt(double x, double y, double z, SimpleCollisionBox targetBox) {
        double lowest = Double.MAX_VALUE;
        for (double eyes : getScopedEyeHeights()) {
            Vector3dm closestPoint = VectorUtils.cutBoxToVector(x, y + eyes, z, targetBox);
            lowest = Math.min(lowest, closestPoint.distance(x, y + eyes, z));
        }
        return lowest;
    }

    private CheckResult checkSecondaryBypasses(PacketEntity reachEntity, double x, double y, double z,
                                               boolean hasAttackRange, float itemMaxReach, float itemHitboxMargin,
                                               double maxReach) {
        // 1. Backtrack / Lag-Spike Exploitation Check (ping-scaled to protect legit high-ping players)
        boolean recentTeleport = player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5);
        boolean recentSpearDash = isSpearDashMacroExempt(400L);
        if ((maxBacktrackPingDiff > 0 || maxServerReachCap > 0) && !recentTeleport && !recentSpearDash) {
            int transPing = player.getTransactionPing();
            int keepAlivePing = player.getKeepAlivePing();
            int pingDiff = transPing - keepAlivePing;
            boolean suspiciousPingDiff = maxBacktrackPingDiff > 0 && keepAlivePing > 0 && pingDiff > maxBacktrackPingDiff;
            boolean highLatencyAttack = maxServerReachCap > 0 && transPing > 200;

            if (suspiciousPingDiff || highLatencyAttack) {
                Vector3d serverPos = reachEntity.trackedServerPosition.getPos();
                SimpleCollisionBox serverBox = new SimpleCollisionBox(serverPos.x, serverPos.y, serverPos.z, serverPos.x, serverPos.y, serverPos.z, false);
                if (reachEntity.getType() == EntityTypes.END_CRYSTAL) {
                    serverBox = new SimpleCollisionBox(serverPos.subtract(1, 0, 1), serverPos.add(1, 2, 1));
                } else {
                    GetBoundingBox.expandBoundingBoxByEntityDimensions(serverBox, player, reachEntity);
                }
                serverBox.expand(0.20);

                // Use the exact attack coordinates (x, y, z), not post-tick player.x/y/z
                double serverDist = getMinReachToBoxAt(x, y, z, serverBox);
                // Scale dynamic cap with RTT (a sprinting target moves ~6.0 blocks/sec during legit latency)
                double pingScaledCap = maxReach + 1.25 + (transPing / 1000.0) * 6.0;
                double effectiveCap = Math.max(maxServerReachCap, pingScaledCap);

                boolean flaggedPingDiff = suspiciousPingDiff && serverDist > maxReach + backtrackServerExtraReach;
                boolean flaggedServerCap = highLatencyAttack && serverDist > effectiveCap;

                if (flaggedPingDiff || flaggedServerCap) {
                    backtrackBuffer += 1.0;
                    double needed = flaggedPingDiff ? 2.5 : 3.0;
                    if (backtrackBuffer >= needed) {
                        backtrackBuffer = 1.0;
                        cancelBuffer = maxCancelBuffer;
                        String reason = flaggedPingDiff
                                ? "backtrack(diff=" + pingDiff + "ms), "
                                : "backtrack-cap(ping=" + transPing + "ms), ";
                        return new CheckResult(ResultType.REACH, serverDist, 0, false, reason);
                    }
                } else {
                    backtrackBuffer = Math.max(0, backtrackBuffer - 0.35);
                }
            } else {
                backtrackBuffer = Math.max(0, backtrackBuffer - 0.35);
            }
        }

        // 1b. Tight-Box Reach & Hitbox Check for clients abusing 3-step interpolation union bloat on moving targets.
        // Ping-scaled so legit knockback combos and 180-350ms players never false.
        if (tightReachBufferThreshold > 0 && !recentTeleport && !recentSpearDash && player.getTransactionPing() < 350) {
            int transPing = Math.max(0, player.getTransactionPing());
            Vector3d livePos = reachEntity.trackedServerPosition.getPos();
            SimpleCollisionBox tightBox;
            if (reachEntity.getType() == EntityTypes.END_CRYSTAL) {
                tightBox = new SimpleCollisionBox(livePos.subtract(1, 0, 1), livePos.add(1, 2, 1));
            } else {
                tightBox = new SimpleCollisionBox(livePos.x, livePos.y, livePos.z, livePos.x, livePos.y, livePos.z, false);
                GetBoundingBox.expandBoundingBoxByEntityDimensions(tightBox, player, reachEntity);
            }
            double vanillaMargin = hasAttackRange ? itemHitboxMargin : (player.getClientVersion().isOlderThan(ClientVersion.V_1_9) ? 0.1f : 0.0);
            tightBox.expand(vanillaMargin + 0.18);

            double tightDist = getMinReachToBoxAt(x, y, z, tightBox);
            // Allow 0.45 base + 7.5 blocks/sec * RTT for sprint-jumping / knocked-back targets
            double tightAllowed = maxReach + 0.45 + (transPing / 1000.0) * 7.5;
            if (tightDist > tightAllowed) {
                tightReachBuffer += 1.0;
                if (tightReachBuffer >= tightReachBufferThreshold) {
                    tightReachBuffer = tightReachBufferThreshold * 0.5;
                    cancelBuffer = maxCancelBuffer;
                    return new CheckResult(ResultType.REACH, tightDist, 0, false, "tight-reach, ");
                }
            } else {
                tightReachBuffer = Math.max(0, tightReachBuffer - 0.5);
            }

            // Live-Box Hitbox Raycast: catches Hitbox expansion hiding inside 3-step interpolation bloat
            // Ping-scaled lateral cushion so 150-340ms strafing never falses while low-ping Hitbox expansion flags fast
            double liveExpand = 0.20 + (transPing / 1000.0) * 4.0;
            SimpleCollisionBox liveHitbox = tightBox.copy().expand(liveExpand);
            double liveRayDist = maxReach + 3;
            double[] liveEyes = getScopedEyeHeights();
            Vector3dm[] liveLooks = new Vector3dm[3];
            int liveLookCount = 0;
            liveLooks[liveLookCount++] = ReachUtils.getLook(player, player.yaw, player.pitch).multiply(liveRayDist);
            if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_8)) {
                liveLooks[liveLookCount++] = ReachUtils.getLook(player, player.lastYaw, player.pitch).multiply(liveRayDist);
                if (player.canSkipTicks()) {
                    liveLooks[liveLookCount++] = ReachUtils.getLook(player, player.lastYaw, player.lastPitch).multiply(liveRayDist);
                }
            }
            boolean hitLiveBox = false;
            for (int li = 0; li < liveLookCount; li++) {
                Vector3dm lookVec = liveLooks[li];
                for (double eye : liveEyes) {
                    double eyeY = y + eye;
                    if (ReachUtils.isVecInside(liveHitbox, x, eyeY, z)
                            || ReachUtils.calculateIntercept(liveHitbox, x, eyeY, z,
                            x + lookVec.getX(), eyeY + lookVec.getY(), z + lookVec.getZ()).first() != null) {
                        hitLiveBox = true;
                        break;
                    }
                }
                if (hitLiveBox) break;
            }
            if (!hitLiveBox && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5) && !isSpearDashMacroExempt(400L)) {
                liveHitboxBuffer += 1.0;
                if (liveHitboxBuffer >= 4.0) {
                    liveHitboxBuffer = 2.0;
                    cancelBuffer = maxCancelBuffer;
                    return new CheckResult(ResultType.HITBOX, 0, 0, false, "interp-hitbox, ");
                }
            } else {
                liveHitboxBuffer = Math.max(0, liveHitboxBuffer - 0.5);
            }
        }

        // 2. Strict-Edge Consistency, Vertical-Expand & Rolling Window Check (MC-67665 + stationary 1.9+ & 0.03 safe)
        if ((strictBufferThreshold > 0 || strictWindowMaxMisses > 0 || closetReachWindowMax > 0)
                && (!player.canSkipTicks() || player.isTickingReliablyFor(3))
                && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)
                && !isSpearDashMacroExempt(400L)
                && player.getTransactionPing() < 350
                && angleDiff(player.yaw, player.lastYaw) < 45.0f
                && Math.abs(player.pitch - player.lastPitch) < 45.0f) {

            SimpleCollisionBox strictBox = getTargetBox(reachEntity);
            double vanillaMargin = hasAttackRange ? itemHitboxMargin : (player.getClientVersion().isOlderThan(ClientVersion.V_1_9) ? 0.1f : 0.0);
            boolean needsPosMargin = player.canSkipTicks() || !player.packetStateData.didLastLastMovementIncludePosition;
            double thresholdMargin = needsPosMargin ? player.getMovementThreshold() : 0.0;
            strictBox.expand(vanillaMargin + thresholdMargin + 0.0005);
            SimpleCollisionBox wideCheckBox = strictBox.copy().expand(0.30);

            // Include (yaw, pitch), MC-67665 (lastYaw, pitch), and (lastYaw, lastPitch) for 1.9-1.21.1 tick-skipping
            double rayDistance = maxReach + 3;
            double[] strictEyes = getScopedEyeHeights();
            Vector3dm[] strictUnitLooks = new Vector3dm[3];
            int strictLookCount = 0;
            strictUnitLooks[strictLookCount++] = ReachUtils.getLook(player, player.yaw, player.pitch);
            if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_8)) {
                strictUnitLooks[strictLookCount++] = ReachUtils.getLook(player, player.lastYaw, player.pitch);
                if (player.canSkipTicks()) {
                    strictUnitLooks[strictLookCount++] = ReachUtils.getLook(player, player.lastYaw, player.lastPitch);
                }
            }

            double strictDist = Double.MAX_VALUE;
            boolean hitWideBox = false;
            boolean anyVerticalOverlap = false;
            double boxCenterX = (strictBox.minX + strictBox.maxX) * 0.5;
            double boxCenterZ = (strictBox.minZ + strictBox.maxZ) * 0.5;
            double boxHalfWidth = Math.max(strictBox.maxX - strictBox.minX, strictBox.maxZ - strictBox.minZ) * 0.5 + 0.15;
            double horizToCenter = fastHypot(boxCenterX - x, boxCenterZ - z);

            for (int li = 0; li < strictLookCount; li++) {
                Vector3dm unitLook = strictUnitLooks[li];
                double lx = unitLook.getX();
                double ly = unitLook.getY();
                double lz = unitLook.getZ();
                double hLook = fastHypot(lx, lz);
                for (double eye : strictEyes) {
                    double eyeY = y + eye;
                    if (ReachUtils.isVecInside(strictBox, x, eyeY, z)) {
                        strictDist = 0;
                        hitWideBox = true;
                        anyVerticalOverlap = true;
                        break;
                    }
                    double endX = x + lx * rayDistance;
                    double endY = eyeY + ly * rayDistance;
                    double endZ = z + lz * rayDistance;
                    Vector3d intercept = ReachUtils.calculateIntercept(strictBox, x, eyeY, z, endX, endY, endZ).first();
                    if (intercept != null) {
                        strictDist = Math.min(strictDist, VectorUtils.distance(x, eyeY, z, intercept));
                        hitWideBox = true;
                        anyVerticalOverlap = true;
                    } else if (!hitWideBox && (ReachUtils.isVecInside(wideCheckBox, x, eyeY, z)
                            || ReachUtils.calculateIntercept(wideCheckBox, x, eyeY, z, endX, endY, endZ).first() != null)) {
                        hitWideBox = true;
                    }

                    // Check if ray passes strictly above head or below feet across target's horizontal span (ping-scaled)
                    if (!anyVerticalOverlap) {
                        double vertCushion = 0.25 + (player.getTransactionPing() / 1000.0) * 1.5;
                        if (horizToCenter <= 0.8 || hLook <= 0.34) {
                            anyVerticalOverlap = true;
                        } else {
                            double dMin = Math.max(0.1, horizToCenter - boxHalfWidth);
                            double dMax = horizToCenter + boxHalfWidth;
                            double slope = ly / hLook;
                            double y1 = eyeY + slope * dMin;
                            double y2 = eyeY + slope * dMax;
                            double rayMinY = Math.min(y1, y2);
                            double rayMaxY = Math.max(y1, y2);
                            if (rayMinY <= strictBox.maxY + vertCushion && rayMaxY >= strictBox.minY - vertCushion) {
                                anyVerticalOverlap = true;
                            }
                        }
                    }
                }
            }

            boolean isStrictMiss = strictDist == Double.MAX_VALUE;
            // Strictly above maxReach (+0.015) — never flag legitimate 3.00 spacing or float drift
            boolean isOverReach = !isStrictMiss && strictDist > maxReach + 0.015;

            strictMissHistory[historyIndex] = isStrictMiss;
            closetReachHistory[historyIndex] = isOverReach;
            historyIndex = (historyIndex + 1) % strictMissHistory.length;
            if (historyCount < strictMissHistory.length) {
                historyCount++;
            }

            // Vertical Hitbox Expansion check: ray clears head/feet across all look/eye combinations
            if (isStrictMiss && !anyVerticalOverlap) {
                verticalHitboxBuffer += 1.0;
                if (verticalHitboxBuffer >= 3.5) {
                    verticalHitboxBuffer = 1.5;
                    cancelBuffer = maxCancelBuffer;
                    return new CheckResult(ResultType.HITBOX, 0, 0, false, "vertical-expand, ");
                }
            } else {
                verticalHitboxBuffer = Math.max(0, verticalHitboxBuffer - 0.5);
            }

            // Consecutive / burst strict buffer (faster +2.0 weight when missing even +0.30 expanded box)
            if (strictBufferThreshold > 0) {
                if (isStrictMiss) {
                    strictHitboxBuffer += hitWideBox ? 1.0 : 2.0;
                    if (strictHitboxBuffer >= strictBufferThreshold) {
                        strictHitboxBuffer = strictBufferThreshold * 0.5;
                        cancelBuffer = maxCancelBuffer;
                        String tag = hitWideBox ? "strict-buffer, " : "blatant-expand, ";
                        return new CheckResult(ResultType.HITBOX, 0, 0, false, tag);
                    }
                } else if (isOverReach) {
                    strictReachBuffer += 1.0;
                    if (strictReachBuffer >= strictBufferThreshold) {
                        strictReachBuffer = strictBufferThreshold * 0.5;
                        cancelBuffer = maxCancelBuffer;
                        return new CheckResult(ResultType.REACH, strictDist, 0, false, "strict-buffer, ");
                    }
                } else {
                    strictHitboxBuffer = Math.max(0, strictHitboxBuffer - 0.5);
                    strictReachBuffer = Math.max(0, strictReachBuffer - 0.5);
                }
            }

            // Rolling statistical window catches intermittent/toggled hitbox expansion & closet reach
            if (historyCount >= Math.min(10, strictMissHistory.length)) {
                int misses = 0;
                int overReachHits = 0;
                for (int i = 0; i < historyCount; i++) {
                    if (strictMissHistory[i]) misses++;
                    if (closetReachHistory[i]) overReachHits++;
                }

                if (strictWindowMaxMisses > 0 && misses >= strictWindowMaxMisses) {
                    Arrays.fill(strictMissHistory, false);
                    cancelBuffer = maxCancelBuffer;
                    return new CheckResult(ResultType.HITBOX, 0, 0, false, "edge-ratio(" + misses + "/" + historyCount + "), ");
                }

                if (closetReachWindowMax > 0 && overReachHits >= closetReachWindowMax) {
                    Arrays.fill(closetReachHistory, false);
                    cancelBuffer = maxCancelBuffer;
                    double reportedDist = isStrictMiss ? maxReach + 0.015 : Math.max(strictDist, maxReach + 0.015);
                    return new CheckResult(ResultType.REACH, reportedDist, 0, false, "closet-reach(" + overReachHits + "/" + historyCount + "), ");
                }
            }
        }

        return NONE;
    }

    private boolean isOccludedByFullBlock(double eyeX, double eyeY, double eyeZ, Vector3d targetIntercept, double targetDist) {
        if (targetDist <= 0.25) return false;

        Vector3d start = new Vector3d(eyeX, eyeY, eyeZ);
        HitData blockHit = WorldRayTrace.traverseBlocks(player, start, targetIntercept, (block, bx, by, bz) -> {
            StateType type = block.getType();
            if (!type.isSolid() || !type.isBlocking()
                    || type == StateTypes.MOVING_PISTON
                    || type == StateTypes.POWDER_SNOW
                    || type == StateTypes.SCAFFOLDING
                    || type == StateTypes.COBWEB) {
                return null;
            }

            CollisionBox box = HitboxData.getBlockHitbox(player, StateTypes.AIR, player.getClientVersion(), block, false, bx, by, bz);
            if (!box.isFullBlock()) {
                return null;
            }

            SimpleCollisionBox fullBox = new SimpleCollisionBox(bx, by, bz, bx + 1, by + 1, bz + 1, true);
            if (ReachUtils.isVecInside(fullBox, eyeX, eyeY, eyeZ)) {
                return null;
            }

            Vector3d hit = ReachUtils.calculateIntercept(fullBox, eyeX, eyeY, eyeZ, targetIntercept.x, targetIntercept.y, targetIntercept.z).first();
            if (hit != null && VectorUtils.distance(eyeX, eyeY, eyeZ, hit) < targetDist - wallHitMargin) {
                return new HitData(new Vector3i(bx, by, bz), Vector3dm.from(hit), BlockFace.UP, block);
            }
            return null;
        });

        return blockHit != null;
    }

    private SimpleCollisionBox getTargetBox(PacketEntity reachEntity) {
        if (reachEntity.getType() == EntityTypes.END_CRYSTAL) { // Hardcode end crystal box
            return new SimpleCollisionBox(reachEntity.trackedServerPosition.getPos().subtract(1, 0, 1), reachEntity.trackedServerPosition.getPos().add(1, 2, 1));
        }
        return reachEntity.getPossibleCollisionBoxes();
    }

    private double getAttackRangeMovementAllowance(Vector3dm attackRangeMovement) {
        if (attackRangeMovement.lengthSquared() == 0) {
            return 0;
        }

        return getForwardMovement(attackRangeMovement, player.yaw, player.pitch);
    }

    private double getForwardMovement(Vector3dm movement, float yaw, float pitch) {
        return Math.max(0, movement.dot(ReachUtils.getLook(player, yaw, pitch)));
    }

    private static final boolean ATTACK_RANGE_COMPONENT_EXISTS = PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_21_11);
    private static final boolean USE_1_8_HITBOX_MARGIN = PacketEvents.getAPI().getServerManager().getVersion().isOlderThanOrEquals(ServerVersion.V_1_8_8);

    private double applyReachModifiers(SimpleCollisionBox targetBox, boolean hasAttackRange, float itemMaxReach, float itemHitboxMargin, boolean giveMovementThreshold, boolean inVehicleContext) {
        double maxReach;
        double hitboxMargin = threshold;

        if (hasAttackRange) {
            maxReach = itemMaxReach;
            hitboxMargin += itemHitboxMargin;
        } else {
            maxReach = player.compensatedEntities.self.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE);
            // 1.7 and 1.8 players get a bit of extra hitbox (this is why you should use 1.8 on cross version servers)
            // Yes, this is vanilla and not uncertainty.  All reach checks have this or they are wrong.
            if (player.getClientVersion().isOlderThan(ClientVersion.V_1_9)) {
                hitboxMargin += 0.1f;
            }
        }

        // This is better than adding to the reach, as 0.03 can cause a player to miss their target
        // Adds some more than 0.03 uncertainty in some cases, but a good trade off for simplicity
        //
        // Just give the uncertainty on 1.9+ clients as we have no way of knowing whether they had 0.03 movement
        // However, on 1.21.2+ we do know if they had 0.03 movement
        if (giveMovementThreshold || player.canSkipTicks()) {
            hitboxMargin += player.getMovementThreshold();
        }

        if (inVehicleContext) {
            hitboxMargin += vehicleExtraHitbox;
            maxReach += vehicleExtraReach;
        }

        targetBox.expand(hitboxMargin);

        return maxReach;
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        this.cancelImpossibleHits = config.getBooleanElse("Reach.block-impossible-hits", true);
        this.threshold = config.getDoubleElse("Reach.threshold", 0.0005);
        this.maxCancelBuffer = config.getDoubleElse("Reach.max-cancel-buffer", 5.0);
        this.cancelBufferDecay = config.getDoubleElse("Reach.cancel-buffer-decay", 0.12);
        this.strictEyeHeight = config.getBooleanElse("Reach.strict-eye-height", true);
        this.eyeHeightTransitionTicks = config.getIntElse("Reach.eye-height-transition-ticks", 5);
        this.strictLookVectors = config.getBooleanElse("Reach.strict-look-vectors", true);
        this.checkInVehicle = config.getBooleanElse("Reach.check-in-vehicle", true);
        this.vehicleExtraReach = config.getDoubleElse("Reach.vehicle-extra-reach", 0.45);
        this.vehicleExtraHitbox = config.getDoubleElse("Reach.vehicle-extra-hitbox", 0.4);
        this.blockBlatantHitbox = config.getBooleanElse("Reach.block-blatant-hitbox", true);
        this.blatantHitboxCancelMargin = config.getDoubleElse("Reach.blatant-hitbox-cancel-margin", 0.65);
        this.checkWallHit = config.getBooleanElse("Reach.check-wall-hit", true);
        this.wallHitMargin = config.getDoubleElse("Reach.wall-hit-margin", 0.18);
        this.strictBufferThreshold = config.getDoubleElse("Reach.strict-buffer-threshold", 3.0);
        this.tightReachBufferThreshold = config.getDoubleElse("Reach.tight-reach-buffer-threshold", 3.5);
        this.strictWindowHits = Math.max(10, config.getIntElse("Reach.strict-window-hits", 20));
        this.strictWindowMaxMisses = config.getIntElse("Reach.strict-window-max-misses", 9);
        this.closetReachWindowMax = config.getIntElse("Reach.closet-reach-window-max", 8);
        this.maxBacktrackPingDiff = config.getIntElse("Reach.max-backtrack-ping-diff", 180);
        this.backtrackServerExtraReach = config.getDoubleElse("Reach.backtrack-server-extra-reach", 0.45);
        this.maxServerReachCap = config.getDoubleElse("Reach.max-server-reach-cap", 4.75);

        if (strictMissHistory == null || strictMissHistory.length != strictWindowHits) {
            strictMissHistory = new boolean[strictWindowHits];
            closetReachHistory = new boolean[strictWindowHits];
            historyIndex = 0;
            historyCount = 0;
        }
    }

    private enum ResultType {
        REACH, HITBOX, NONE
    }

    private record CheckResult(ResultType type, double minDistance, double extraMovement, boolean hasExtraMovement, String tag) {
        public boolean isFlag() {
            return type != ResultType.NONE;
        }

        public String verbose() {
            if (type != ResultType.REACH) {
                return tag;
            }

            String verbose = tag + String.format("%.5f", minDistance) + " blocks";
            if (hasExtraMovement) {
                verbose += String.format(", extraMovement=%.5f", extraMovement);
            }
            return verbose;
        }
    }

    private record InteractionData(double x, double y, double z, boolean hasAttackRange,
                                   float maxReach, float hitboxMargin, Vector3dm attackRangeMovement,
                                   boolean inVehicleContext) {}
}
