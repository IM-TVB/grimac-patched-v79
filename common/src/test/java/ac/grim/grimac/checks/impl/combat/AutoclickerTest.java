package ac.grim.grimac.checks.impl.combat;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.api.event.events.FlagEvent;
import ac.grim.grimac.api.plugin.GrimPlugin;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.manager.config.BaseConfigManager;
import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.world.Location;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAnimation;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAttack;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AutoclickerTest {
    private PacketEventsAPI<?> previousApi;
    private Object previousConfig;
    private FlagEvent.Channel flagChannel;
    private FlagEvent.SupplierHandler flagHandler;
    private List<String> flags;
    private GrimPlayer player;
    private Autoclicker check;

    @BeforeEach
    void setUp() throws ReflectiveOperationException {
        previousApi = PacketEvents.getAPI();
        Field configField = BaseConfigManager.class.getDeclaredField("config");
        configField.setAccessible(true);
        previousConfig = configField.get(GrimAPI.INSTANCE.getConfigManager());
        // Return each get*Else(default) method's fallback value so check defaults apply
        configField.set(GrimAPI.INSTANCE.getConfigManager(), mock(ConfigManager.class, inv -> inv.getArgument(1)));
        PacketEventsAPI<?> api = mock(PacketEventsAPI.class, RETURNS_DEEP_STUBS);
        when(api.getServerManager().getVersion()).thenReturn(ServerVersion.V_26_3);
        PacketEvents.setAPI(api);

        flags = new ArrayList<>();
        Field channelField = Check.class.getDeclaredField("FLAG_CHANNEL");
        channelField.setAccessible(true);
        flagChannel = (FlagEvent.Channel) channelField.get(null);
        flagHandler = (user, check, verbose, cancelled) -> {
            flags.add(verbose.get());
            return true; // consume flag before punishment hooks
        };
        flagChannel.onFlagSupplier(mock(GrimPlugin.class), flagHandler);

        player = mock(GrimPlayer.class);
        when(player.getClientVersion()).thenReturn(ClientVersion.V_1_21_4);
        when(player.supportsEndTick()).thenReturn(false);
        check = new Autoclicker(player);
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        Field clockField = Autoclicker.class.getDeclaredField("timeSource");
        clockField.setAccessible(true);
        clockField.set(check, (LongSupplier) () -> clock.addAndGet(50_000_000L));
    }

    @AfterEach
    void tearDown() throws ReflectiveOperationException {
        flagChannel.unsubscribe(flagHandler);
        PacketEvents.setAPI(previousApi);
        Field configField = BaseConfigManager.class.getDeclaredField("config");
        configField.setAccessible(true);
        configField.set(GrimAPI.INSTANCE.getConfigManager(), previousConfig);
    }

    private void receive(PacketTypeCommon type, PacketWrapper<?> wrapper) {
        PacketReceiveEvent event = mock(PacketReceiveEvent.class);
        when(event.getUser()).thenReturn(mock(User.class));
        when(event.getServerVersion()).thenReturn(ServerVersion.V_26_3);
        when(event.getPacketType()).thenReturn(type);
        when(event.getLastUsedWrapper()).thenCallRealMethod();
        doCallRealMethod().when(event).setLastUsedWrapper(any());
        event.setLastUsedWrapper(wrapper);
        check.onPacketReceive(event);
    }

    private void tick() {
        receive(PacketType.Play.Client.PLAYER_FLYING,
                new WrapperPlayClientPlayerFlying(true, true, false, new Location(0, 64, 0, 0, 0)));
    }

    private void attack() {
        receive(PacketType.Play.Client.ATTACK, new WrapperPlayClientAttack(1));
    }

    @Test
    void catchesPacketOnlyAuraWithoutArmSwings() {
        // A packet-only KillAura can omit ANIMATION/PUNCH entirely and click 1 attack/tick
        // with zero jitter (20 CPS), which never tripped swing-based CPS or the burst check.
        for (int i = 0; i < 55; i++) {
            tick();
            attack();
        }
        assertTrue(flags.stream().anyMatch(f -> f.startsWith("attack-constant-delay")),
                "Expected robotic attack-only consistency flag, got: " + flags);
    }

    @Test
    void catchesPacketOnlyMultiAttackHighCps() {
        // 3 attacks/tick stays below the 4-attack same-tick burst threshold but is 60 CPS.
        for (int i = 0; i < 35; i++) {
            tick();
            attack();
            attack();
            attack();
        }
        assertTrue(flags.stream().anyMatch(f -> f.startsWith("attack-high-cps")
                || f.startsWith("attack-constant-delay") || f.startsWith("click-burst")),
                "Expected attack-only high CPS flag, got: " + flags);
    }

    @Test
    void doesNotFlagHumanLikeAttackTiming() {
        // 1 attack/tick with occasional skipped ticks: ~18 CPS with natural interval variance.
        for (int i = 0; i < 120; i++) {
            tick();
            if (i % 7 != 3 && i % 11 != 5) {
                attack();
            }
        }
        assertTrue(flags.isEmpty(), "Unexpected flags for human-like clicking: " + flags);
    }

    @Test
    void doesNotFlagLegit10CpsWithArmSwings() {
        // A steady 10 CPS player clicking with normal arm swings produces exact 2-tick deltas (stdDev = 0)
        // due to 20 TPS tick quantization and must never be false-flagged.
        for (int i = 0; i < 120; i++) {
            tick();
            if (i % 2 == 0) {
                attack();
                receive(PacketType.Play.Client.ANIMATION, new WrapperPlayClientAnimation(InteractionHand.MAIN_HAND));
            }
        }
        assertTrue(flags.isEmpty(), "Unexpected flags for legit 10 CPS with swings: " + flags);
    }

    @Test
    void catchesOffTickExternalAutoclicker() throws ReflectiveOperationException {
        // An external 12 CPS (83ms) macro sending fake arm swings stays below 22 CPS and alternates
        // 1-2 tick deltas, but its wall-clock cadence sits strictly off the 50ms vanilla tick grid.
        AtomicLong wallClock = new AtomicLong(1_000_000_000L);
        Field clockField = Autoclicker.class.getDeclaredField("timeSource");
        clockField.setAccessible(true);
        clockField.set(check, (LongSupplier) wallClock::get);

        long nextTickNs = wallClock.get() + 50_000_000L;
        for (int i = 0; i < 45; i++) {
            wallClock.addAndGet(83_000_000L);
            while (wallClock.get() >= nextTickNs) {
                tick();
                nextTickNs += 50_000_000L;
            }
            attack();
            receive(PacketType.Play.Client.ANIMATION, new WrapperPlayClientAnimation(InteractionHand.MAIN_HAND));
        }
        assertTrue(flags.stream().anyMatch(f -> f.startsWith("attack-offtick-macro")),
                "Expected off-tick external autoclicker flag, got: " + flags);
    }
}
