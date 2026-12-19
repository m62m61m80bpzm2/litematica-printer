package me.aleksilassila.litematica.printer.gametest.mixin;

import me.aleksilassila.litematica.printer.gametest.MineGameTest;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Lets {@link MineGameTest} discard the concluding packet of one break, which is
 * what a silently rejecting server or a lost packet looks like to the client.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class MineStopDropMixin {
    @Inject(method = "handlePlayerAction", at = @At("HEAD"), cancellable = true)
    private void dropSelectedStop(ServerboundPlayerActionPacket packet, CallbackInfo callback) {
        if (MineGameTest.dropStop(packet)) {
            callback.cancel();
        }
    }
}
