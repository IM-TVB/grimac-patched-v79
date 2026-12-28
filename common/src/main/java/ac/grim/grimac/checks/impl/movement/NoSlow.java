package ac.grim.grimac.checks.impl.movement;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.type.PostPredictionListener;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.anticheat.update.PredictionComplete;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.potion.PotionTypes;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import org.jetbrains.annotations.NotNull;


@CheckData(name = "NoSlow", stableKey = "grim.movement.noslow", description = "Was not slowed while using an item or moving through cobwebs", setback = 5)
public class NoSlow extends Check implements PostPredictionListener {
    // The player sends that they switched items the next tick if they switch from an item that can be used
    // to another item that can be used.  What the fuck Mojang.  Affects 1.8 (and most likely 1.7) clients.
    public boolean didSlotChangeLastTick = false;
    public int flaggedMainHandSlotLastTick = -1;
    private boolean needFlag;
    private double offsetToFlag;
    private double bestOffset = 1;
    private boolean receivedOffset = false;

    // Hardened NoSlow state (patches Grim #2708, #3067, #3039 + Vulcan/Matrix/Intave techniques)
    private double altBuffer = 0.0;
    private double cobwebBuffer = 0.0;
    private int sprintUseTicks = 0;

    private boolean checkAlternatingBypass;
    private boolean checkSprintNoSlow;
    private boolean checkCobwebNoSlow;
    private boolean resetItemOnFlag;

    public NoSlow(GrimPlayer player) {
        super(player);
    }


    private static boolean isSpear(ItemStack item) {
        if (item == null || item.getType() == null) return false;
        if (item.hasComponent(ComponentTypes.PIERCING_WEAPON)) return true;
        String key = item.getType().getName().getKey();
        return endsWithIgnoreCase(key, "_spear");
    }

    private boolean isExemptNoSlowItem(ItemStack item) {
        if (item == null || item.getType() == null) return false;
        // Fix Grim #2396 (1.21.11 Spear does not slow) & #2259 (Riptide Trident under roof in rain without offhand bypass)
        if (isSpear(item)) return true;
        return item.getType() == ItemTypes.TRIDENT && (player.wasTouchingWater || player.isRiptidePose);
    }

    private void resetActiveItemIfConfigured() {
        if (resetItemOnFlag && player.platformPlayer != null) {
            GrimAPI.INSTANCE.getItemResetHandler().resetItemUsage(player.platformPlayer);
        }
    }

