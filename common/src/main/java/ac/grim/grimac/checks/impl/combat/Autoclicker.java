package ac.grim.grimac.checks.impl.combat;

import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import org.jetbrains.annotations.NotNull;

import java.util.function.LongSupplier;

@CheckData(name = "Autoclicker", stableKey = "grim.combat.autoclicker", description = "Clicked faster or more consistently than humanly possible")
public class Autoclicker extends Check implements PacketReceiveListener {

    private static final int SAMPLE_SIZE = 20;
    private LongSupplier timeSource = System::nanoTime; // Injectable clock for deterministic tests

    private boolean enabled;
    private int maxCps;
    private boolean checkConsistency;
    private boolean checkBurst;

    // Tick and digging tracking (exempts block mining/insta-breaking, immune to START_DIGGING disablers)
    private long tickCounter = 0;
    private long lastFlyingNanos = 0;
    private long ignoreBurstUntilNanos = 0;
    private long lastTickEndNanos = 0;
    private long tickEndWindowStartNanos = 0;
    private int tickEndsInWindow = 0;
    private long lastDigTick = -100;
    private long lastAttackTick = -100;
    private boolean isDigging = false;

    // 20-client-tick rolling CPS ring buffer (100% server-spike & TCP-batching proof!)
    private final int[] swingsPerTickRing = new int[20];
    private int ringIdx = 0;
    private int swingsThisTick = 0;
    private int swingsIn20Ticks = 0;
    private double cpsBuffer = 0;
    private long lastCpsFlagTick = -100;

    // Inter-click tick-interval sample buffer for robotic consistency detection (Vulcan/Matrix style)
    private final int[] intervalSamples = new int[SAMPLE_SIZE];
    private int sampleIndex = 0;
    private int sampleCount = 0;
    private long lastSwingTick = -100;
    private double consistencyBuffer = 0;

    // Same-tick click burst tracking
    private int attacksThisTick = 0;
    private double burstBuffer = 0;

    // Attack-only CPS & interval tracking. Packet-only KillAura clients can omit ANIMATION/PUNCH
    // entirely and send up to (burstMin - 1) attacks per tick without tripping swing-based CPS.
    private final int[] attacksPerTickRing = new int[20];
    private int attackRingIdx = 0;
    private int attacksIn20Ticks = 0;
    private double attackCpsBuffer = 0;
    private long lastAttackCpsFlagTick = -100;
    private final int[] attackIntervalSamples = new int[SAMPLE_SIZE];
    private int attackSampleIndex = 0;
    private int attackSampleCount = 0;
    private long lastAttackIntervalTick = -100;
    private long lastSwingForAttackTick = -100;
    private double attackConsistencyBuffer = 0;

    // Off-tick external autoclicker / KillAura detector (catches 6.25-18 CPS macros with fake arm swings
    // whose wall-clock intervals sit strictly off the 50ms vanilla client tick grid with near-zero jitter)
    private final long[] attackIntervalMs = new long[SAMPLE_SIZE];
    private int attackMsIndex = 0;
    private int attackMsCount = 0;
    private long lastAttackWallNanos = 0;
    private double offTickMacroBuffer = 0;

    public Autoclicker(GrimPlayer player) {
        super(player);
    }


