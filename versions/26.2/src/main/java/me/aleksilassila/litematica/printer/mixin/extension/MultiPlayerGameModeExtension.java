package me.aleksilassila.litematica.printer.mixin.extension;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.phys.BlockHitResult;

@SuppressWarnings("UnusedReturnValue")
public interface MultiPlayerGameModeExtension {
    InteractionResult litematica_printer$useItemOn(boolean localPrediction, InteractionHand hand, BlockHitResult blockHit);

    /** Sends the packet built from the current sequence number without starting a prediction. */
    void litematica_printer$startPrediction(PredictiveAction predictiveAction);

    /** Vanilla {@code MultiPlayerGameMode.destroyBlock}: removes the block locally and runs client-side destroy hooks. */
    boolean litematica_printer$destroyBlock(BlockPos pos);

    /**
     * Runs {@code action} inside vanilla's block state prediction scope: the client
     * remembers the server-verified state of every position the action changes, and
     * the server's acknowledgement restores it unless the server agreed. This is
     * what keeps a rejected break from turning into a client-only ghost block.
     */
    void litematica_printer$predict(ClientLevel level,
                                   net.minecraft.client.multiplayer.prediction.PredictiveAction action);

    /** Vanilla {@code ensureHasSentCarriedItem}: tells the server which hotbar slot is selected. */
    void litematica_printer$syncCarriedItem();

    /** The mod's packet builder, which receives the current sequence number. */
    @FunctionalInterface
    interface PredictiveAction {
        Packet<ServerGamePacketListener> predict(int sequence);
    }
}