    @Override
    public void onPredictionComplete(final PredictionComplete predictionComplete) {
        // Upstream #2864: a failed tick only carries over if the player is still using an item
        // in the same slot; switching slots must not inherit the previous item's violation state.
        boolean carryoverFlagged = false;
        if (needFlag && flaggedMainHandSlotLastTick == player.packetStateData.lastSlotSelected
                && player.packetStateData.isSlowedByUsingItem() && !didSlotChangeLastTick
                && !player.isGliding && !player.inVehicle() && !player.isFlying && !player.isRiptidePose
                && !isExemptNoSlowItem(player.inventory.getHeldItem())
                && !isExemptNoSlowItem(player.inventory.getOffHand())
                && !isSpearDashMacroExempt(500L)) {
            if (flagWithSetback("item(two-tick)")) {
                resetActiveItemIfConfigured();
            }
            carryoverFlagged = true;
        }
        needFlag = false;

        if (!predictionComplete.isChecked()) return;

        // Fix Grim Issue #2708: exempt Elytra gliding, vehicles, creative flight, and riptide from item-use NoSlow
        if (player.isGliding || player.inVehicle() || player.isFlying || player.isRiptidePose) {
            flaggedMainHandSlotLastTick = -1;
            altBuffer = 0.0;
            sprintUseTicks = 0;
            cobwebBuffer = Math.max(0.0, cobwebBuffer - 0.5);
            bestOffset = 1;
            receivedOffset = false;
            didSlotChangeLastTick = false;
            return;
        }

        double horizSpeed = fastHypot(player.x - player.lastX, player.z - player.lastZ);
        int speedAmp = player.compensatedEntities.getPotionLevelForPlayer(PotionTypes.SPEED).orElse(-1);
        double speedMult = speedAmp >= 0 ? (1.0 + 0.2 * (speedAmp + 1)) : 1.0;

        // 1. Prediction-based item-use NoSlow + Fix Grim #3067 (alternating-tick), #2396 (Spear), #2259 (Trident)
        boolean exemptUseItem = isExemptNoSlowItem(player.inventory.getHeldItem())
                || isExemptNoSlowItem(player.inventory.getOffHand())
                || isSpearDashMacroExempt(500L);
        int flaggedMainHandSlotThisTick = -1;
        if (player.packetStateData.isSlowedByUsingItem() && !exemptUseItem) {
            // 1.8 users are not slowed the first tick they use an item, strangely
            boolean skipSlotChangeTick = false;
            if (player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_8) && didSlotChangeLastTick) {
                flaggedMainHandSlotLastTick = -1;
                skipSlotChangeTick = true;
            }

            if (!skipSlotChangeTick && receivedOffset
                    && (player.packetStateData.itemInUseHand == InteractionHand.OFF_HAND
                        || player.packetStateData.getSlowedByUsingItemSlot() == player.packetStateData.lastSlotSelected)) {
                if (bestOffset > offsetToFlag) {
                    altBuffer = Math.min(4.0, altBuffer + 1.0);
                    boolean usingInOffHand = player.packetStateData.itemInUseHand == InteractionHand.OFF_HAND;
                    boolean failedLastTickInSameSlot = flaggedMainHandSlotLastTick == player.packetStateData.lastSlotSelected;
                    if (!carryoverFlagged && (usingInOffHand || failedLastTickInSameSlot)) {
                        if (flagWithSetback(String.format("item(off=%.4f)", bestOffset))) {
                            resetActiveItemIfConfigured();
                        }
                        altBuffer = Math.max(0.0, altBuffer - 1.0);
                    } else if (!carryoverFlagged && checkAlternatingBypass && altBuffer >= 2.0) {
                        if (flagWithSetback(String.format("alt-tick(off=%.4f)", bestOffset))) {
                            resetActiveItemIfConfigured();
                        }
                        altBuffer = 1.0;
                    }
                    if (!usingInOffHand) {
                        flaggedMainHandSlotThisTick = player.packetStateData.lastSlotSelected;
                        needFlag = true;
                    }
                } else {
                    reward();
                    // Decays gradually instead of hard-resetting so 1-on/1-off alternating NoSlow still accumulates
                    altBuffer = Math.max(0.0, altBuffer - 0.35);
                }
            }

            // 2. Vulcan/Matrix Sprint-While-Using NoSlow (MC-152728 & Ice/Slime/KB/Spear safe: requires full sprint speed > 0.22)
            if (checkSprintNoSlow && !isBedrockPlayer()
                    && !skipSlotChangeTick
                    && player.gamemode != GameMode.CREATIVE && player.gamemode != GameMode.SPECTATOR
                    && player.isSprinting
                    && !player.wasTouchingWater && !player.isSwimming
                    && !player.uncertaintyHandler.isSteppingOnIce
                    && !player.uncertaintyHandler.isSteppingOnSlime
                    && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(5)
                    && player.firstBreadKB == null && player.likelyKB == null
                    && player.firstBreadExplosion == null && player.likelyExplosions == null
                    && horizSpeed > 0.22 * speedMult) {
                sprintUseTicks++;
                if (sprintUseTicks >= 4) {
                    sprintUseTicks = 2;
                    if (flagWithSetback(String.format("sprint-use(spd=%.3f)", horizSpeed))) {
                        resetActiveItemIfConfigured();
                    }
                }
            } else {
                sprintUseTicks = Math.max(0, sprintUseTicks - 1);
            }
        } else {
            sprintUseTicks = 0;
            // Gradual decay catches re-click/blink NoSlow toggling every 1-2 ticks
            altBuffer = Math.max(0.0, altBuffer - 0.15);
        }

        // 3. Fix Grim Issue #3039 + Vulcan/Matrix/Intave Cobweb NoSlow
        if (checkCobwebNoSlow && !isBedrockPlayer()
                && player.gamemode != GameMode.CREATIVE && player.gamemode != GameMode.SPECTATOR
                && !player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(10)
                && !player.uncertaintyHandler.lastVehicleSwitch.hasOccurredSince(5)
                && player.firstBreadKB == null && player.likelyKB == null
                && player.firstBreadExplosion == null && player.likelyExplosions == null
                && !isSpear(player.inventory.getHeldItem())
                && !isSpearDashMacroExempt(500L)) {
            boolean inWebNow = player.compensatedWorld.getBlockType(player.x, player.y + 0.1, player.z) == StateTypes.COBWEB;
            boolean inWebLast = player.compensatedWorld.getBlockType(player.lastX, player.lastY + 0.1, player.lastZ) == StateTypes.COBWEB;
            if (inWebNow && inWebLast && horizSpeed > 0.16 * speedMult) {
                cobwebBuffer += 1.0;
                if (cobwebBuffer >= 4.0) {
                    cobwebBuffer = 2.0;
                    flagWithSetback(String.format("cobweb(spd=%.3f)", horizSpeed));
                }
            } else {
                cobwebBuffer = Math.max(0.0, cobwebBuffer - 0.5);
            }
        } else {
            cobwebBuffer = Math.max(0.0, cobwebBuffer - 0.5);
        }

        flaggedMainHandSlotLastTick = flaggedMainHandSlotThisTick;
        bestOffset = 1;
        receivedOffset = false;
        didSlotChangeLastTick = false;
    }

    public void handlePredictionAnalysis(double offset) {
        bestOffset = Math.min(bestOffset, offset);
        receivedOffset = true;
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        offsetToFlag = config.getDoubleElse(getConfigName() + ".threshold", 0.001);
        checkAlternatingBypass = config.getBooleanElse(getConfigName() + ".check-alternating-bypass", true);
        checkSprintNoSlow = config.getBooleanElse(getConfigName() + ".check-sprint-noslow", true);
        checkCobwebNoSlow = config.getBooleanElse(getConfigName() + ".check-cobweb-noslow", true);
        resetItemOnFlag = config.getBooleanElse(getConfigName() + ".reset-item-on-flag", true);
    }
}
