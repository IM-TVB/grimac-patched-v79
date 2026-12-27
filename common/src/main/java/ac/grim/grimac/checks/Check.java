package ac.grim.grimac.checks;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.AbstractCheck;
import ac.grim.grimac.api.config.ConfigManager;
import ac.grim.grimac.api.event.events.FlagEvent;
import ac.grim.grimac.api.storage.verbose.Verbose;
import ac.grim.grimac.api.storage.verbose.VerboseBuf;
import ac.grim.grimac.api.storage.verbose.VerboseRenderContext;
import ac.grim.grimac.internal.storage.verbose.VerboseRegistry;
import ac.grim.grimac.checks.impl.combat.KillAura;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.reflection.GeyserUtil;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUseItem;
import lombok.Getter;
import lombok.Setter;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.function.Supplier;

// Class from https://github.com/Tecnio/AntiCheatBase/blob/master/src/main/java/me/tecnio/anticheat/check/Check.java
@Getter
public class Check extends GrimProcessor implements AbstractCheck {
    private static final FlagEvent.Channel FLAG_CHANNEL = GrimAPI.INSTANCE.getEventBus().get(FlagEvent.class);
    private static final ThreadLocal<VerboseBuf> VERBOSE = ThreadLocal.withInitial(VerboseBuf::new);

    // violations
    public double violations;
    private long lastViolationTime;
    private final VerboseBuf verbose = VERBOSE.get();

    // check data
    private final @NotNull String checkName;
    private final @NotNull String configName;
    private final @NotNull String alternativeName;
    private final @NotNull String stableKey;
    private final boolean experimental;
    private final @NotNull String defaultDescription;
    private final double defaultDecay;
    private final double defaultSetbackVL;

    // configurable
    private @NotNull String displayName;
    private @NotNull String description;
    private double decay;
    private double setbackVL;
    @Setter private boolean isEnabled;
    private boolean allowFastExp;
    private boolean allowSpearDashMacro;
    // Lazy-cached Bedrock status (-1 = unknown, 0 = Java, 1 = Bedrock) to avoid per-packet Floodgate/Geyser lookups
    private byte bedrockCache = -1;

    // permissions
    private boolean exemptPermission;
    private boolean noSetbackPermission;
    private boolean noModifyPacketPermission;

    public Check(final @NotNull GrimPlayer player) {
        super(player, false);

        final CheckData checkData = this.getClass().getAnnotation(CheckData.class);
        if (checkData == null) {
            throw new IllegalStateException("Check class must have @CheckData annotation. Consider using GrimProcessor instead.");
        }

        this.checkName = checkData.name();
        this.configName = checkData.configName().equals("DEFAULT")
                ? this.checkName
                : checkData.configName();
        this.defaultDecay = checkData.decay();
        this.defaultSetbackVL = checkData.setback();
        this.alternativeName = checkData.alternativeName();
        this.experimental = checkData.experimental();
        this.description = this.defaultDescription = checkData.description();
        this.stableKey = checkData.stableKey();
        this.displayName = this.checkName;

        reload();
    }

    /**
     * Strictly verifies the EXACT hand referenced by this USE_ITEM or PLAYER_BLOCK_PLACEMENT packet
     * holds an Experience Bottle. Prevents offhand-XP-bottle disablers on Scaffold, FastUse, Post,
     * BadPacketsH/J, and PacketOrder checks.
     */
    public boolean isFastExpPacket(PacketReceiveEvent event) {
        if (!allowFastExp || player.inventory == null) return false;
        if (event.getPacketType() == PacketType.Play.Client.USE_ITEM) {
            InteractionHand hand = new WrapperPlayClientUseItem(event).getHand();
            return hand != null && isExpBottle(player.inventory.getItemInHand(hand));
        }
        if (event.getPacketType() == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            WrapperPlayClientPlayerBlockPlacement place = new WrapperPlayClientPlayerBlockPlacement(event);
            InteractionHand hand = place.getHand();
            return hand != null && isExpBottle(player.inventory.getItemInHand(hand));
        }
        return false;
    }

    private static boolean isExpBottle(ItemStack item) {
        if (item == null || item.getType() == null) return false;
        String key = item.getType().getName().getKey();
        return "experience_bottle".equalsIgnoreCase(key);
    }

    public static boolean isSpearItem(ItemStack item) {
        if (item == null || item.getType() == null) return false;
        // Keep parity with KillAura.isSpear / NoSlow.isSpear: any item with the piercing_weapon
        // component (including datapack/custom spears) causes the vanilla client to send STAB.
        if (item.hasComponent(ComponentTypes.PIERCING_WEAPON)) return true;
        String key = item.getType().getName().getKey();
        return endsWithIgnoreCase(key, "_spear");
    }

