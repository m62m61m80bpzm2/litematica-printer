package me.aleksilassila.litematica.printer.handler.search;

import fi.dy.masa.litematica.world.WorldSchematic;
import java.util.List;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.core.concurrent.AsyncRoundCoordinator;
import me.aleksilassila.litematica.printer.enums.RadiusShapeType;
import me.aleksilassila.litematica.printer.handler.Module;
import me.aleksilassila.litematica.printer.handler.ModuleManager;
import me.aleksilassila.litematica.printer.handler.search.SearchGeometry.SearchBounds;
import me.aleksilassila.litematica.printer.handler.search.SearchGeometry.WorkspaceFilter;
import me.aleksilassila.litematica.printer.utils.ConfigUtils;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** Entry point for bounded asynchronous scan rounds; implementation lives in this package. */
public final class AsyncSearchCoordinator {
    public static final AsyncSearchCoordinator INSTANCE = new AsyncSearchCoordinator();
    private final AsyncRoundCoordinator rounds = new AsyncRoundCoordinator("Printer-Search");
    private long lastRoundTick = Long.MIN_VALUE;
    private AsyncSearchCoordinator() {}

    /**
     * 材料表（以及整轮扫描）的重建节奏。两轮之间至少间隔配置的 tick 数：
     * 实际生效手长不足 10 格时 6 tick（0.3 秒），否则 20 tick（1 秒）。
     * 上一轮作业已被消费者处理完或背包物品种类变化时立即刷新，不空等。
     */
    public boolean shouldStartRound(boolean urgent) {
        if (rounds.isBusy()) return false;
        long now = ModuleManager.getCurrentHandlerTime();
        int interval = ConfigUtils.getSearchTableIntervalTicks();
        if (!urgent && interval > 0 && lastRoundTick != Long.MIN_VALUE
                && now - lastRoundTick < interval) {
            return false;
        }
        lastRoundTick = now;
        return true;
    }

    public boolean tryStartRound(List<SearchRequest> requests) {
        if (requests == null || requests.isEmpty()) return false;
        List<SearchRequest> immutableRequests = List.copyOf(requests);
        int configuredThreads = Math.max(
                1, Configs.Core.SEARCH_THREADS.getIntegerValue());
        return rounds.tryStartRound(
                configuredThreads,
                new SearchRound(immutableRequests));
    }

    public boolean isBusy() {
        return rounds.isBusy();
    }

    public record SearchRequest(
            Module owner,
            ClientLevel level,
            @Nullable WorldSchematic schematic,
            SearchBounds bounds,
            WorkspaceFilter workspaceFilter,
            List<SearchBounds> selectionBoxes,
            Vec3 eyePos,
            double range,
            RadiusShapeType shape,
            boolean includeSchematic,
            int snapshotHalo,
            Object context,
            long moduleGeneration,
            long poolGeneration) {
    }
}
