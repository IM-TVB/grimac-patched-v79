package ac.grim.grimac.checks.impl.breaking;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.storage.verbose.Verbose;
import ac.grim.grimac.checks.Check;
import ac.grim.grimac.checks.CheckData;
import ac.grim.grimac.checks.impl.verbose.VerboseCodecs;
import ac.grim.grimac.checks.type.BlockBreakListener;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.anticheat.update.BlockBreak;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3i;
import org.jetbrains.annotations.NotNull;

@CheckData(name = "AirLiquidBreak", stableKey = "grim.breaking.air_liquid_break", description = "Breaking a block that cannot be broken")
public class AirLiquidBreak extends Check implements BlockBreakListener {
    private static final Verbose V = Verbose.of("block={block}, type={digging}");

    public final boolean noFireHitbox = player.getClientVersion().isOlderThanOrEquals(ClientVersion.V_1_15_2);
    private int lastTick = -10;
    private boolean didLastFlag;
    // Initialize to non-null values to prevent NPE when checking for blockType properties and if position equals old position
    private @NotNull Vector3i lastBreakLoc = new Vector3i();
    private @NotNull StateType lastBlockType = StateTypes.AIR;

    public AirLiquidBreak(GrimPlayer player) {
        super(player);
    }

    @Override
    public void onBlockBreak(BlockBreak blockBreak) {
        if (blockBreak.action != DiggingAction.START_DIGGING && blockBreak.action != DiggingAction.FINISHED_DIGGING)
            return;

        if (isBedrockPlayer()) return;

        final StateType block = blockBreak.block.getType();

        // Fixes false from breaking kelp/seagrass/insta-break blocks (same or adjacent server tick)
        // The client can send two digging packets back-to-back for the same position; after the first breaks the block,
        // the second hits WATER, BUBBLE_COLUMN, or AIR and would otherwise falsely flag AirLiquidBreak.
        int newTick = GrimAPI.INSTANCE.getTickManager().currentTick;
        if ((newTick - lastTick) >= 0 && (newTick - lastTick) <= 1
                && lastBreakLoc.equals(blockBreak.position)
                && !didLastFlag
                && !lastBlockType.isAir()
                && lastBlockType.getHardness() == 0.0F
                && lastBlockType.getBlastResistance() == 0.0F
                && (block == StateTypes.WATER || block == StateTypes.BUBBLE_COLUMN || block.isAir())
        ) return;

        lastTick = newTick;
        lastBreakLoc = blockBreak.position;
        lastBlockType = block;

        // Avoid false flags during 1.21.11 Spear dashes or same-tick pickaxe->spear hotbar swaps on FINISHED_DIGGING
        boolean invalidSpearBreak = blockBreak.action == DiggingAction.START_DIGGING
                && !isSpearDashMacroExempt(400L)
                && player.inventory.getHeldItem().hasComponent(ComponentTypes.PIERCING_WEAPON)
                && player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_21_11);

        // the block does not have a hitbox
        boolean invalid = (block == StateTypes.LIGHT && !(player.inventory.getHeldItem().is(ItemTypes.LIGHT) || player.inventory.getOffHand().is(ItemTypes.LIGHT)))
                || block.isAir()
                || block == StateTypes.WATER
                || block == StateTypes.LAVA
                || block == StateTypes.BUBBLE_COLUMN
                || block == StateTypes.MOVING_PISTON
                || (block == StateTypes.FIRE || block == StateTypes.SOUL_FIRE) && noFireHitbox
                // or the client claims to have broken an unbreakable block
                || block.getHardness() == -1.0f && blockBreak.action == DiggingAction.FINISHED_DIGGING
                // or the player started digging while holding a 1.21.11 spear
                || invalidSpearBreak;

        if (invalid) {
            boolean flagged = flag(V.write(verbose())
                    .sint(VerboseCodecs.block(block, player.getClientVersion()))
                    .uint(VerboseCodecs.enumId(blockBreak.action)));
            didLastFlag = flagged;
            if (flagged && shouldModifyPackets()) {
                blockBreak.cancel();
            }
        } else {
            didLastFlag = false;
        }
    }
}
