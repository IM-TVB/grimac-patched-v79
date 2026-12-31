package ac.grim.grimac.checks.impl.combat;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.api.event.events.FlagEvent;
import ac.grim.grimac.api.plugin.GrimPlugin;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.manager.CheckManager;
import ac.grim.grimac.manager.config.BaseConfigManager;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.predictionengine.UncertaintyHandler;
import ac.grim.grimac.utils.data.LastInstance;
import ac.grim.grimac.utils.latency.CompensatedInventory;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.manager.server.ServerManager;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.world.Location;
import com.github.retrooper.packetevents.settings.PacketEventsSettings;
import com.github.retrooper.packetevents.util.LogManager;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientCloseWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import io.github.retrooper.packetevents.impl.netty.NettyManagerImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AutoTotemTest {
    private PacketEventsAPI<?> previousApi;
    private Object previousConfig;
    private FlagEvent.Channel flagChannel;
    private FlagEvent.SupplierHandler flagHandler;
    private List<String> flags;
    private GrimPlayer player;
    private AutoTotem check;
    private AtomicLong clock;

    @BeforeEach
    void setUp() throws ReflectiveOperationException {
        previousApi = PacketEvents.getAPI();
        Field configField = BaseConfigManager.class.getDeclaredField("config");
        configField.setAccessible(true);
        previousConfig = configField.get(GrimAPI.INSTANCE.getConfigManager());
        configField.set(GrimAPI.INSTANCE.getConfigManager(), mock(ConfigManager.class, inv -> inv.getArgument(1)));
        PacketEventsAPI<?> api = mock(PacketEventsAPI.class, RETURNS_DEEP_STUBS);
        ServerManager server = mock(ServerManager.class);
        when(api.getNettyManager()).thenReturn(new NettyManagerImpl());
        when(api.getServerManager()).thenReturn(server);
        when(api.getSettings()).thenReturn(new PacketEventsSettings());
        when(api.getLogManager()).thenReturn(mock(LogManager.class));
        when(server.getVersion()).thenReturn(ServerVersion.V_26_3);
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

        player = mock(GrimPlayer.class);
        when(player.getClientVersion()).thenReturn(ClientVersion.V_1_21_4);
        when(player.supportsEndTick()).thenReturn(false);

        CompensatedInventory inventory = mock(CompensatedInventory.class);
        ItemStack totem = ItemStack.builder().type(ItemTypes.TOTEM_OF_UNDYING).amount(1).build();
        when(inventory.getOffHand()).thenReturn(totem);
        setField(player, "inventory", inventory);
        setField(player, "checkManager", mock(CheckManager.class));

        UncertaintyHandler uncertainty = mock(UncertaintyHandler.class);
        Field teleportField = UncertaintyHandler.class.getDeclaredField("lastTeleportTicks");
        teleportField.setAccessible(true);
        teleportField.set(uncertainty, mock(LastInstance.class));
        setField(player, "uncertaintyHandler", uncertainty);

        clock = new AtomicLong(1_000_000_000L);
        check = new AutoTotem(player);
        Field clockField = AutoTotem.class.getDeclaredField("timeSource");
        clockField.setAccessible(true);
        clockField.set(check, (LongSupplier) clock::get);
    }

    @AfterEach
    void tearDown() throws ReflectiveOperationException {
        flagChannel.unsubscribe(flagHandler);
        PacketEvents.setAPI(previousApi);
        Field configField = BaseConfigManager.class.getDeclaredField("config");
        configField.setAccessible(true);
        configField.set(GrimAPI.INSTANCE.getConfigManager(), previousConfig);
    }

    private static void setField(Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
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

    private void flying() {
        receive(PacketType.Play.Client.PLAYER_FLYING,
                new WrapperPlayClientPlayerFlying(true, false, true, new Location(0, 64, 0, 0, 0)));
    }

    private void clickOffhand() {
        receive(PacketType.Play.Client.CLICK_WINDOW, new WrapperPlayClientClickWindow(
                0, 0, 45, 0,
                WrapperPlayClientClickWindow.WindowClickType.PICKUP,
                Map.of(), Optional.empty()));
    }

    private void closeWindow() {
        receive(PacketType.Play.Client.CLOSE_WINDOW, new WrapperPlayClientCloseWindow(0));
    }

    @Test
    void catchesInstantGuiFlashCloseAutoTotem() {
        // Clicking slot 45 and immediately closing the inventory (<15ms, same tick) twice catches
        // AutoTotem scripts regardless of how high the post-pop delay slider is set.
        for (int i = 0; i < 2; i++) {
            flying();
            clock.addAndGet(5_000_000L);
            clickOffhand();
            clock.addAndGet(5_000_000L);
            closeWindow();
            clock.addAndGet(40_000_000L);
        }
        assertTrue(flags.stream().anyMatch(f -> f.startsWith("gui-flash-close")),
                "Expected gui-flash-close flag, got: " + flags);
    }

    @Test
    void catchesDelayedConsistentRefillSlider() throws ReflectiveOperationException {
        // 5 consecutive totem refills at 350ms (above the old 240ms ceiling) with 0ms spread.
        Field popField = AutoTotem.class.getDeclaredField("lastPopReceivedNanos");
        popField.setAccessible(true);
        Field awaitField = AutoTotem.class.getDeclaredField("awaitingRefill");
        awaitField.setAccessible(true);

        for (int i = 0; i < 5; i++) {
            flying();
            popField.setLong(check, clock.get());
            awaitField.setBoolean(check, true);
            clock.addAndGet(350_000_000L);
            clickOffhand();
            clock.addAndGet(100_000_000L);
        }
        assertTrue(flags.stream().anyMatch(f -> f.startsWith("consistent-slow-refill")),
                "Expected consistent-slow-refill flag, got: " + flags);
    }
}
