package me.aleksilassila.litematica.printer.mixin.printer.mc;

import me.aleksilassila.litematica.printer.mixin.extension.MultiPlayerGameModeExtension;
import me.aleksilassila.litematica.printer.utils.PacketUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = MultiPlayerGameMode.class, priority = 1020)
public abstract class MixinMultiPlayerGameMode implements MultiPlayerGameModeExtension {
    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    protected abstract void ensureHasSentCarriedItem();

    @Shadow
    public abstract InteractionResult useItemOn(
            LocalPlayer player, InteractionHand hand, BlockHitResult blockHitResult);

    @Shadow
    public abstract boolean destroyBlock(BlockPos pos);

    /**
     * 调用原版的预测作用域。其中的本地方块修改会被客户端登记为"服务端已确认的旧状态"，
     * 服务端 ACK 到达时若它并未确认这次修改，客户端会自动把方块还原，
     * 因此打印机的挖掘永远不会留下"客户端是空气、服务端还是方块"的幽灵方块。
     */
    @Invoker("startPrediction")
    public abstract void litematica_printer$invokeStartPrediction(
            ClientLevel level,
            net.minecraft.client.multiplayer.prediction.PredictiveAction action);

    @Override
    public void litematica_printer$predict(
            ClientLevel level,
            net.minecraft.client.multiplayer.prediction.PredictiveAction action) {
        litematica_printer$invokeStartPrediction(level, action);
    }

    @Override
    public boolean litematica_printer$destroyBlock(BlockPos pos) {
        return destroyBlock(pos);
    }

    @Override
    public void litematica_printer$syncCarriedItem() {
        ensureHasSentCarriedItem();
    }

    @Override
    public void litematica_printer$startPrediction(PredictiveAction predictiveAction) {
        PacketUtils.sendPacket(predictiveAction);
    }

    @Override
    public InteractionResult litematica_printer$useItemOn(
            boolean localPrediction, InteractionHand hand, BlockHitResult blockHit) {
        if (localPrediction) {
            return useItemOn(minecraft.player, hand, blockHit);
        }

        ensureHasSentCarriedItem();
        if (!minecraft.level.getWorldBorder().isWithinBounds(blockHit.getBlockPos())) {
            return InteractionResult.FAIL;
        }

        litematica_printer$startPrediction(
                sequence -> new ServerboundUseItemOnPacket(hand, blockHit, sequence));
        return InteractionResult.PASS;
    }
}