    @Override
    public void onPacketReceive(final PacketReceiveEvent event) {
        if (!enabled || player.disableGrim) return;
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
                int slot = ringIdx % 20;
                swingsIn20Ticks -= swingsPerTickRing[slot];
                swingsPerTickRing[slot] = swingsThisTick;
                swingsIn20Ticks += swingsThisTick;
                ringIdx++;
                swingsThisTick = 0;
                rollAttackWindow();
                tickCounter++;
                attacksThisTick = 0;
                if (isDigging && (tickCounter - lastDigTick) > 60) {
                    isDigging = false;
                }
            }
            return;
        }

        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            long now = timeSource.getAsLong();
            if (lastFlyingNanos != 0 && (now - lastFlyingNanos) > 250_000_000L) {
                ignoreBurstUntilNanos = now + 150_000_000L;
                attacksThisTick = 0;
                swingsThisTick = 0;
                lastSwingTick = -100;
                lastSwingForAttackTick = -100;
                lastAttackIntervalTick = -100;
                sampleIndex = 0;
                sampleCount = 0;
                consistencyBuffer = 0;
                attackSampleIndex = 0;
                attackSampleCount = 0;
                attackConsistencyBuffer = 0;
                attackMsIndex = 0;
                attackMsCount = 0;
                lastAttackWallNanos = 0;
                offTickMacroBuffer = 0;
            }
            lastFlyingNanos = now;

            // On 1.21.2+ clients the tick is already advanced by validated CLIENT_TICK_END; counting flying
            // packets as well would advance tickCounter and the CPS window twice per tick.
            if (!player.supportsEndTick()) {
                // Roll 20-client-tick CPS window
                int slot = ringIdx % 20;
                swingsIn20Ticks -= swingsPerTickRing[slot];
                swingsPerTickRing[slot] = swingsThisTick;
                swingsIn20Ticks += swingsThisTick;
                ringIdx++;
                swingsThisTick = 0;
                rollAttackWindow();

                tickCounter++;
                attacksThisTick = 0;

                // Auto-expire isDigging after 60 ticks so a client sending START_DIGGING without FINISH/CANCEL cannot disable Autoclicker
                if (isDigging && (tickCounter - lastDigTick) > 60) {
                    isDigging = false;
                }
            }
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.PLAYER_DIGGING) {
            DiggingAction action = new WrapperPlayClientPlayerDigging(event).getAction();
            if (action == DiggingAction.START_DIGGING) {
                isDigging = true;
                lastDigTick = tickCounter;
            } else if (action == DiggingAction.FINISHED_DIGGING || action == DiggingAction.CANCELLED_DIGGING) {
                isDigging = false;
                lastDigTick = tickCounter;
            }
            return;
        }

        boolean isAttack = event.getPacketType() == PacketType.Play.Client.ATTACK;
        if (!isAttack && event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            WrapperPlayClientInteractEntity interact = new WrapperPlayClientInteractEntity(event);
            isAttack = interact.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK;
        }

        if (isAttack && !event.isCancelled()) {
            // Attacking an entity immediately clears any spoofed digging state
            isDigging = false;
            lastAttackTick = tickCounter;
            attacksThisTick++;

            if (isSpearDashMacroExempt(500L)) {
                return;
            }

            // 1. Impossible same-tick multi-attack burst (4+ attacks in 1 client tick, lag-flush safe)
            long now = timeSource.getAsLong();
            int burstMin = isBedrockPlayer() ? 5 : 4;
            if (checkBurst && attacksThisTick >= burstMin && now >= ignoreBurstUntilNanos) {
                burstBuffer += 1.0;
                if (burstBuffer >= 2.0) {
                    burstBuffer = 1.0;
                    if (flagAndSuppress("click-burst(hits=" + attacksThisTick + "/tick)") && shouldModifyPackets()) {
                        event.setCancelled(true);
                        player.onPacketCancel();
                    }
                }
            } else if (attacksThisTick == 1) {
                burstBuffer = Math.max(0, burstBuffer - 0.25);
            }

            if (now >= ignoreBurstUntilNanos) {
                checkAttackHighCps();
                if (checkConsistency && !isBedrockPlayer()) {
                    checkAttackConsistency();
                    checkAttackWallClockMacro(now);
                }
            }
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.ANIMATION
                || event.getPacketType() == PacketType.Play.Client.PUNCH) {
            lastSwingForAttackTick = tickCounter;
            if (isSpearDashMacroExempt(500L)) {
                lastSwingTick = -100;
                return;
            }
            // Never skip swings that belong to a live attack (blocks START_DIGGING disabler)
            boolean recentAttack = (tickCounter - lastAttackTick) <= 1;
            if (!recentAttack && (isDigging || (tickCounter - lastDigTick) <= 4)) {
                return;
            }
            // Only enforce autoclicker during active combat (attacked within last 1.5s)
            if ((tickCounter - lastAttackTick) > 30) {
                return;
            }

            if (timeSource.getAsLong() < ignoreBurstUntilNanos) {
                lastSwingTick = -100;
                return;
            }
            swingsThisTick++;
            checkHighCps();
            if (checkConsistency && !isBedrockPlayer()) {
                checkClickConsistency();
            }
        }
    }

    private void checkHighCps() {
        if (maxCps <= 0) return;
        int cps = swingsIn20Ticks + swingsThisTick;
        int effectiveMaxCps = isBedrockPlayer() ? (maxCps + 10) : maxCps;
        if (cps > effectiveMaxCps) {
            // Rate-limit CPS checks to once per 10 client ticks (500ms client time)
            if ((tickCounter - lastCpsFlagTick) >= 10) {
                lastCpsFlagTick = tickCounter;
                cpsBuffer += 1.0;
                if (cpsBuffer >= 2.0) {
                    cpsBuffer = 1.0;
                    flagAndSuppress("high-cps(cps=" + cps + ")");
                }
            }
        } else {
            cpsBuffer = Math.max(0, cpsBuffer - 0.1);
        }
    }

    private void checkClickConsistency() {
        if (lastSwingTick >= 0) {
            long delta = tickCounter - lastSwingTick;
            // Ignore pauses (>10 ticks) and 0-tick lag coalescing bursts
            if (delta >= 1 && delta <= 10) {
                intervalSamples[sampleIndex] = (int) delta;
                sampleIndex = (sampleIndex + 1) % SAMPLE_SIZE;
                if (sampleCount < SAMPLE_SIZE) {
                    sampleCount++;
                }

                if (sampleCount == SAMPLE_SIZE && sampleIndex == 0) {
                    double sum = 0;
                    for (int s : intervalSamples) sum += s;
                    double mean = sum / SAMPLE_SIZE;

                    double varSum = 0;
                    for (int s : intervalSamples) {
                        double d = s - mean;
                        varSum += d * d;
                    }
                    double stdDev = Math.sqrt(varSum / SAMPLE_SIZE);

                    // Fast clicking with robotic zero-variance (mean <= 1.6t = >=12.5 CPS over 40 clicks)
                    // Avoid flagging legitimate 6.7 CPS (3t) or 10 CPS (2t) players quantized by 20 TPS ticks
                    if (mean <= 1.6 && stdDev < 0.08) {
                        consistencyBuffer += 1.5;
                        if (consistencyBuffer >= 3.0) {
                            consistencyBuffer = 1.5;
                            flagAndSuppress(String.format("constant-delay(avg=%.2ft, std=%.3f)", mean, stdDev));
                        }
                    } else if (mean <= 1.8 && stdDev < 0.15) {
                        consistencyBuffer += 1.0;
                        if (consistencyBuffer >= 3.0) {
                            consistencyBuffer = 1.5;
                            flagAndSuppress(String.format("low-variance(avg=%.2ft, std=%.3f)", mean, stdDev));
                        }
                    } else {
                        consistencyBuffer = Math.max(0, consistencyBuffer - 0.5);
                    }
                }
            } else if (delta > 10) {
                sampleIndex = 0;
                sampleCount = 0;
            }
        }
        lastSwingTick = tickCounter;
    }

    private void rollAttackWindow() {
        int slot = attackRingIdx % 20;
        attacksIn20Ticks -= attacksPerTickRing[slot];
        attacksPerTickRing[slot] = attacksThisTick;
        attacksIn20Ticks += attacksThisTick;
        attackRingIdx++;
    }

    private void checkAttackHighCps() {
        if (maxCps <= 0) return;
        int cps = attacksIn20Ticks + attacksThisTick;
        int effectiveMaxCps = isBedrockPlayer() ? (maxCps + 10) : maxCps;
        if (cps > effectiveMaxCps) {
            if ((tickCounter - lastAttackCpsFlagTick) >= 10) {
                lastAttackCpsFlagTick = tickCounter;
                attackCpsBuffer += 1.0;
                if (attackCpsBuffer >= 2.0) {
                    attackCpsBuffer = 1.0;
                    flagAndSuppress("attack-high-cps(cps=" + cps + ")");
                }
            }
        } else {
            attackCpsBuffer = Math.max(0, attackCpsBuffer - 0.1);
        }
    }

    private void checkAttackConsistency() {
        if (lastAttackIntervalTick >= 0) {
            long delta = tickCounter - lastAttackIntervalTick;
            if (delta >= 1 && delta <= 10) {
                attackIntervalSamples[attackSampleIndex] = (int) delta;
                attackSampleIndex = (attackSampleIndex + 1) % SAMPLE_SIZE;
                if (attackSampleCount < SAMPLE_SIZE) {
                    attackSampleCount++;
                }

                if (attackSampleCount == SAMPLE_SIZE && attackSampleIndex == 0) {
                    double sum = 0;
                    for (int s : attackIntervalSamples) sum += s;
                    double mean = sum / SAMPLE_SIZE;

                    double varSum = 0;
                    for (int s : attackIntervalSamples) {
                        double d = s - mean;
                        varSum += d * d;
                    }
                    double stdDev = Math.sqrt(varSum / SAMPLE_SIZE);

                    // Keep strict thresholds for swingless (packet-only) attacks; use tick-quantization-safe
                    // thresholds when normal arm swings accompany the attacks so legit 6.7-10 CPS players never false.
                    boolean hasRecentSwing = (tickCounter - lastSwingForAttackTick) <= 2;
                    double constantMaxMean = hasRecentSwing ? 1.6 : 3.5;
                    double lowVarMaxMean = hasRecentSwing ? 1.8 : 2.5;
                    double lowVarMaxStd = hasRecentSwing ? 0.15 : 0.25;

                    if (mean <= constantMaxMean && stdDev < 0.08) {
                        attackConsistencyBuffer += 1.5;
                        if (attackConsistencyBuffer >= 3.0) {
                            attackConsistencyBuffer = 1.5;
                            flagAndSuppress(String.format("attack-constant-delay(avg=%.2ft, std=%.3f)", mean, stdDev));
                        }
                    } else if (mean <= lowVarMaxMean && stdDev < lowVarMaxStd) {
                        attackConsistencyBuffer += 1.0;
                        if (attackConsistencyBuffer >= 3.0) {
                            attackConsistencyBuffer = 1.5;
                            flagAndSuppress(String.format("attack-low-variance(avg=%.2ft, std=%.3f)", mean, stdDev));
                        }
                    } else {
                        attackConsistencyBuffer = Math.max(0, attackConsistencyBuffer - 0.5);
                    }
                }
            } else if (delta > 10) {
                attackSampleIndex = 0;
                attackSampleCount = 0;
            }
        }
        lastAttackIntervalTick = tickCounter;
    }

    /**
     * Catches external/packet-thread autoclickers and KillAuras (e.g. 12 CPS = 83ms) that evade
     * tick-based checks by alternating 1-2 tick deltas and sending fake ANIMATION swings.
     * Only evaluates averages strictly off the 50ms vanilla tick grid so legitimate clients cannot false.
     */
    private void checkAttackWallClockMacro(long now) {
        if (lastAttackWallNanos != 0) {
            long deltaMs = (now - lastAttackWallNanos) / 1_000_000L;
            if (deltaMs >= 35L && deltaMs <= 200L) {
                attackIntervalMs[attackMsIndex] = deltaMs;
                attackMsIndex = (attackMsIndex + 1) % SAMPLE_SIZE;
                if (attackMsCount < SAMPLE_SIZE) {
                    attackMsCount++;
                }

                if (attackMsCount == SAMPLE_SIZE && attackMsIndex == 0) {
                    double sum = 0;
                    for (long s : attackIntervalMs) sum += s;
                    double avg = sum / SAMPLE_SIZE;

                    double varSum = 0;
                    for (long s : attackIntervalMs) {
                        double d = s - avg;
                        varSum += d * d;
                    }
                    double stdDev = Math.sqrt(varSum / SAMPLE_SIZE);

                    boolean offTickGrid = Math.abs((avg % 50.0) - 25.0) < 15.0;
                    if (avg >= 55.0 && avg <= 160.0 && offTickGrid && stdDev < 4.5) {
                        offTickMacroBuffer += 1.0;
                        if (offTickMacroBuffer >= 2.0) {
                            offTickMacroBuffer = 1.0;
                            flagAndSuppress(String.format("attack-offtick-macro(avg=%.1fms, std=%.2f)", avg, stdDev));
                        }
                    } else {
                        offTickMacroBuffer = Math.max(0, offTickMacroBuffer - 0.5);
                    }
                }
            } else if (deltaMs > 300L) {
                attackMsIndex = 0;
                attackMsCount = 0;
            }
        }
        lastAttackWallNanos = now;
    }

    private boolean flagAndSuppress(String verbose) {
        if (flag(verbose)) {
            KillAura killAura = player.checkManager.get(KillAura.class);
            if (killAura != null) killAura.triggerDamageSuppression();
            return true;
        }
        return false;
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        this.enabled = config.getBooleanElse("Autoclicker.enabled", true);
        this.maxCps = config.getIntElse("Autoclicker.max-cps", 22);
        this.checkConsistency = config.getBooleanElse("Autoclicker.check-consistency", true);
        this.checkBurst = config.getBooleanElse("Autoclicker.check-burst", true);
    }
}
