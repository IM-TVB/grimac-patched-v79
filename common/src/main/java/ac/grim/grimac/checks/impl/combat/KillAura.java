package ac.grim.grimac.checks.impl.combat;

import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.impl.aim.processor.AimProcessor;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.checks.type.RotationListener;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.anticheat.update.RotationUpdate;
import ac.grim.grimac.utils.collisions.datatypes.SimpleCollisionBox;
import ac.grim.grimac.utils.data.packetentity.PacketEntity;
import ac.grim.grimac.utils.math.Vector3dm;
import ac.grim.grimac.utils.math.VectorUtils;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.enchantment.type.EnchantmentTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.potion.PotionTypes;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUseItem;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAttack;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientEntityAction;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import org.jetbrains.annotations.NotNull;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@CheckData(name = "KillAura", stableKey = "grim.combat.killaura", description = "Used KillAura, ClickAura, or SilentAim to attack entities")
public class KillAura extends Check implements PacketReceiveListener, RotationListener {

    private boolean enabled;
    private boolean cancelFlaggedAttacks;
    private long suppressDamageMs;
    private boolean suppressOnAnyFlag;
    private boolean checkMultiAura;
    private boolean checkSnapRotation;
    private boolean checkInvalidAngle;
    private double maxAttackAngleDeg;
    private boolean checkGcdAimbot;
    private boolean checkConstantAim;
    private boolean checkZeroPitch;
    private boolean checkKeepSprint;
    private boolean checkWtapMacro;
    private boolean checkAutoBlock;
    private boolean checkAimLock;
    private boolean checkThrowMacro;
    private boolean checkNoSwing;
    private boolean checkUsingItem;

    // Shared combat damage suppression window (triggered by KillAura, Reach, Hitboxes, and MaceExploit)
    private long suppressUntilNanos = 0;

    // Attack & target tracking (incremented on movement ticks + validated CLIENT_TICK_END, never on transactions)
    private long tickCounter = 0;
    private long lastFlyingNanos = 0;
    private long ignoreBurstUntilNanos = 0;
    private long lastTickEndNanos = 0;
    private long tickEndWindowStartNanos = 0;
    private int tickEndsInWindow = 0;
    private boolean hasRawRot = false;
    private boolean hasPrevRawRot = false;
    private float rawYaw = 0;
    private float rawPitch = 0;
    private float prevRawYaw = 0;
    private float prevRawPitch = 0;
    private long lastAttackTick = -100;
    private int lastTargetId = -1;
    private Vector3d lastTargetPos = null;
    private boolean pendingSwingCheck = false;
    private boolean wasUsingItemLastTick = false;

    // Silent-aim snap-back tracking
    private float preSnapYaw = 0;
    private float preSnapPitch = 0;
    private float snapDeltaYaw = 0;
    private long snapAttackTick = -100;

    // False-positive-safe buffers
    private double offAngleBuffer = 0;
    private double snapBuffer = 0;
    private double gcdBuffer = 0;
    private float lastCombatDeltaYaw = 0;
    private int constantYawStreak = 0;
    private int zeroPitchStreak = 0;
    private double noSwingBuffer = 0;
    private double useAttackBuffer = 0;

    // Deferred off-angle checks: clients send ATTACK before their tick's movement/look packet, so player.yaw
    // at attack time is a tick behind. Evaluating the angle there false-flags normal players who turn/flick
    // while attacking, so the angle is measured once the tick's real rotation arrives (movement packet / tick end).
    private static final int MAX_PENDING_ANGLE_CHECKS = 4;
    private final boolean[] pendingAngleActive = new boolean[MAX_PENDING_ANGLE_CHECKS];
    private final long[] pendingAngleTick = new long[MAX_PENDING_ANGLE_CHECKS];
    private final SimpleCollisionBox[] pendingAngleBox = new SimpleCollisionBox[MAX_PENDING_ANGLE_CHECKS];
    private int pendingAngleNext = 0;

    // KeepSprint (raw incoming flying position tracking to avoid pre-prediction player.x/lastX lag)
    private boolean hasLastRawPos = false;
    private double lastRawX = 0;
    private double lastRawZ = 0;
    private double lastRawHSpeed = 0;
    private boolean pendingKeepSprintCheck = false;
    private double keepSprintBuffer = 0;

    // WTap-Macro, AutoBlock, Throw-Macro, Snap-Decel, Aim-Lock tracking
    private long lastStopSprintTick = -100;
    private long lastWtapAttackTick = -100;
    private double wtapMacroBuffer = 0;
    private long lastUseItemTick = -100;
    private long lastAttackInTick = -100;
    private boolean autoBlockArmed = false;
    private double autoBlockBuffer = 0;
    private double snapDecelBuffer = 0;
    private float prevAttackDeltaYaw = 0;
    private int prevTargetCenterId = -1;
    private double prevTargetCenterX = 0;
    private double prevTargetCenterZ = 0;
    private int aimLockStreak = 0;
    private long lastHotbarSwitchTick = -100;
    private boolean threwUtilityAfterSwitchThisTick = false;
    private String pendingThrowItemName = "pot";
    private double throwMacroBuffer = 0;
    private long lastSpearStabTick = -100;

