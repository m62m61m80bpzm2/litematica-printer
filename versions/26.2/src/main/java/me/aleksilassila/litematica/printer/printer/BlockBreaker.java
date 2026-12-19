package me.aleksilassila.litematica.printer.printer;

import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.mixin.extension.MultiPlayerGameModeExtension;
import me.aleksilassila.litematica.printer.utils.PacketUtils;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/**
 * Programmatic block breaking for the mine module that can never leave a ghost block.
 *
 * <p>Every local world change is made inside vanilla's block state prediction
 * scope ({@code MultiPlayerGameMode.startPrediction}). The client then remembers the
 * server-verified state of the broken position, and the server's acknowledgement of
 * the sequence restores that state unless the server really destroyed the block.
 * Mining that the server rejects (out of range, spawn protection, a delayed destroy
 * whose tool changed, packet loss) therefore shows the block again within one
 * round trip instead of leaving client-only air the player cannot walk through.</p>
 *
 * <p>Packets follow the vanilla pattern: START_DESTROY_BLOCK once, then
 * STOP_DESTROY_BLOCK when the client-side progress is complete. Only one block is
 * mined at a time; all methods must be called on the client main thread.</p>
 */
public final class BlockBreaker {
    public enum Result {
        /** Mining continues on a later tick for the same position. */
        IN_PROGRESS,
        /** The block is gone locally and the server agreed or is expected to. */
        COMPLETED,
        /** The block cannot be mined by this player (permission, range, tool). */
        FAILED
    }

    /**
     * Vanilla {@code ServerPlayerGameMode#handleBlockBreakAction}: STOP_DESTROY_BLOCK
     * destroys the block once its accumulated progress reached this share. Blocks
     * whose single-tick progress already reaches it can be finished in one tick.
     */
    private static final float SERVER_STOP_THRESHOLD = 0.7F;

    private static final Direction FACE = Direction.DOWN;
    private static final Minecraft client = Minecraft.getInstance();

    private static @Nullable BlockPos target;
    private static float progress;

    private BlockBreaker() {}

    @Nullable
    public static BlockPos getTarget() {
        return target;
    }

    public static boolean isBreaking(@Nullable BlockPos pos) {
        return target != null && target.equals(pos);
    }

    public static boolean isBreaking() {
        return target != null;
    }

    /**
     * Client tick maintenance. When mining is no longer allowed (printer or module
     * switched off, world change, out of reach) the in-progress break is aborted,
     * exactly as if the player had released the attack key.
     */
    public static void tick(boolean miningAllowed) {
        if (target == null) return;
        LocalPlayer player = client.player;
        if (!miningAllowed || player == null || client.level == null
                || !PlayerUtils.canReachClick(target)) {
            abort();
        }
    }

    /** Stops the in-progress break and tells the server (vanilla stopDestroyBlock semantics). */
    public static void abort() {
        BlockPos old = target;
        clearClientState();
        if (old != null) {
            PacketUtils.sendPacket(new ServerboundPlayerActionPacket(Action.ABORT_DESTROY_BLOCK, old, FACE));
        }
    }

    /**
     * Starts or continues breaking {@code pos}.
     */
    public static Result mine(BlockPos pos) {
        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        if (player == null || level == null
                || !(client.gameMode instanceof MultiPlayerGameModeExtension gameMode)) {
            abort();
            return Result.FAILED;
        }
        if (target != null && !target.equals(pos)) abort();
        gameMode.litematica_printer$syncCarriedItem();
        return target == null ? start(pos, player, level, gameMode)
                : progress(pos, player, level, gameMode);
    }

    private static Result start(
            BlockPos pos, LocalPlayer player, ClientLevel level,
            MultiPlayerGameModeExtension gameMode) {
        if (!PlayerUtils.canReachClick(pos) || !level.getWorldBorder().isWithinBounds(pos)) {
            return Result.FAILED;
        }
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) return Result.COMPLETED;
        if (player.blockActionRestricted(level, pos, client.gameMode.getPlayerMode())) {
            return Result.FAILED;
        }
        float perTick = state.getDestroyProgress(player, level, pos);