    public boolean isHoldingSpear() {
        if (player.inventory == null) return false;
        return isSpearItem(player.inventory.getHeldItem()) || isSpearItem(player.inventory.getOffHand());
    }

    public boolean isRecentSpearDash(long windowMs) {
        long last = player.lastSpearStabNanos;
        return last != 0L && (System.nanoTime() - last) <= windowMs * 1_000_000L;
    }

    public boolean isSpearDashMacroExempt(long windowMs) {
        return allowSpearDashMacro && (isHoldingSpear() || isRecentSpearDash(windowMs));
    }

    public boolean isSpearHotbarSwitch(PacketReceiveEvent event) {
        if (!allowSpearDashMacro || player.inventory == null
                || event.getPacketType() != PacketType.Play.Client.HELD_ITEM_CHANGE) {
            return false;
        }
        int slot = new com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange(event).getSlot();
        if (slot < 0 || slot > 8) return false;
        return isSpearItem(player.inventory.inventory.getHotbar(slot));
    }

    protected final boolean isBedrockPlayer() {
        byte cached = this.bedrockCache;
        if (cached != -1) return cached == 1;
        if (player.user == null || player.user.getUUID() == null) return false;
        boolean bedrock = GeyserUtil.isBedrockPlayer(player.user.getUUID());
        if (bedrock) {
            this.bedrockCache = 1;
        } else if (System.currentTimeMillis() - player.joinTime > 5000L) {
            this.bedrockCache = 0;
        }
        return bedrock;
    }

    protected static double fastHypot(double a, double b) {
        return Math.sqrt(a * a + b * b);
    }

    protected static boolean endsWithIgnoreCase(String str, String suffix) {
        if (str == null) return false;
        int slen = suffix.length();
        return str.length() >= slen && str.regionMatches(true, str.length() - slen, suffix, 0, slen);
    }

    public boolean shouldModifyPackets() {
        return isEnabled
                && !player.disableGrim
                && !player.noModifyPacketPermission
                && !noModifyPacketPermission
                && !exemptPermission;
    }

    /**
     * Evaluated once when CheckManager builds the dispatch arrays.
     * Implementations must only depend on immutable connection properties.
     */
    public boolean isApplicable() {
        return true;
    }

    public final void updatePermissions() {
        final String id = getConfigName().toLowerCase();
        exemptPermission = player.hasPermission("grim.exempt." + id);
        noSetbackPermission = player.hasPermission("grim.nosetback." + id);
        noModifyPacketPermission = player.hasPermission("grim.nomodifypacket." + id);
    }

    public final boolean flag() {
        return flag("");
    }

    public final boolean flag(String verbose) {
        Supplier<String> alertText = constant(verbose);
        if (recordFlag(alertText)) {
            alert(alertText);
            return true;
        }
        return false;
    }

    public final boolean flag(@NotNull Verbose.Writer verbose) {
        BinaryVerbose binary = lazyVerbose(verbose);
        if (recordFlag(binary)) {
            alert(binary.rendered());
            return true;
        }
        return false;
    }

    public final boolean flag(@NotNull Verbose.Writer verbose, @NotNull Supplier<String> alertText) {
        BinaryVerbose binary = lazyVerbose(verbose);
        if (recordFlag(binary)) {
            alert(memoize(Objects.requireNonNull(alertText, "alertText")));
            return true;
        }
        return false;
    }

    private boolean recordFlag(@NotNull Supplier<String> verbose) {
        if (player.disableGrim || (experimental && !player.isExperimentalChecks()) || exemptPermission)
            return false; // Avoid calling event if disabled

        if (FLAG_CHANNEL.fire(player, this, verbose)) return false;

        player.punishmentManager.handleViolation(this);
        lastViolationTime = System.currentTimeMillis();
        violations++;
        String verboseWithoutGl = verbose.get().replaceAll(" /gl .*", "");
        GrimAPI.INSTANCE.getDataStoreLifecycle().liveWriteHooks()
                .recordFlagFromCheck(player, this, violations, verboseWithoutGl);
        if (player.checkManager != null) {
            KillAura killAura = player.checkManager.get(KillAura.class);
            if (killAura != null) {
                killAura.onAnyCheckFlagged(this);
            }
        }
        return true;
    }