    // Rolling 10-tick per-distinct-target SwitchAura table (6 distinct targets, zero heap allocation)
    private final int[] recentTargetIds = new int[]{-1, -1, -1, -1, -1, -1};
    private final long[] recentTargetTicks = new long[]{-100, -100, -100, -100, -100, -100};
    private double rollingMultiBuffer = 0;

    // Cross-reconnect active damage-suppression carry-over (stores suppressUntilMillis only; bounded)
    private static final ConcurrentHashMap<UUID, Long> RECENT_SUPPRESSION = new ConcurrentHashMap<>();

    public KillAura(GrimPlayer player) {
        super(player);
        UUID uuid = player.user != null ? player.user.getUUID() : null;
        if (uuid != null) {
            Long savedUntilMs = RECENT_SUPPRESSION.get(uuid);
            if (savedUntilMs != null) {
                long nowMs = System.currentTimeMillis();
                if (savedUntilMs <= nowMs) {
                    RECENT_SUPPRESSION.remove(uuid);
                } else {
                    this.suppressUntilNanos = System.nanoTime() + (savedUntilMs - nowMs) * 1_000_000L;
                }
            }
        }
    }

    /**
     * Suppresses all outgoing melee attack damage for this player for the configured window.
     * Called by KillAura, Reach, Hitboxes, and MaceExploit when a cheat is detected.
     */
    public void triggerDamageSuppression() {
        if (!cancelFlaggedAttacks || suppressDamageMs <= 0) return;
        long now = System.nanoTime();
        this.suppressUntilNanos = Math.max(this.suppressUntilNanos, now + suppressDamageMs * 1_000_000L);
        UUID uuid = player.user != null ? player.user.getUUID() : null;
        if (uuid != null) {
            long nowMs = System.currentTimeMillis();
            if (RECENT_SUPPRESSION.size() > 256) {
                RECENT_SUPPRESSION.entrySet().removeIf(e -> e.getValue() <= nowMs);
            }
            RECENT_SUPPRESSION.put(uuid, nowMs + suppressDamageMs);
        }
    }

    /**
     * Triggered from Check.recordFlag so movement/velocity/timer/combat hackers deal 0 damage
     * for the entire suppression window (purely time-based so fast-clicking KillAura cannot burn through it).
     */
    public void onAnyCheckFlagged(Check check) {
        if (!cancelFlaggedAttacks || !suppressOnAnyFlag || suppressDamageMs <= 0) return;
        String name = check.getCheckName();
        if (name == null) return;

        // Instant 0-damage on high-confidence combat & freeze checks (VL 1)
        if (name.equals("KillAura") || name.equals("Reach") || name.equals("Hitboxes")
                || name.equals("MaceExploit") || name.equals("Criticals") || name.equals("CrystalAnchor")
                || name.equals("Autoclicker") || name.equals("AutoTotem") || name.equals("MidAirFreeze")
                || name.equals("InvalidInteractCursor") || name.startsWith("MultiInteract")) {
            triggerDamageSuppression();
            return;
        }

        // For aim/knockback/timer/movement checks, require >= 3 VL so a single lag spike
        // or alt-tab never strips damage from a legitimate player
        if (check.getViolations() >= 3 && (name.startsWith("Aim") || name.equals("AntiKB")
                || name.equals("AntiExplosion") || name.equals("Phase") || name.contains("Timer")
                || name.equals("Simulation") || name.equals("NoSlow") || name.equals("NoFall")
                || name.startsWith("Sprint") || name.equals("GroundSpoof") || name.startsWith("Vehicle")
                || name.startsWith("MultiActions") || name.startsWith("Elytra") || name.equals("FastUse")
                || name.equals("Scaffold") || name.equals("InventoryHack")
                || name.equals("AntiFakeLag") || name.equals("AutoMine"))) {
            triggerDamageSuppression();
        }
    }

    public boolean isCombatSuppressed() {
        return cancelFlaggedAttacks && suppressDamageMs > 0 && System.nanoTime() < suppressUntilNanos;
    }


    private static boolean isSpear(ItemStack item) {
        if (item == null || item.getType() == null) return false;
        if (item.hasComponent(ComponentTypes.PIERCING_WEAPON)) return true;
        String key = item.getType().getName().getKey();
        return endsWithIgnoreCase(key, "_spear");
    }

    private static float angleDiff(float a, float b) {
        float diff = Math.abs(a - b) % 360.0f;
        return diff > 180.0f ? 360.0f - diff : diff;
    }

    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        if (!enabled || player.disableGrim) return;

