package me.aleksilassila.litematica.printer.handler.handlers;

import fi.dy.masa.malilib.util.restrictions.UsageRestriction;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.AreaSelectionType;
import me.aleksilassila.litematica.printer.enums.HighlightType;
import me.aleksilassila.litematica.printer.handler.Module;
import me.aleksilassila.litematica.printer.handler.ModuleManager;
import me.aleksilassila.litematica.printer.handler.TransactionKey;
import me.aleksilassila.litematica.printer.handler.search.SearchSnapshots;
import me.aleksilassila.litematica.printer.printer.BlockBreaker;
import me.aleksilassila.litematica.printer.printer.inventory.MaterialPreparation;
import me.aleksilassila.litematica.printer.utils.ConfigUtils;
import me.aleksilassila.litematica.printer.utils.PinYinSearchUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 挖掘模式：破坏 Litematica 区域选区内、玩家交互范围内的方块。
 *
 * <p>与上游三改版的功能保持一致（选区 + 白名单/黑名单过滤），并改进了三点：</p>
 * <ul>
 *   <li>破坏完全走原版方块状态预测：服务端未确认的挖掘会由 ACK 自动还原，不再产生幽灵方块；</li>
 *   <li>按所需工具种类分桶，同一工具的方块连续挖掘，减少换工具的次数；</li>
 *   <li>自动切换背包里对该方块最快的工具。</li>
 * </ul>
 *
 * <p>选区范围沿用打印模式的半径、形状与渲染层设置；不依赖 ChainVein 等外部模组。</p>
 */
public class Mine extends Module {
    public final static String NAME = "mine";

    private static final TransactionKey HAND_KEY =
            new TransactionKey(TransactionKey.Category.MINE_BREAK, null, "hand");
    private static final TransactionKey PICKAXE_KEY =
            new TransactionKey(TransactionKey.Category.MINE_BREAK, null, "pickaxe");
    private static final TransactionKey AXE_KEY =
            new TransactionKey(TransactionKey.Category.MINE_BREAK, null, "axe");
    private static final TransactionKey SHOVEL_KEY =
            new TransactionKey(TransactionKey.Category.MINE_BREAK, null, "shovel");
    private static final TransactionKey HOE_KEY =
            new TransactionKey(TransactionKey.Category.MINE_BREAK, null, "hoe");

    private record MineSearchContext(
            UsageRestriction.ListType limit,
            List<String> whitelist,
            List<String> blacklist,
            boolean skipUnbreakable) {

        boolean allows(BlockState state) {
            return switch (limit) {
                case WHITELIST -> whitelist.stream().anyMatch(rule -> matchName(rule, state));
                case BLACKLIST -> blacklist.stream().noneMatch(rule -> matchName(rule, state));
                case NONE -> true;
            };
        }

        boolean isMineable(BlockState state) {
            if (state.isAir() || state.getBlock() instanceof LiquidBlock) return false;
            // 无法破坏的方块（如基岩）；创造模式下不受此限制
            return (!skipUnbreakable || state.getBlock().defaultDestroyTime() >= 0.0F)
                    && allows(state);
        }
    }

    /** Consumer-side copy of the restriction, refreshed every tick on the main thread. */
    private volatile MineSearchContext liveContext =
            new MineSearchContext(UsageRestriction.ListType.NONE, List.of(), List.of(), true);

    /** Retry cooldowns after a break that the server did not confirm. */
    private static final int SECOND_ATTEMPT_COOLDOWN = 40;
    private static final int REJECTED_COOLDOWN = 200;
    private static final long ATTEMPT_RETENTION_TICKS = 400;

    /**
     * Positions whose break concluded locally but whose block came back, i.e. the
     * server did not confirm it. Repeated occurrences back off so a block the
     * server refuses is not re-attempted (and briefly predicted away) every few ticks.
     */
    private final Map<BlockPos, Attempt> attempts = new HashMap<>();

    private record Attempt(int count, long tick) {}

    public Mine() {
        super(NAME, Configs.Mine.ENABLED,
                () -> ((AreaSelectionType) Configs.Mine.MINE_SELECTION_TYPE.getOptionListValue()).heightFilter(),
                true);
    }

    private static boolean matchName(String rule, BlockState state) {
        return PinYinSearchUtils.matchName(rule, state);
    }

    private static TransactionKey toolKey(BlockState state) {
        if (state.is(BlockTags.MINEABLE_WITH_PICKAXE)) return PICKAXE_KEY;
        if (state.is(BlockTags.MINEABLE_WITH_AXE)) return AXE_KEY;
        if (state.is(BlockTags.MINEABLE_WITH_SHOVEL)) return SHOVEL_KEY;
        if (state.is(BlockTags.MINEABLE_WITH_HOE)) return HOE_KEY;
        return HAND_KEY;
    }

