package ac.grim.grimac.checks.impl.breaking;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.api.event.events.FlagEvent;
import ac.grim.grimac.api.plugin.GrimPlugin;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.manager.config.BaseConfigManager;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.predictionengine.UncertaintyHandler;
import ac.grim.grimac.utils.data.LastInstance;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.Location;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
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

class AutoMineTest {
    private PacketEventsAPI<?> previousApi;
    private Object previousConfig;
    private FlagEvent.Channel flagChannel;
    private FlagEvent.SupplierHandler flagHandler;
    private List<String> flags;
    private PacketReceiveEvent event;

    @BeforeEach
    void setUp() throws ReflectiveOperationException {
        previousApi = PacketEvents.getAPI();
        Field configField = BaseConfigManager.class.getDeclaredField("config");
        configField.setAccessible(true);
        previousConfig = configField.get(GrimAPI.INSTANCE.getConfigManager());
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
            return true;
        };
        flagChannel.onFlagSupplier(mock(GrimPlugin.class), flagHandler);

        GrimPlayer player = mock(GrimPlayer.class);
        when(player.getClientVersion()).thenReturn(ClientVersion.V_1_21_4);
        when(player.supportsEndTick()).thenReturn(false);
        UncertaintyHandler uncertainty = mock(UncertaintyHandler.class);
        LastInstance lastTeleport = mock(LastInstance.class);
        Field teleportField = UncertaintyHandler.class.getDeclaredField("lastTeleportTicks");
        teleportField.setAccessible(true);
        teleportField.set(uncertainty, lastTeleport);
        Field field = GrimPlayer.class.getDeclaredField("uncertaintyHandler");
        field.setAccessible(true);
        field.set(player, uncertainty);

        event = mock(PacketReceiveEvent.class);
        when(event.getUser()).thenReturn(mock(User.class));
        when(event.getServerVersion()).thenReturn(ServerVersion.V_26_3);
        when(event.getLastUsedWrapper()).thenCallRealMethod();
        doCallRealMethod().when(event).setLastUsedWrapper(any());

        check = new AutoMine(player);
    }

    @AfterEach
    void tearDown() throws ReflectiveOperationException {
        flagChannel.unsubscribe(flagHandler);
        PacketEvents.setAPI(previousApi);
        Field configField = BaseConfigManager.class.getDeclaredField("config");
        configField.setAccessible(true);
        configField.set(GrimAPI.INSTANCE.getConfigManager(), previousConfig);
    }

    private AutoMine check;

    private void receive(PacketWrapper<?> wrapper) {
        event.setLastUsedWrapper(wrapper);
        check.onPacketReceive(event);
    }

    @Test
    void catchesNukerBurstSpreadAcrossTickBoundary() throws ReflectiveOperationException {
        // 4 distinct START_DIGGING packets within 25ms, split 2 before and 2 after the
        // tick's movement packet. Per-tick resets used to erase the wall-clock burst window.
        // Prebuild all wrappers first so Mockito stub setup cannot eat the 25ms window.
        WrapperPlayClientPlayerDigging dig1 = new WrapperPlayClientPlayerDigging(DiggingAction.START_DIGGING, new Vector3i(1, 64, 1), BlockFace.UP, 0);
        WrapperPlayClientPlayerDigging dig2 = new WrapperPlayClientPlayerDigging(DiggingAction.START_DIGGING, new Vector3i(2, 64, 2), BlockFace.UP, 0);
        WrapperPlayClientPlayerDigging dig3 = new WrapperPlayClientPlayerDigging(DiggingAction.START_DIGGING, new Vector3i(3, 64, 3), BlockFace.UP, 0);
        WrapperPlayClientPlayerDigging dig4 = new WrapperPlayClientPlayerDigging(DiggingAction.START_DIGGING, new Vector3i(4, 64, 4), BlockFace.UP, 0);
        WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(true, false, true, new Location(0, 64, 0, 0, 0));

        when(event.getPacketType()).thenReturn(
                PacketType.Play.Client.PLAYER_DIGGING,
                PacketType.Play.Client.PLAYER_DIGGING,
                PacketType.Play.Client.PLAYER_DIGGING,
                PacketType.Play.Client.PLAYER_FLYING,
                PacketType.Play.Client.PLAYER_DIGGING,
                PacketType.Play.Client.PLAYER_DIGGING);

        // Deterministic 1ms-per-call clock so the 25ms wall-clock burst window is not
        // distorted by Mockito/JVM overhead on slow CI runners.
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        Field clockField = AutoMine.class.getDeclaredField("timeSource");
        clockField.setAccessible(true);
        clockField.set(check, (LongSupplier) () -> clock.addAndGet(1_000_000L));

        receive(dig1);
        receive(dig2);
        receive(flying);
        receive(dig3);
        receive(dig4);

        assertTrue(flags.stream().anyMatch(f -> f.startsWith("nuker-burst")),
                "Expected Nuker burst flag across tick boundary, got: " + flags);
    }
}