        if (event.getPacketType() == PacketType.Play.Client.ANIMATION
                || event.getPacketType() == PacketType.Play.Client.PUNCH) {
            // Clear pending swing check (vanilla 1.9+ sends ANIMATION/PUNCH right AFTER ATTACK in the same tick)
            pendingSwingCheck = false;
            noSwingBuffer = Math.max(0, noSwingBuffer - 0.5);
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.ENTITY_ACTION) {
            if (checkWtapMacro && !isBedrockPlayer() && player.gamemode != GameMode.CREATIVE && player.gamemode != GameMode.SPECTATOR) {
                WrapperPlayClientEntityAction.Action act = new WrapperPlayClientEntityAction(event).getAction();
                if (act == WrapperPlayClientEntityAction.Action.STOP_SPRINTING) {
                    lastStopSprintTick = tickCounter;
                } else if (act == WrapperPlayClientEntityAction.Action.START_SPRINTING) {
                    if (isSpearDashMacroExempt(600L)) return;
                    if (lastStopSprintTick == tickCounter && lastWtapAttackTick == tickCounter) {
                        wtapMacroBuffer += 1.0;
                        if (wtapMacroBuffer >= 5.0) {
                            wtapMacroBuffer = 2.5;
                            if (flag("wtap-macro(0-tick)")) {

                                triggerDamageSuppression();

                            }
                        }
                    } else {
                        wtapMacroBuffer = Math.max(0, wtapMacroBuffer - 0.25);
                    }
                }
            }
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            if (checkThrowMacro && !isBedrockPlayer()
                    && System.nanoTime() >= ignoreBurstUntilNanos
                    && threwUtilityAfterSwitchThisTick
                    && lastHotbarSwitchTick == tickCounter) {
                threwUtilityAfterSwitchThisTick = false;
                throwMacroBuffer += 1.0;
                if (throwMacroBuffer >= 3.0) {
                    throwMacroBuffer = 1.5;
                    if (flag("throw-macro(0-tick " + pendingThrowItemName + ")")) {

                        triggerDamageSuppression();

                    }
                }
            }
            lastHotbarSwitchTick = tickCounter;
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.USE_ITEM) {
            lastUseItemTick = tickCounter;
            autoBlockArmed = false;
            if (checkThrowMacro && !isBedrockPlayer() && lastHotbarSwitchTick == tickCounter) {
                com.github.retrooper.packetevents.protocol.player.InteractionHand hand =
                        new WrapperPlayClientUseItem(event).getHand();
                ItemStack used = hand != null ? player.inventory.getItemInHand(hand) : player.inventory.getHeldItem();
                if (used != null && (used.is(ItemTypes.SPLASH_POTION) || used.is(ItemTypes.LINGERING_POTION) || used.is(ItemTypes.ENDER_PEARL))) {
                    threwUtilityAfterSwitchThisTick = true;
                    pendingThrowItemName = used.is(ItemTypes.ENDER_PEARL) ? "pearl" : "pot";
                }
            }
            return;
        }

        // Advance tickCounter on validated CLIENT_TICK_END for 1.21.2+ clients (>=30ms spacing, <=22/sec)
        if (event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END && player.supportsEndTick()) {
            // No movement packet with this tick's look arrived (idle 1.21.2+ client) - the last sent rotation is
            // still the rotation the attack used, so evaluate deferred off-angle checks with it.
            evaluatePendingAngleChecks(player.yaw, player.pitch, player.lastYaw);
            long now = System.nanoTime();
            if (tickEndWindowStartNanos == 0 || (now - tickEndWindowStartNanos) >= 1_000_000_000L) {
                tickEndWindowStartNanos = now;
                tickEndsInWindow = 0;
            }
            if (tickEndsInWindow < 22 && (lastTickEndNanos == 0 || (now - lastTickEndNanos) >= 30_000_000L)) {
                lastTickEndNanos = now;
                tickEndsInWindow++;
                threwUtilityAfterSwitchThisTick = false;
                autoBlockArmed = false;
                tickCounter++;
            }
            return;
        }

        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            long now = System.nanoTime();
            if (lastFlyingNanos != 0 && (now - lastFlyingNanos) > 250_000_000L) {
                ignoreBurstUntilNanos = now + 150_000_000L;
                lastHotbarSwitchTick = -100;
                snapAttackTick = -100;
                pendingKeepSprintCheck = false;
                pendingSwingCheck = false;
            }
            lastFlyingNanos = now;

            threwUtilityAfterSwitchThisTick = false;
            autoBlockArmed = false;