        // Creative and instantly breakable blocks are destroyed by START_DESTROY_BLOCK alone.
        if (player.getAbilities().instabuild || perTick >= 1.0F) {
            player.swing(InteractionHand.MAIN_HAND);
            return conclude(gameMode, level, pos, Action.START_DESTROY_BLOCK, Action.STOP_DESTROY_BLOCK,
                    state, player) ? Result.COMPLETED : Result.FAILED;
        }
        if (perTick <= 0.0F) return Result.FAILED;
        target = pos.immutable();
        progress = perTick;
        player.swing(InteractionHand.MAIN_HAND);
        gameMode.litematica_printer$predict(level, sequence -> {
            state.attack(level, pos, player);
            return new ServerboundPlayerActionPacket(Action.START_DESTROY_BLOCK, pos, FACE, sequence);
        });
        if (Configs.Mine.MINE_INSTANT_BREAK.getBooleanValue()
                && perTick >= SERVER_STOP_THRESHOLD) {
            return conclude(gameMode, level, pos, Action.STOP_DESTROY_BLOCK, Action.ABORT_DESTROY_BLOCK,
                    null, null) ? Result.COMPLETED : Result.FAILED;
        }
        level.destroyBlockProgress(player.getId(), target, stage(progress));
        return Result.IN_PROGRESS;
    }

    private static Result progress(
            BlockPos pos, LocalPlayer player, ClientLevel level,
            MultiPlayerGameModeExtension gameMode) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) {
            // The server already removed the block.
            clearClientState();
            return Result.COMPLETED;
        }
        float perTick = state.getDestroyProgress(player, level, pos);
        if (perTick <= 0.0F || state.getBlock() instanceof LiquidBlock) {
            abort();
            return Result.FAILED;
        }
        progress += perTick;
        float threshold = Configs.Mine.MINE_PROGRESS_THRESHOLD.getIntegerValue() / 100.0F;
        if (progress < threshold) {
            player.swing(InteractionHand.MAIN_HAND);
            level.destroyBlockProgress(player.getId(), pos, stage(progress));
            return Result.IN_PROGRESS;
        }
        boolean broken = conclude(gameMode, level, pos, Action.STOP_DESTROY_BLOCK,
                Action.ABORT_DESTROY_BLOCK, null, null);
        return broken ? Result.COMPLETED : Result.FAILED;
    }

    /**
     * Sends the packet that concludes the break while removing the block locally in
     * vanilla's prediction scope. Returns false when the client refused the removal
     * (restricted block, unsuitable item); the server refuses it for the same reason.
     */
    private static boolean conclude(
            MultiPlayerGameModeExtension gameMode, ClientLevel level, BlockPos pos,
            Action action, Action followUp,
            @Nullable BlockState attacked, @Nullable LocalPlayer player) {
        boolean[] changed = new boolean[1];
        gameMode.litematica_printer$predict(level, sequence -> {
            if (attacked != null) attacked.attack(level, pos, player);
            changed[0] = gameMode.litematica_printer$destroyBlock(pos);
            return new ServerboundPlayerActionPacket(action, pos, FACE, sequence);
        });
        // Vanilla only settles a prediction with the acknowledgement of the *next*
        // sequenced action. Solicit one right away so that a break the server never
        // acted upon is restored within a single round trip, even for the very last
        // block of a selection, instead of lingering as client-only air.
        gameMode.litematica_printer$startPrediction(sequence ->
                new ServerboundPlayerActionPacket(followUp, pos, FACE, sequence));
        clearClientState();
        return changed[0] || level.getBlockState(pos).isAir();
    }

    private static void clearClientState() {
        BlockPos old = target;
        target = null;
        progress = 0.0F;
        if (old != null && client.level != null && client.player != null) {
            client.level.destroyBlockProgress(client.player.getId(), old, -1);
        }
    }

    private static int stage(float value) {
        return (int) (value * 10.0F);
    }
}
