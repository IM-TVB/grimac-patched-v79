package ac.grim.grimac.checks.impl.timer;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import org.jetbrains.annotations.NotNull;

// This works around 1.3 timer, to prevent too high abuse - maybe there's a better solution?
@CheckData(name = "TimerLimit", stableKey = "grim.timer.limit", description = "The player has sent too many packets after high latency", setback = 10)
public class TimerLimit extends Timer {

    // At what ping should we start to limit the balance advantage? (nanos), <= 0 disables check
    private long limitAbuseOverPing;

    public TimerLimit(GrimPlayer player) {
        super(player);
    }

    @Override
    public void doCheck(final PacketReceiveEvent event) {
        // Respect -1 (or <= 0) to actually disable TimerLimit
        if (limitAbuseOverPing <= 0) {
            return;
        }

        // Prevent false flags & setback loops while loading chunks or right after teleports/world changes
        if (player.getSetbackTeleportUtil().insideUnloadedChunk()
                || player.uncertaintyHandler.lastTeleportTicks.hasOccurredSince(20)) {
            timerBalanceRealTime = Math.min(timerBalanceRealTime, System.nanoTime() - clockDrift);
            limitFallBehind();
            return;
        }

        // 1:1 with Timer minus cancelling the packet
        if (timerBalanceRealTime > System.nanoTime()) {
            // If timer check already flagged, don't flag.
            if (!event.isCancelled()) {
                if (flag() && shouldSetback()) {
                    player.getSetbackTeleportUtil().executeNonSimulatingSetback();
                    // Prevent 10-20 chained setbacks in a single lag-recovery burst
                    timerBalanceRealTime = System.nanoTime() - clockDrift;
                    limitFallBehind();
                    return;
                }
            }

            // Reset the violation by 1 movement
            timerBalanceRealTime -= 50e6;
        }

        limitFallBehind();
    }

    @Override
    protected void limitFallBehind() {
        if (limitAbuseOverPing <= 0) {
            return;
        }

        // Limit using transaction ping if over threshold (default 1000ms)
        long playerClock = lastMovementPlayerClock;
        // Read before the stall check, so a stall right after it cannot move the limit forward
        long now = System.nanoTime();
        // A server stall looks like player latency until the player answers a transaction sent after it
        if (now - playerClock > limitAbuseOverPing
                && !GrimAPI.INSTANCE.getServerStall().hasStalledSince(playerClock)) {
            playerClock = now - limitAbuseOverPing;
        }
        timerBalanceRealTime = Math.max(timerBalanceRealTime, playerClock - clockDrift);
    }

    @Override
    public void onReload(@NotNull ConfigManager config) {
        // Inherit TimerA.drift if TimerLimit.drift is not explicitly configured
        double defaultDrift = config.getDoubleElse("TimerA.drift", 120.0);
        clockDrift = (long) (config.getDoubleElse(getConfigName() + ".drift", defaultDrift) * 1e6);

        long configuredPing = config.getLongElse(getConfigName() + ".ping-abuse-limit-threshold", 1000L);
        if (configuredPing <= 0) {
            limitAbuseOverPing = -1;
        } else {
            // Clamp to avoid nanosecond multiplication overflow
            limitAbuseOverPing = Math.min(configuredPing, 600_000L) * 1_000_000L;
        }
    }
}