            // Compute true incoming horizontal speed & raw rotation from the flying packet
            WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);
            double incomingHSpeed = 0.0;
            boolean hasIncomingSpeed = false;
            if (player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) {
                hasLastRawPos = false;
                hasRawRot = false;
                hasPrevRawRot = false;
                lastRawHSpeed = 0.0;
                lastHotbarSwitchTick = -100;
                threwUtilityAfterSwitchThisTick = false;
            } else {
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
            }
            if (player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) {
                // already reset above
            } else if (flying.hasPositionChanged()) {
                double rx = flying.getLocation().getX();
                double rz = flying.getLocation().getZ();
                if (hasLastRawPos) {
                    incomingHSpeed = fastHypot(rx - lastRawX, rz - lastRawZ);
                    hasIncomingSpeed = true;
                    lastRawHSpeed = incomingHSpeed;
                }
                lastRawX = rx;
                lastRawZ = rz;
                hasLastRawPos = true;
            } else {
                lastRawHSpeed = 0.0;
            }

            // KeepSprint check: scale by Speed potion/MOVEMENT_SPEED attribute, require grounded movement
            // (sprint-jump takeoff & air decay legitimately exceed 0.235 even after 0.6x attack slow),
            // and exempt Ice/Slime/stuck-speed/KB/flying transitions so legit PvP never falses.
            if (checkKeepSprint && pendingKeepSprintCheck && !isBedrockPlayer()) {
                pendingKeepSprintCheck = false;
                int speedAmp = player.compensatedEntities.getPotionLevelForPlayer(PotionTypes.SPEED).orElse(-1);
                double speedMult = speedAmp >= 0 ? (1.0 + 0.2 * (speedAmp + 1)) : 1.0;
                double attrMult = player.compensatedEntities.self.getAttributeValue(Attributes.MOVEMENT_SPEED) / 0.1;
                double effectiveMult = Math.max(speedMult, attrMult);
                if (hasIncomingSpeed && player.isSprinting && player.onGround && player.lastOnGround
                        && incomingHSpeed > 0.235 * effectiveMult
                        && !player.wasTouchingWater && !player.wasTouchingLava
                        && !player.uncertaintyHandler.isSteppingOnIce
                        && !player.uncertaintyHandler.isSteppingOnSlime
                        && !player.uncertaintyHandler.wasAffectedByStuckSpeed()
                        && !player.uncertaintyHandler.lastFlyingTicks.hasOccurredSince(5)
                        && !player.isGliding && !player.inRealVehicle() && !player.isRiptidePose
                        && player.firstBreadKB == null && player.likelyKB == null
                        && player.firstBreadExplosion == null && player.likelyExplosions == null
                        && System.nanoTime() >= ignoreBurstUntilNanos
                        && (tickCounter - lastSpearStabTick) > 15
                        && !isSpearDashMacroExempt(1000L)
                        && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) {
                    keepSprintBuffer += 1.0;
                    if (keepSprintBuffer >= 4.0) {
                        keepSprintBuffer = 2.0;
                        if (flag(String.format("keep-sprint(spd=%.3f)", incomingHSpeed))) {

                            triggerDamageSuppression();

                        }
                    }
                } else {
                    keepSprintBuffer = Math.max(0, keepSprintBuffer - 0.5);
                }
            }
            // Evaluate previous tick's post-attack swing check only after the full tick has completed
            if (checkNoSwing && pendingSwingCheck && !isBedrockPlayer()
                    && player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_9)) {
                pendingSwingCheck = false;
                if (now >= ignoreBurstUntilNanos && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) {
                    noSwingBuffer += 1.0;
                if (noSwingBuffer >= 5.0) {
                    noSwingBuffer = 2.5;
                    if (flag("no-swing")) {

                        triggerDamageSuppression();

                    }
                }
                }
            }

            if (player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(3)) {
                snapAttackTick = -100;
            }

            wasUsingItemLastTick = player.packetStateData.isSlowedByUsingItem();
            if (!player.supportsEndTick()) {
                tickCounter++;
            }
            return;
        }

        if (event.isCancelled()) return;

        // AutoBlock (0-tick USE_ITEM + ATTACK + RELEASE_USE_ITEM in same tick) & Spear STAB suppression
        if (event.getPacketType() == PacketType.Play.Client.PLAYER_DIGGING) {
            com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging dig =
                    new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging(event);
            if (checkAutoBlock && !isBedrockPlayer() && !isSpearDashMacroExempt(500L)
                    && dig.getAction() == com.github.retrooper.packetevents.protocol.player.DiggingAction.RELEASE_USE_ITEM) {
                if (autoBlockArmed && lastUseItemTick == tickCounter && lastAttackInTick == tickCounter) {
                    autoBlockArmed = false;
                    autoBlockBuffer += 1.0;
                    if (autoBlockBuffer >= 4.0) {
                        autoBlockBuffer = 2.0;
                        cancelFlagAndSuppress(event, "auto-block(0-tick)");
                        return;
                    }
                } else {
                    autoBlockArmed = false;
                    autoBlockBuffer = Math.max(0, autoBlockBuffer - 0.5);
                }
            }
            if (dig.getAction() == DiggingAction.STAB) {
                lastSpearStabTick = tickCounter;
                if (isHoldingSpear()) {
                    player.lastSpearStabNanos = System.nanoTime();
                }
                if (isCombatSuppressed()
                        && player.gamemode != GameMode.CREATIVE
                        && player.gamemode != GameMode.SPECTATOR) {
                    cancelAttack(event);
                }
            }
            return;
        }

        int entityId = -1;
        if (event.getPacketType() == PacketType.Play.Client.ATTACK) {
            entityId = new WrapperPlayClientAttack(event).getEntityId();
        } else if (event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            WrapperPlayClientInteractEntity interact = new WrapperPlayClientInteractEntity(event);
            if (interact.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
                entityId = interact.getEntityId();
            }
        }

        if (entityId != -1) {
            handleAttack(event, entityId);
        }
    }

    private void handleAttack(PacketReceiveEvent event, int entityId) {
        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR) return;

        // 0. If player was recently caught cheating (KillAura/Reach/Hitboxes/MaceExploit), block all damage!
        if (isCombatSuppressed()) {
            cancelAttack(event);
            return;
        }
        PacketEntity target = player.compensatedEntities.entityMap.get(entityId);
        SimpleCollisionBox targetBox = target != null ? target.getPossibleCollisionBoxes() : null;
        Vector3d targetCenter = targetBox != null
                ? new Vector3d((targetBox.minX + targetBox.maxX) * 0.5, (targetBox.minY + targetBox.maxY) * 0.5, (targetBox.minZ + targetBox.maxZ) * 0.5)
                : null;

        if (isSpearDashMacroExempt(500L)) {
            updateLastAttack(entityId, targetCenter);
            return;
        }

        // 1. Multi-Aura: use client tick delta (server/GC lag-spike proof!) instead of wall-clock nanos
        // Matrix 1.21.11 fix: allow aligned Spear piercing hits (<=35 deg) in the same tick
        if (checkMultiAura && target != null && target.isLivingEntity
                && lastTargetId != -1 && lastTargetId != entityId
                && System.nanoTime() >= ignoreBurstUntilNanos) {
            long dtTicks = tickCounter - lastAttackTick;
            boolean holdingSpear = isSpear(player.inventory.getHeldItem());
            double angleBetween = (lastTargetPos != null && targetCenter != null)
                    ? horizontalAngleBetweenTargets(lastTargetPos, targetCenter)
                    : 180.0;
            if (dtTicks == 0 && (!holdingSpear || angleBetween > 35.0)) {
                cancelFlagAndSuppress(event, "multi-aura(same-tick)");
                updateLastAttack(entityId, targetCenter);
                return;
            }
            boolean recentSpearDash = holdingSpear || (tickCounter - lastSpearStabTick) <= 5;
            double switchAngleThreshold = recentSpearDash ? 110.0 : 65.0;
            if (dtTicks <= 1 && lastTargetPos != null && targetCenter != null && angleBetween > switchAngleThreshold) {
                cancelFlagAndSuppress(event, String.format("multi-aura(switch=%.1fdeg)", angleBetween));
                updateLastAttack(entityId, targetCenter);
                return;
            }
            // Rolling 10-tick (500ms) per-distinct-target SwitchAura detector (catches 2-4 tick & multi-hit switch auras)
            if (target != null && target.isLivingEntity && angleBetween > 35.0) {
                int distinctIn10 = 1; // current entityId
                for (int i = 0; i < recentTargetIds.length; i++) {
                    int prevId = recentTargetIds[i];
                    if (prevId != -1 && prevId != entityId && (tickCounter - recentTargetTicks[i]) <= 10) {
                        distinctIn10++;
                    }
                }
                if (distinctIn10 >= 3) {
                    rollingMultiBuffer += 1.0;
                    if (rollingMultiBuffer >= 2.0) {
                        rollingMultiBuffer = 1.0;
                        cancelFlagAndSuppress(event, "multi-aura(3-targets/10t)");
                        updateLastAttack(entityId, targetCenter);
                        return;
                    }
                } else {
                    rollingMultiBuffer = Math.max(0, rollingMultiBuffer - 0.25);
                }
            }
        }

        // 2. ClickAura / Backwards KillAura: measure angle to closest point on the client-interpolated hitbox.
        // ATTACK arrives before this tick's movement/look packet, so player.yaw/pitch are a tick behind here;
        // queue the check and evaluate it as soon as the real attack rotation is known.
        if (checkInvalidAngle && target != null && targetBox != null
                && target.isLivingEntity && !player.isGliding && !player.inRealVehicle() && (target.riding == null || !target.riding.isRealVehicle())) {
            queueAngleCheck(targetBox);
        }

        // 3. Attacking while actively eating / drinking / blocking / drawing bow (exempts 1.21.11 Spear charge)
        if (checkUsingItem && !isBedrockPlayer() && wasUsingItemLastTick && player.packetStateData.isSlowedByUsingItem()
                && !isSpear(player.inventory.getHeldItem()) && !isSpear(player.inventory.getOffHand())) {
            useAttackBuffer += 1.0;
            if (useAttackBuffer >= 3.0) {
                useAttackBuffer = 1.5;
                cancelFlagAndSuppress(event, "attack-while-using");
                updateLastAttack(entityId, targetCenter);
                return;
            }
        } else {
            useAttackBuffer = Math.max(0, useAttackBuffer - 0.5);
        }

        // 4. Arm post-attack swing check (resolved on ANIMATION/PUNCH or next movement tick — avoids 1.9+ packet-order FPs)
        if (checkNoSwing && !isBedrockPlayer() && player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_9)) {
            pendingSwingCheck = true;
        }

        // Record pre-attack snap state for Silent-Aim snap-back detection in process(RotationUpdate)
        if (!player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(3)) {
            float curY = hasRawRot ? rawYaw : player.yaw;
            float prevY = hasPrevRawRot ? prevRawYaw : player.lastYaw;
            float prevP = hasPrevRawRot ? prevRawPitch : player.lastPitch;
            float yawStep = angleDiff(curY, prevY);
            if (yawStep > 35.0f) {
                preSnapYaw = prevY;
                preSnapPitch = prevP;
                snapDeltaYaw = yawStep;
                snapAttackTick = tickCounter;
            }
        }

        // Arm post-attack combat state (WTap-Macro, AutoBlock, KeepSprint) for normal attacks
        lastWtapAttackTick = tickCounter;
        lastAttackInTick = tickCounter;
        if (lastUseItemTick == tickCounter) {
            autoBlockArmed = true;
        }
        if (checkKeepSprint && target != null && target.isLivingEntity && player.isSprinting
                && !isSpear(player.inventory.getHeldItem())
                && lastRawHSpeed > 0.23
                && shouldSlowSprintOnAttack()) {
            pendingKeepSprintCheck = true;
        }

        updateLastAttack(entityId, targetCenter);
    }

    /**
     * Vanilla (1.9+) only applies the 0.6x sprint-attack slowdown and stops sprinting when the attack
     * is made with >= 90% cooldown progress (or with a Knockback enchant before 1.21). 1.8 clients
     * always slow on a sprint attack. Arming KeepSprint on early spam clicks false-flags normal
     * players who click during cooldown, especially with slow weapons such as the Mace.
     */
    private boolean shouldSlowSprintOnAttack() {
        if (player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_8)) return true;
        if (player.attackCooldown.getMinimumProgress() > 0.9F) return true;
        if (player.getClientVersion().isOlderThan(ClientVersion.V_1_21)) {
            ItemStack held = player.inventory.getHeldItem();
            return held != null && held.getEnchantmentLevel(EnchantmentTypes.KNOCKBACK) > 0;
        }
        return false;
    }

    @Override
    public void process(final RotationUpdate rotationUpdate) {
        if (!enabled || player.disableGrim) return;

        // Evaluate deferred off-angle checks with the real rotation the attack was made with
        evaluatePendingAngleChecks(rotationUpdate.newYaw(), rotationUpdate.newPitch(), rotationUpdate.oldYaw());

        if (isBedrockPlayer()) return;
        if (player.gamemode == GameMode.CREATIVE || player.gamemode == GameMode.SPECTATOR) return;

        // 5. Silent-Aim Snap-Back Detection (snaps >35 deg to attack, then snaps right back within 2 ticks)
        if (checkSnapRotation && snapAttackTick >= 0) {
            if (player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(3)) {
                snapAttackTick = -100;
                return;
            }
            long ticksSinceSnap = tickCounter - snapAttackTick;
            if (ticksSinceSnap >= 1 && ticksSinceSnap <= 2) {
                float returnYawDiff = angleDiff(player.yaw, preSnapYaw);
                float returnPitchDiff = Math.abs(player.pitch - preSnapPitch);
                if (returnYawDiff < 12.0f && returnPitchDiff < 12.0f && snapDeltaYaw > 35.0f) {
                    snapAttackTick = -100;
                    snapBuffer += 1.0;
                    if (snapBuffer >= 2.0) {
                        snapBuffer = 1.0;
                        if (flag(String.format("silent-snap(delta=%.1fdeg)", snapDeltaYaw))) {

                            triggerDamageSuppression();

                        }
                    }
                }
            } else if (ticksSinceSnap > 2) {
                snapAttackTick = -100;
                snapBuffer = Math.max(0, snapBuffer - 0.25);
            }
        }

        // 6. Combat Aimbot Checks (GCD flaw + Vulcan Constant-Yaw + Vulcan Zero-Pitch tracking)
        if ((tickCounter - lastAttackTick) <= 3) {
            float deltaYaw = rotationUpdate.deltaYawABS();
            float deltaPitch = rotationUpdate.deltaPitchABS();

            if (checkGcdAimbot && deltaYaw > 1.5f && deltaPitch > 0.5f && deltaPitch < 20.0f && Math.abs(player.pitch) < 85.0f) {
                AimProcessor aim = player.checkManager.get(AimProcessor.class);
                if (aim != null && aim.divisorPitch > 0 && aim.divisorPitch < 0.0001) {
                    gcdBuffer += 1.0;
                    if (gcdBuffer >= 8.0) {
                        gcdBuffer = 4.0;
                        if (flag(String.format("aim-gcd(div=%.6f)", aim.divisorPitch))) {

                            triggerDamageSuppression();

                        }
                    }
                } else {
                    gcdBuffer = Math.max(0, gcdBuffer - 0.5);
                }
            }

            // 7. Vulcan Constant-Rotation Aimbot (exact repeating non-zero yaw speed across 5+ combat ticks)
            if (checkConstantAim) {
                if (deltaYaw > 1.5f && Math.abs(deltaYaw - lastCombatDeltaYaw) < 0.0005f) {
                    constantYawStreak++;
                    if (constantYawStreak >= 5) {
                        constantYawStreak = 2;
                        if (flag(String.format("aim-constant(dy=%.3f)", deltaYaw))) {

                            triggerDamageSuppression();

                        }
                    }
                } else {
                    constantYawStreak = 0;
                }
                lastCombatDeltaYaw = deltaYaw;
            }

            // 8. Vulcan Pitch-Lock Aimbot (large yaw tracking >4 deg with 0.0 pitch change for 8+ combat ticks)
            if (checkZeroPitch) {
                if (deltaYaw > 4.0f && deltaPitch == 0.0f && Math.abs(player.pitch) < 80.0f) {
                    zeroPitchStreak++;
                    if (zeroPitchStreak >= 8) {
                        zeroPitchStreak = 4;
                        if (flag(String.format("aim-pitch-lock(dy=%.1f)", deltaYaw))) {

                            triggerDamageSuppression();

                        }
                    }
                } else if (deltaPitch > 0.0f) {
                    zeroPitchStreak = 0;
                } else {
                    zeroPitchStreak = Math.max(0, zeroPitchStreak - 1);
                }
            }

            // 9. Polar Snap-Deceleration (snapping >35 deg onto target then immediately freezing <0.15 deg with 0 deceleration)
            if (checkSnapRotation && prevAttackDeltaYaw > 35.0f && deltaYaw < 0.15f && deltaPitch < 0.15f
                    && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(4)) {
                snapDecelBuffer += 1.0;
                if (snapDecelBuffer >= 4.0) {
                    snapDecelBuffer = 2.0;
                    if (flag(String.format("snap-decel(jump=%.1fdeg)", prevAttackDeltaYaw))) {

                        triggerDamageSuppression();

                    }
                }
            } else {
                snapDecelBuffer = Math.max(0, snapDecelBuffer - 0.35);
            }
            prevAttackDeltaYaw = deltaYaw;

            // 10. Polar/Intave Combat Aim-Lock: tracking moving target center <0.6 deg for 10+ active turning ticks
            if (checkAimLock && lastTargetId != -1 && deltaYaw > 1.2f
                    && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)) {
                PacketEntity target = player.compensatedEntities.entityMap.get(lastTargetId);
                SimpleCollisionBox box = target != null ? target.getPossibleCollisionBoxes() : null;
                if (target != null && target.isLivingEntity && box != null) {
                    double tcx = (box.minX + box.maxX) * 0.5;
                    double tcy = (box.minY + box.maxY) * 0.5;
                    double tcz = (box.minZ + box.maxZ) * 0.5;
                    double targetMove = (prevTargetCenterId == lastTargetId)
                            ? fastHypot(tcx - prevTargetCenterX, tcz - prevTargetCenterZ)
                            : 0.0;
                    prevTargetCenterId = lastTargetId;
                    prevTargetCenterX = tcx;
                    prevTargetCenterZ = tcz;

                    double dx = tcx - player.x;
                    double dy = tcy - (player.y + player.getEyeHeight());
                    double dz = tcz - player.z;
                    double horiz = fastHypot(dx, dz);
                    if (horiz > 1.0 && targetMove > 0.08) {
                        float expYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                        float expPitch = (float) Math.toDegrees(-Math.atan2(dy, horiz));
                        double err = fastHypot(angleDiff(player.yaw, expYaw), Math.abs(player.pitch - expPitch));
                        if (err < 0.6) {
                            aimLockStreak++;
                            if (aimLockStreak >= 10) {
                                aimLockStreak = 5;
                                if (flag(String.format("aim-lock(err=%.2f, streak=10)", err))) {

                                    triggerDamageSuppression();

                                }
                            }
                        } else {
                            aimLockStreak = Math.max(0, aimLockStreak - 2);
                        }
                    } else {
                        aimLockStreak = 0;
                    }
                } else {
                    aimLockStreak = 0;
                }
            } else {
                aimLockStreak = 0;
            }
        } else {
            constantYawStreak = 0;
            zeroPitchStreak = 0;
            prevAttackDeltaYaw = 0;
            aimLockStreak = 0;
        }
    }

    private void queueAngleCheck(SimpleCollisionBox box) {
        int slot = pendingAngleNext;
        pendingAngleNext = (pendingAngleNext + 1) % MAX_PENDING_ANGLE_CHECKS;
        pendingAngleActive[slot] = true;
        pendingAngleTick[slot] = tickCounter;
        pendingAngleBox[slot] = box.copy();
    }

    /**
     * Evaluates queued off-angle checks once the rotation the attack was actually made with is known
     * (the tick's movement packet has been processed, or the tick ended without a movement packet).
     */
    private void evaluatePendingAngleChecks(float curYaw, float curPitch, float prevYaw) {
        for (int i = 0; i < MAX_PENDING_ANGLE_CHECKS; i++) {
            if (!pendingAngleActive[i]) continue;
            pendingAngleActive[i] = false;
            SimpleCollisionBox box = pendingAngleBox[i];
            pendingAngleBox[i] = null;
            if (box == null) continue;
            // Drop checks that belong to an older tick (e.g. a teleport or a skipped movement tick)
            if (pendingAngleTick[i] != tickCounter) continue;
            if (player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(1)) continue;

            Vector3dm closest = VectorUtils.cutBoxToVector(player.x, player.y + player.getEyeHeight(), player.z, box);
            double dx = closest.getX() - player.x;
            double dz = closest.getZ() - player.z;
            double horizDistSq = dx * dx + dz * dz;
            if (horizDistSq <= 0.36 || Math.abs(curPitch) >= 70.0f) continue;

            boolean bedrock = isBedrockPlayer();
            float targetYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            float minDiff = Math.min(angleDiff(curYaw, targetYaw), angleDiff(prevYaw, targetYaw));
            if (hasRawRot) minDiff = Math.min(minDiff, angleDiff(rawYaw, targetYaw));
            if (hasPrevRawRot) minDiff = Math.min(minDiff, angleDiff(prevRawYaw, targetYaw));

            if (horizDistSq <= 2.25 || bedrock) {
                // Close-range (0.6-1.5b) or Bedrock: only catch blatant behind-the-back hits (>135 deg) with 2-hit buffer
                if (minDiff > 135.0f) {
                    offAngleBuffer += 1.0;
                    if (offAngleBuffer >= 2.0) {
                        offAngleBuffer = 1.0;
                        flagOffAngle(minDiff);
                    }
                } else {
                    offAngleBuffer = Math.max(0, offAngleBuffer - 0.5);
                }
            } else if (minDiff > maxAttackAngleDeg) {
                // >1.5b Java: instant flag for true behind-the-back hits (>135 deg); buffer 105-135 deg for fast flicks
                if (minDiff > 135.0f) {
                    flagOffAngle(minDiff);
                } else {
                    if (isSpear(player.inventory.getHeldItem()) || (tickCounter - lastSpearStabTick) <= 5) {
                        offAngleBuffer = Math.max(0, offAngleBuffer - 0.5);
                    } else {
                        offAngleBuffer += 1.0;
                    }
                    if (offAngleBuffer >= 2.0) {
                        offAngleBuffer = 1.0;
                        flagOffAngle(minDiff);
                    }
                }
            } else {
                offAngleBuffer = Math.max(0, offAngleBuffer - 0.5);
            }
        }
    }

    private void flagOffAngle(float minDiff) {
        if (flag(String.format("off-angle(diff=%.1fdeg)", minDiff))) {
            triggerDamageSuppression();
        }
    }

    private double horizontalAngleBetweenTargets(Vector3d a, Vector3d b) {
        double ax = a.x - player.x, az = a.z - player.z;
        double bx = b.x - player.x, bz = b.z - player.z;
        double lenA = fastHypot(ax, az);
        double lenB = fastHypot(bx, bz);
        if (lenA < 0.7 || lenB < 0.7) return 0;
        double cos = Math.max(-1.0, Math.min(1.0, (ax * bx + az * bz) / (lenA * lenB)));
        return Math.toDegrees(Math.acos(cos));
    }

    private void updateLastAttack(int entityId, Vector3d targetPos) {
        this.lastAttackTick = tickCounter;
        this.lastTargetId = entityId;
        this.lastTargetPos = targetPos;
        int replaceIdx = 0;
        long oldestTick = Long.MAX_VALUE;
        for (int i = 0; i < recentTargetIds.length; i++) {
            if (recentTargetIds[i] == entityId) {
                recentTargetTicks[i] = tickCounter;
                return;
            }
            if (recentTargetTicks[i] < oldestTick) {
                oldestTick = recentTargetTicks[i];
                replaceIdx = i;
            }
        }
        recentTargetIds[replaceIdx] = entityId;
        recentTargetTicks[replaceIdx] = tickCounter;
    }

    private void cancelFlagAndSuppress(PacketReceiveEvent event, String verbose) {
        if (flag(verbose)) {
            cancelAttack(event);
            triggerDamageSuppression();
        }
    }

    private void cancelAttack(PacketReceiveEvent event) {
        if (shouldModifyPackets() && cancelFlaggedAttacks) {
            event.setCancelled(true);
            player.onPacketCancel();
        }
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        this.enabled = config.getBooleanElse("KillAura.enabled", true);
        this.cancelFlaggedAttacks = config.getBooleanElse("KillAura.cancel-flagged-attacks", true);
        this.suppressDamageMs = config.getIntElse("KillAura.suppress-damage-ms", 3000);
        this.suppressOnAnyFlag = config.getBooleanElse("KillAura.suppress-on-any-flag", true);
        this.checkMultiAura = config.getBooleanElse("KillAura.check-multi-aura", true);
        this.checkSnapRotation = config.getBooleanElse("KillAura.check-snap-rotation", true);
        this.checkInvalidAngle = config.getBooleanElse("KillAura.check-invalid-angle", true);
        this.maxAttackAngleDeg = config.getDoubleElse("KillAura.max-attack-angle-deg", 105.0);
        this.checkGcdAimbot = config.getBooleanElse("KillAura.check-gcd-aimbot", true);
        this.checkConstantAim = config.getBooleanElse("KillAura.check-constant-aim", true);
        this.checkZeroPitch = config.getBooleanElse("KillAura.check-zero-pitch", true);
        this.checkKeepSprint = config.getBooleanElse("KillAura.check-keep-sprint", true);
        this.checkWtapMacro = config.getBooleanElse("KillAura.check-wtap-macro", true);
        this.checkAutoBlock = config.getBooleanElse("KillAura.check-auto-block", true);
        this.checkAimLock = config.getBooleanElse("KillAura.check-aim-lock", true);
        this.checkThrowMacro = config.getBooleanElse("KillAura.check-throw-macro", true);
        this.checkNoSwing = config.getBooleanElse("KillAura.check-no-swing", true);
        this.checkUsingItem = config.getBooleanElse("KillAura.check-using-item", true);
    }
}