    private boolean recordFlag(@NotNull BinaryVerbose verbose) {
        if (player.disableGrim || (experimental && !player.isExperimentalChecks()) || exemptPermission)
            return false; // Avoid calling event if disabled

        Supplier<String> rendered = verbose.rendered();
        byte[] verboseData = verbose.data();

        if (FLAG_CHANNEL.fire(player, this, rendered)) return false;

        player.punishmentManager.handleViolation(this);
        lastViolationTime = System.currentTimeMillis();
        violations++;
        GrimAPI.INSTANCE.getDataStoreLifecycle().liveWriteHooks()
                .recordFlagDataFromCheck(player, this, violations, verboseData);
        if (player.checkManager != null) {
            KillAura killAura = player.checkManager.get(KillAura.class);
            if (killAura != null) {
                killAura.onAnyCheckFlagged(this);
            }
        }
        return true;
    }

    private @NotNull BinaryVerbose lazyVerbose(@NotNull Verbose.Writer writer) {
        Objects.requireNonNull(writer, "writer");
        byte[] verboseData = writer.end().toByteArray();
        Verbose template = writer.verbose();
        Supplier<String> rendered = memoize(() -> template.render(verboseData, new VerboseRenderContext(
                player.getClientVersion().getProtocolVersion(),
                GrimAPI.INSTANCE.getPlatformServer().getPlatformImplementationString())));
        return new BinaryVerbose(verboseData, rendered);
    }

    public final void registerVerboseTemplates(@Nullable VerboseRegistry registry) {
        if (registry == null || stableKey.isEmpty()) return;
        String pluginVersion = GrimAPI.INSTANCE.getExternalAPI().getGrimVersion();
        for (Verbose template : Verbose.declaredBy(getClass(), Check.class)) {
            registry.registerTemplate(stableKey, checkName, description, pluginVersion, template);
        }
    }

    protected final @NotNull VerboseBuf verbose() {
        return verbose;
    }

    public final boolean flagWithSetback() {
        return flagWithSetback("");
    }

    public final boolean flagWithSetback(String verbose) {
        if (flag(verbose)) {
            setbackIfAboveSetbackVL();
            return true;
        }
        return false;
    }

    public final boolean flagWithSetback(@NotNull Verbose.Writer verbose) {
        if (flag(verbose)) {
            setbackIfAboveSetbackVL();
            return true;
        }
        return false;
    }

    public final boolean flagWithSetback(@NotNull Verbose.Writer verbose, @NotNull Supplier<String> alertText) {
        if (flag(verbose, alertText)) {
            setbackIfAboveSetbackVL();
            return true;
        }
        return false;
    }

    public final void reward() {
        violations = Math.max(0, violations - decay);
    }

    @Override
    public final void reload(@NotNull ConfigManager configuration) {
        decay = configuration.getDoubleElse(getConfigName() + ".decay", defaultDecay);
        setbackVL = configuration.getDoubleElse(getConfigName() + ".setbackvl", defaultSetbackVL);
        displayName = configuration.getStringElse(getConfigName() + ".displayname", checkName);
        description = configuration.getStringElse(getConfigName() + ".description", defaultDescription);
        allowFastExp = configuration.getBooleanElse("allow-fast-exp", true);
        allowSpearDashMacro = configuration.getBooleanElse("allow-spear-dash-macro", true);

        if (setbackVL == -1) setbackVL = Double.MAX_VALUE;
        super.reload(configuration);
    }

    public boolean alert(String verbose) {
        return alert(constant(verbose));
    }

    public boolean alert(@NotNull Supplier<String> verbose) {
        return player.punishmentManager.handleAlert(player, memoize(Objects.requireNonNull(verbose, "verbose")), this);
    }

    public boolean setbackIfAboveSetbackVL() {
        if (shouldSetback()) {
            return player.getSetbackTeleportUtil().executeViolationSetback();
        }
        return false;
    }

    public boolean shouldSetback() {
        return !noSetbackPermission && violations > setbackVL;
    }

    public boolean executeViolationSetback() {
        return !noSetbackPermission && player.getSetbackTeleportUtil().executeViolationSetback();
    }

    public String formatOffset(double offset) {
        return offset > 0.001 ? String.format("%.5f", offset) : String.format("%.2E", offset);
    }

    private static @NotNull Supplier<String> constant(String verbose) {
        String value = verbose == null ? "" : verbose;
        return () -> value;
    }

    private static @NotNull Supplier<String> memoize(@NotNull Supplier<String> supplier) {
        return new Supplier<>() {
            private String value;
            private boolean computed;

            @Override
            public synchronized String get() {
                if (!computed) {
                    try {
                        value = supplier.get();
                        if (value == null) value = "";
                    } catch (RuntimeException ignored) {
                        value = "";
                    }
                    computed = true;
                }
                return value;
            }
        };
    }

    private record BinaryVerbose(byte @NotNull [] data, @NotNull Supplier<String> rendered) {}
}