    private MineSearchContext captureContext() {
        return new MineSearchContext(
                (UsageRestriction.ListType) Configs.Mine.MINE_LIMIT.getOptionListValue(),
                List.copyOf(Configs.Mine.MINE_WHITELIST.getStrings()),
                List.copyOf(Configs.Mine.MINE_BLACKLIST.getStrings()),
                Configs.Mine.MINE_CHECK_HARDNESS.getBooleanValue()
                        && (gameType == null || !gameType.isCreative()));
    }

    @Override
    protected int getTickInterval() {
        return Configs.Mine.MINE_INTERVAL.getIntegerValue();
    }

    @Override
    protected int getMaxExecutions() {
        return Configs.Mine.MINE_BLOCKS_PER_TICK.getIntegerValue();
    }

    @Override
    protected boolean usesJobPool() {
        return true;
    }

    @Override
    public void resetScanState() {
        super.resetScanState();
        BlockBreaker.abort();
        attempts.clear();
    }

    @Override
    protected void preprocess() {
        liveContext = captureContext();
        long expireBefore = ModuleManager.getCurrentHandlerTime() - ATTEMPT_RETENTION_TICKS;
        if (!attempts.isEmpty()) {
            attempts.values().removeIf(attempt -> attempt.tick() < expireBefore);
        }
    }

    @Override
    public boolean canProcessPos(BlockPos pos) {
        return liveContext.isMineable(level.getBlockState(pos));
    }

    @Override
    public boolean isCorrectBlock(BlockPos pos) {
        return level.getBlockState(pos).isAir();
    }

    @Override
    protected Object captureSearchContext() {
        return captureContext();
    }

    @Override
    protected TransactionKey getSearchTransactionKey(
            SearchSnapshots.SearchBlockSnapshot block,
            Object searchContext) {
        BlockState state = block.currentState();
        return ((MineSearchContext) searchContext).isMineable(state)
                ? toolKey(state) : null;
    }

    @Override
    protected TransactionKey getPreparedTransactionKey(BlockPos pos) {
        return toolKey(level.getBlockState(pos));
    }

    /**
     * 挖掘事务：桶内方块需要同一种工具。多 tick 挖掘的方块保留在桶头，
     * 直到客户端进度完成；破坏结果由服务端确认，幽灵方块由预测 ACK 自动还原。
     */
    @Override
    protected int executeJobTransaction(
            TransactionKey key,
            ArrayDeque<BlockPos> bucket,
            int maxExecs,
            AtomicReference<Boolean> skipIteration) {
        int executed = 0;
        while (!bucket.isEmpty() && !shouldStopJobTransaction(skipIteration)) {
            BlockPos pos = bucket.getFirst();
            if (!prepareMatchingPooledJob(pos, key)) {
                if (BlockBreaker.isBreaking(pos)) BlockBreaker.abort();
                // Only a vanished block confirms its break; a job merely on cooldown does not.
                if (isCorrectBlock(pos)) attempts.remove(pos);
                jobPool.pollFromBucket(key, bucket);
                reportPooledJob(pos, false);
                continue;
            }

            BlockState state = level.getBlockState(pos);
            MaterialPreparation.Result tool = MaterialPreparation.prepareFastestTool(
                    player, state, Configs.Mine.MINE_AUTO_TOOL.getBooleanValue());
            if (tool.isWaiting()) {
                // 等待换工具：作业保留在桶头
                enterWaiting(tool.waitingReason());
                break;
            }

            BlockBreaker.Result result = BlockBreaker.mine(pos);
            if (result == BlockBreaker.Result.IN_PROGRESS) {
                // 本 tick 的挖掘进度归这一桶；下一 tick 继续同一位置
                skipIteration.set(true);
                break;
            }

            boolean completed = result == BlockBreaker.Result.COMPLETED;
            if (completed) {
                // Only a job whose block came back reaches this point a second time,
                // which means the server did not confirm the earlier break.
                long now = ModuleManager.getCurrentHandlerTime();
                int count = attempts.containsKey(pos)
                        ? attempts.get(pos).count() + 1 : 1;
                attempts.put(pos.immutable(), new Attempt(count, now));
                addHighlight(pos, HighlightType.BREAK);
                setCooldown(pos, retryCooldown(count));
            } else {
                // 服务端或客户端拒绝破坏：稍后再试，避免每个 tick 都撞同一个方块
                addHighlight(pos, HighlightType.FAILED);
                setCooldown(pos, Math.max(40, ConfigUtils.getMineCooldown()));
            }
            jobPool.pollFromBucket(key, bucket);
            reportPooledJob(pos, completed);
            executed++;
            if (maxExecs > 0 && executed >= maxExecs) break;
        }
        return executed;
    }

    /** First attempt uses the configured cooldown; repeated reappearances back off. */
    private static int retryCooldown(int attempt) {
        int configured = ConfigUtils.getMineCooldown();
        return switch (attempt) {
            case 1 -> configured;
            case 2 -> Math.max(configured, SECOND_ATTEMPT_COOLDOWN);
            default -> Math.max(configured, REJECTED_COOLDOWN);
        };
    }
}
