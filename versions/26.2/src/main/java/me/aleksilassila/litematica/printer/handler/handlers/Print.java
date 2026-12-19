package me.aleksilassila.litematica.printer.handler.handlers;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Getter;
import lombok.Setter;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.core.dependency.DependencyCheck;
import me.aleksilassila.litematica.printer.core.job.JobPool;
import me.aleksilassila.litematica.printer.enums.BlockMatchingType;
import me.aleksilassila.litematica.printer.enums.HighlightType;
import me.aleksilassila.litematica.printer.enums.SelectionType;
import me.aleksilassila.litematica.printer.Reference;
import me.aleksilassila.litematica.printer.handler.Module;
import me.aleksilassila.litematica.printer.handler.search.AsyncSearchCoordinator;
import me.aleksilassila.litematica.printer.handler.search.SearchSnapshots;
import me.aleksilassila.litematica.printer.handler.TransactionKey;
import me.aleksilassila.litematica.printer.I18n;
import me.aleksilassila.litematica.printer.interfaces.compat.ChainVeinCompat;
import me.aleksilassila.litematica.printer.interfaces.Implementation;
import me.aleksilassila.litematica.printer.printer.*;
import me.aleksilassila.litematica.printer.printer.action.Action;
import me.aleksilassila.litematica.printer.printer.action.ChainBreakAction;
import me.aleksilassila.litematica.printer.printer.action.ClickAction;
import me.aleksilassila.litematica.printer.printer.ActionManager;
import me.aleksilassila.litematica.printer.printer.inventory.MaterialCatalog;
import me.aleksilassila.litematica.printer.printer.inventory.MaterialPreparation;
import me.aleksilassila.litematica.printer.printer.placement.PlacementGuide;
import me.aleksilassila.litematica.printer.utils.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

public class Print extends Module {
    public final static String NAME = "print";

    private final PlacementGuide guide;

    @Getter
    @Setter
    private boolean pistonNeedFix;

    @Getter
    @Setter
    private boolean printerMemorySync;

    private Action action;

    private SchematicBlockContext ctx;

    /** Diagnostic only: never used to retain or resume a rejected job. */
    public record SafetyRejection(BlockPos job,
            DependencyCheck.Result<BlockPos> result) {}

    @Getter
    private SafetyRejection safetyRejection;

    /** 背包与潜影盒内的材料快照：每个客户端 tick 在主线程刷新一次。 */
    private volatile MaterialCatalog currentCatalog = MaterialCatalog.EMPTY;
    private volatile long requestedCatalogFingerprint = Long.MIN_VALUE;

    /** 聚合单位：int[0] = 需要该材料的位置数，int[1] = 1 表示该材料未携带。 */
    private record PrintTilePayload(
            Map<Item, int[]> demand,
            @Nullable BlockPos candidatePos,
            BlockState candidateCurrent,
            BlockState candidateRequired)
            implements Module.SearchCandidateSource {}

    @Override
    public void resetScanState() {
        super.resetScanState();
        safetyRejection = null;
    }

    // canProcessPos 缓存
    private List<String> lastSkipConfig = Collections.emptyList();
    private Set<String> skipSet = Collections.emptySet();
    private Block lastSkipBlock = null;
    private boolean lastSkipResult = false;

    public Print() {
        super(NAME, Configs.Print.ENABLED,
                () -> ((SelectionType) Configs.Print.PRINT_SELECTION_TYPE.getOptionListValue()).heightFilter(),
                true);
        this.guide = new PlacementGuide(client);
        this.needSchematic = true;
    }

    @Override
    protected int getTickInterval() {
        return Configs.Placement.PLACE_INTERVAL.getIntegerValue();
    }

    @Override
    protected int getMaxExecutions() {
        return Configs.Placement.PLACE_BLOCKS_PER_TICK.getIntegerValue();
    }

    @Override
    protected boolean usesJobPool() {
        return true;
    }

    @Override
    protected int snapshotHalo() {
        // PlacementGuide reads direct neighbors and, for comparator/door safety,
        // positions up to two blocks away. Keep the full semantic boundary here.
        return 2;
    }

    @Override
    protected void preprocess() {
        currentCatalog = MaterialCatalog.capture(player);
    }

    @Override
    public boolean canProcessPos(BlockPos blockPos) {
        safetyRejection = null;
        WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) return false;

        BlockState required = schematic.getBlockState(blockPos);
        BlockState current = level.getBlockState(blockPos);

        // 如果原理图为空气且不破坏多余方块，则无法处理
        if (required.isAir()) {
            if (!Configs.Print.BREAK_EXTRA_BLOCK.getBooleanValue()) return false;
        }

        this.ctx = new SchematicBlockContext(client, level, schematic, blockPos, current, required);

        if (Configs.Print.PRINT_SKIP.getBooleanValue()) {
            List<String> currentConfig = Configs.Print.PRINT_SKIP_LIST.getStrings();
            if (!currentConfig.equals(lastSkipConfig)) {
                skipSet = new HashSet<>(currentConfig);
                lastSkipConfig = currentConfig;
                lastSkipBlock = null;
            }

            Block block = ctx.requiredState.getBlock();
            if (block != lastSkipBlock) {
                lastSkipBlock = block;
                lastSkipResult = false;
                for (String s : skipSet) {
                    if (PinYinSearchUtils.matchName(s, ctx.requiredState)) {
                        lastSkipResult = true;
                        break;
                    }
                }
            }
            if (lastSkipResult) return false;
        }

        Action action = guide.getAction(ctx);
        if (action == null) return false;
        if (Configs.Print.SAFELY_OBSERVER.getBooleanValue()
                && PlacementSafety.appliesTo(ctx.requiredState)
                && BlockMatchingType.get(ctx) == BlockMatchingType.MISSING_BLOCK) {
            var result = PlacementSafety.evaluate(ctx);
            if (!result.allowed()) {
                safetyRejection = new SafetyRejection(blockPos.immutable(), result);
                return false;
            }
        }
        if (action instanceof ChainBreakAction && !ChainVeinCompat.canBreakBlock(blockPos)) {
            return false;
        }
        this.action = action;
        return true;
    }

    @Override
    public boolean isCorrectBlock(BlockPos pos) {
        BlockState required = LitematicaUtils.getBlockState(pos);
        BlockState current = level.getBlockState(pos);
        return BlockMatchingType.get(required, current) == BlockMatchingType.CORRECT;
    }

    @Override
    protected Object captureSearchContext() {
        MaterialCatalog materials = currentCatalog;
        requestedCatalogFingerprint = materials.fingerprint();
        return new PrintSearchContext(
                Configs.Print.BREAK_EXTRA_BLOCK.getBooleanValue(),
                Configs.Print.BREAK_WRONG_BLOCK.getBooleanValue(),
                Configs.Print.PRINT_REPLACE.getBooleanValue(),
                List.copyOf(Configs.Print.REPLACEABLE_LIST.getStrings()),
                Configs.Print.PRINT_SKIP.getBooleanValue(),
                List.copyOf(Configs.Print.PRINT_SKIP_LIST.getStrings()),
                Configs.Print.PRINT_ICE_FOR_WATER.getBooleanValue(),
                ChainVeinCompat.isAvailable(),
                materials,
                Configs.Print.MATERIAL_FILTER.getBooleanValue());
    }

    @Override
    protected boolean isSearchRefreshUrgent() {
        if (super.isSearchRefreshUrgent()) return true;
        // 背包或潜影盒里的物品种类发生变化（补齐了材料、用完最后一组）时立即重建材料表。
        return Configs.Print.MATERIAL_FILTER.getBooleanValue()
                && currentCatalog.fingerprint() != requestedCatalogFingerprint;
    }

    @Override
    protected boolean isBucketObsolete(TransactionKey key) {
        Item item = key.primaryItem();
        return item != null && MissingMaterialTracker.getInstance().isExcluded(item);
    }

    /**
     * 工作线程上的搜索循环：除事务键外，同时按材料快照判定每个位置能否施工，
     * 并统计各种材料在范围内还缺多少。未携带材料的位置不进入作业池。
     */
    @Override
    protected SearchSnapshots.SearchTileResult searchTile(
            Object searchContext,
            SearchSnapshots.SearchTileSnapshot snapshot,
            long targetBit) {
        PrintSearchContext search = (PrintSearchContext) searchContext;
        boolean filter = search.filterEnabled() && !search.materials().isUnrestricted();
        List<JobPool.Job<BlockPos, TransactionKey>> jobs = new ArrayList<>();
        Map<Item, int[]> demand = new HashMap<>();
        BlockPos candidatePos = null;
        BlockState candidateCurrent = null;
        BlockState candidateRequired = null;

        SearchSnapshots.SearchBlockSnapshot block = snapshot.cursor(targetBit);
        while (block.advance()) {
            Candidate candidate = evaluate(block, search);
            if (candidate == null) continue;
            Item[] items = candidate.items();
            MaterialCatalog.Availability availability = search.materials().classify(items);
            // 没带材料按首选物品统计，已携带则统计玩家实际持有的那种
            Item tallyItem = availability == MaterialCatalog.Availability.UNAVAILABLE
                    ? (items.length > 0 ? items[0] : null)
                    : search.materials().firstAvailable(items);
            if (tallyItem != null) {
                int[] tally = demand.computeIfAbsent(tallyItem, ignored -> new int[2]);
                tally[0]++;
                if (availability == MaterialCatalog.Availability.UNAVAILABLE) tally[1] = 1;
            }
            if (filter && availability == MaterialCatalog.Availability.UNAVAILABLE) continue;
            jobs.add(new JobPool.Job<>(block.pos(), candidate.key()));
            candidatePos = block.pos();
            candidateCurrent = block.currentState();
            candidateRequired = block.requiredState();
        }
        return new SearchSnapshots.SearchTileResult(
                snapshot.ordinal(),
                snapshot.scannedPositions(),
                block.acceptedPositions(),
                List.copyOf(jobs),
                new PrintTilePayload(
                        Collections.unmodifiableMap(demand),
                        candidatePos, candidateCurrent, candidateRequired));
    }

    /**
     * 调度线程上的只读聚合：把各小块的材料需求合并成一张表，再交回主线程发布。
     * 最近扫描候选由 {@link Module#publishSearchRound} 通过 {@link Module.SearchCandidateSource} 读取。
     */
    @Override
    protected void collectSearchRound(
            AsyncSearchCoordinator.SearchRequest request,
            List<SearchSnapshots.SearchTileResult> results) {
        PrintSearchContext search = (PrintSearchContext) request.context();
        Map<Item, MissingMaterialTracker.Row> rows = new HashMap<>();
        for (SearchSnapshots.SearchTileResult result : results) {
            if (!(result.payload() instanceof PrintTilePayload payload)) continue;
            for (Map.Entry<Item, int[]> entry : payload.demand().entrySet()) {
                Item item = entry.getKey();
                int[] tally = entry.getValue();
                MissingMaterialTracker.Row row = rows.computeIfAbsent(item, key -> new MissingMaterialTracker.Row(
                        key, key.getDefaultInstance().getHoverName(), tally[1] == 0, 0));
                row.addCount(tally[0]);
            }
        }
        List<MissingMaterialTracker.Row> published = new ArrayList<>(rows.values());
        long fingerprint = search.materials().fingerprint();
        // 本方法在调度线程上运行；材料表只能由客户端线程更新。
        Reference.MINECRAFT.execute(() -> MissingMaterialTracker.getInstance()
                .publishScan(published, fingerprint));
    }

    @Override
    protected TransactionKey getSearchTransactionKey(
            SearchSnapshots.SearchBlockSnapshot block,
            Object searchContext) {
        Candidate candidate = evaluate(block, (PrintSearchContext) searchContext);
        return candidate == null ? null : candidate.key();
    }

    private record Candidate(TransactionKey key, Item[] items) {}

    /**
     * 纯快照判定：这个位置需要什么动作和哪些物品。只读取小块快照与不可变配置。
     */
    private @Nullable Candidate evaluate(
            SearchSnapshots.SearchBlockSnapshot block,
            PrintSearchContext search) {
        BlockState required = block.requiredState();
        if (required == null) return null;
        BlockState current = block.currentState();

        if (search.skipEnabled()) {
            for (String rule : search.skipRules()) {
                if (PinYinSearchUtils.matchName(rule, required)) return null;
            }
        }

        BlockMatchingType matching = getSnapshotMatchingType(required, current, search);
        if (matching == BlockMatchingType.CORRECT) return null;
        if (required.isAir() && !search.breakExtra()) return null;

        SchematicBlockContext snapshotContext = new SchematicBlockContext(
                client,
                block.currentView(),
                block.requiredView(),
                block.pos());
        Action snapshotAction = guide.getAction(snapshotContext);
        if (snapshotAction != null) {
            if (snapshotAction instanceof ChainBreakAction
                    && !search.chainVeinAvailable()) {
                return null;
            }
            Item[] items = snapshotAction.getRequiredItems(required.getBlock());
            return new Candidate(transactionKeyFor(snapshotAction, items), items);
        }

        /*
         * 小快照边界外的放置条件可能让快照版 guide 保守返回 null。
         * 缺失方块仍可用目标物品生成准确的放置事务键；消费者会做最终实时校验。
         */
        if (matching == BlockMatchingType.MISSING_BLOCK) {
            Item item = required.getBlock().asItem();
            return new Candidate(new TransactionKey(TransactionKey.Category.PLACE, item), new Item[]{item});
        }
        return null;
    }

    private static BlockMatchingType getSnapshotMatchingType(
            BlockState required,
            BlockState current,
            PrintSearchContext search) {
        if (search.iceForWater() && BlockUtils.matchesWaterSourceRequest(required, current)) {
            return BlockMatchingType.CORRECT;
        }
        if (required.equals(current)) return BlockMatchingType.CORRECT;
        if (required.getBlock().equals(current.getBlock())) {
            return BlockUtils.statesEqualIgnoreProperties(required, current)
                    ? BlockMatchingType.CORRECT
                    : BlockMatchingType.ERROR_BLOCK_STATE;
        }
        if (!required.isAir() && current.isAir()) {
            return BlockMatchingType.MISSING_BLOCK;
        }
        if (search.replaceEnabled()) {
            for (String rule : search.replaceRules()) {
                if (!PinYinSearchUtils.matchName(rule, required)
                        && PinYinSearchUtils.matchName(rule, current)) {
                    return BlockMatchingType.MISSING_BLOCK;
                }
            }
        }
        return BlockMatchingType.ERROR_BLOCK;
    }

    @Override
    protected TransactionKey getPreparedTransactionKey(BlockPos pos) {
        return transactionKeyFor(action, action.getRequiredItems(ctx.requiredState.getBlock()));
    }

    private static TransactionKey transactionKeyFor(Action action, Item[] items) {
        if (action instanceof ChainBreakAction) {
            return new TransactionKey(TransactionKey.Category.CHAIN_BREAK, null);
        }
        TransactionKey.Category category = action instanceof ClickAction
                ? TransactionKey.Category.CLICK
                : TransactionKey.Category.PLACE;
        Item primary = items != null && items.length > 0 ? items[0] : null;
        return new TransactionKey(category, primary);
    }

    /**
     * 搜索键只是快照提示；每个坐标在主线程重建真实 Action 后统一执行。
     * 这样快照过时或特殊方块分类变化也不会走错语义。
     */
    @Override
    protected int executeJobTransaction(
            TransactionKey key,
            ArrayDeque<BlockPos> bucket,
            int maxExecs,
            AtomicReference<Boolean> skipIteration) {
        if (key.category() != TransactionKey.Category.CHAIN_BREAK) {
            return executeBucketDefault(key, bucket, maxExecs, skipIteration);
        }

        List<BlockPos> readyBreaks = new ArrayList<>(Math.min(maxExecs, 64));
        int attempted = 0;
        while (attempted < maxExecs && !bucket.isEmpty()
                && !shouldStopJobTransaction(skipIteration)) {
            BlockPos pos = bucket.getFirst();
            if (!prepareMatchingPooledJob(pos, key)) {
                jobPool.pollFromBucket(key, bucket);
                reportPooledJob(pos, false);
                continue;
            }

            // 提交前不换掉本批使用的工具；不同工具的作业留给下一批。
            if (!readyBreaks.isEmpty() && !MaterialPreparation.canHarvest(player, ctx.currentState)) {
                break;
            }
            MaterialPreparation.Result result =
                    MaterialPreparation.prepareHarvestTool(player, ctx.currentState);
            if (result.isWaiting()) {
                enterWaiting(result.waitingReason());
                reportPooledJob(pos, false);
                break;
            }
            jobPool.pollFromBucket(key, bucket);
            attempted++;
            if (result == MaterialPreparation.Result.UNAVAILABLE) {
                setCooldown(pos, ConfigUtils.getBreakCooldown());
                addHighlight(pos, HighlightType.FAILED);
                reportPooledJob(pos, false);
                continue;
            }
            readyBreaks.add(pos);
        }

        int queued = ChainVeinCompat.queueBreaks(readyBreaks);
        for (int i = 0; i < readyBreaks.size(); i++) {
            BlockPos pos = readyBreaks.get(i);
            boolean accepted = i < queued;
            if (accepted) {
                addHighlight(pos, HighlightType.BREAK);
                setCooldown(pos, ConfigUtils.getBreakCooldown());
            } else {
                addHighlight(pos, HighlightType.FAILED);
            }
            reportPooledJob(pos, accepted);
        }

        if (queued > 0) {
            // 本 tick 不继续依赖这批破坏的动作；后续作业由持续扫描重新产生。
            skipIteration.set(true);
        }
        return attempted;
    }

    @Override
    protected void executeIteration(BlockPos blockPos, AtomicReference<Boolean> skipIteration) {
        // 下落检查
        if (Configs.Placement.FALLING_CHECK.getBooleanValue()
                && ctx.requiredState.getBlock() instanceof FallingBlock) {
            BlockPos downPos = blockPos.below();

            if (FallingBlock.isFree(level.getBlockState(downPos))) {
                MessageUtils.setOverlayMessage(
                        I18n.BLOCK_NO_SUPPORT.getName(ctx.getRequiredBlockName().getString()));
                addHighlight(blockPos, HighlightType.FAILED);
                return;
            } else if (level.getBlockState(downPos) != ctx.schematic.getBlockState(downPos)) {
                MessageUtils.setOverlayMessage(
                        I18n.BLOCK_MISMATCH.getName(ctx.getRequiredBlockName().getString()));
                addHighlight(blockPos, HighlightType.FAILED);
                return;
            }
        }
        Item[] reqItems = action.getRequiredItems(ctx.requiredState.getBlock());
        Direction side = action.getValidSide(level, blockPos);
        if (side == null) {
            addHighlight(blockPos, HighlightType.FAILED);
            return;
        }
        MaterialPreparation.Result switchResult = MaterialPreparation.prepare(player, reqItems);
        if (switchResult != MaterialPreparation.Result.READY) {
            if (switchResult.isWaiting()) {
                enterWaiting(switchResult.waitingReason());
                skipIteration.set(true);
                return;
            }

            // 所有材料来源都确认无法提供物品：标记该材料当前不可用，整桶同类作业随即丢弃；
            // 位置本身不进冷却，等待后续扫描按最新材料表重新发现。
            setCooldown(blockPos, ConfigUtils.getPlaceCooldown());
            excludeMaterial(reqItems);
            addHighlight(blockPos, HighlightType.FAILED);
            return;
        }
        boolean useShift;
        if (action.getShift() == null) {
            useShift =
                    (Implementation.isInteractive(
                                            level.getBlockState(blockPos.relative(side)).getBlock())
                                    && !(action instanceof ClickAction))
                            || Configs.Print.PRINT_FORCED_SNEAK.getBooleanValue();
        } else {
            useShift = action.getShift();
        }
        action.queueAction(blockPos, side, useShift, player);
        Vec3 hitModifier = LitematicaUtils.usePrecisionPlacement(blockPos, ctx.requiredState);
        if (hitModifier != null) {
            ActionManager.INSTANCE.hitModifier = hitModifier;
            ActionManager.INSTANCE.useProtocol = true;
        }
        ActionManager.INSTANCE.setLook(action.getPlayerLook());
        ActionManager.INSTANCE.setNeedWaitModifyLookFromAction(action.getNeedWaitModifyLook());
        boolean needWait = ActionManager.INSTANCE.sendQueue(player).needWaitModifyLook;
        if (needWait) {
            skipIteration.set(true);
            return;
        }
        MissingMaterialTracker.getInstance().recordPlaced(
                reqItems != null && reqItems.length > 0 ? reqItems[0] : null);
        setCooldown(blockPos, ConfigUtils.getPlaceCooldown());
        if (reqItems != null)
            addHighlight(blockPos, HighlightType.PLACE);
        else
            addHighlight(blockPos, HighlightType.ADJUST);
    }

    private void excludeMaterial(Item[] reqItems) {
        if (reqItems != null && reqItems.length > 0 && reqItems[0] != null) {
            MissingMaterialTracker.getInstance()
                    .markUnavailable(reqItems[0], ctx.getRequiredBlockName());
        }
    }

    private record PrintSearchContext(
            boolean breakExtra,
            boolean breakWrong,
            boolean replaceEnabled,
            List<String> replaceRules,
            boolean skipEnabled,
            List<String> skipRules,
            boolean iceForWater,
            boolean chainVeinAvailable,
            MaterialCatalog materials,
            boolean filterEnabled) {
        PrintSearchContext(boolean breakExtra, boolean breakWrong, boolean replaceEnabled,
                           List<String> replaceRules, boolean skipEnabled, List<String> skipRules,
                           boolean iceForWater, boolean chainVeinAvailable) {
            this(breakExtra, breakWrong, replaceEnabled, replaceRules, skipEnabled, skipRules,
                    iceForWater, chainVeinAvailable, MaterialCatalog.EMPTY, false);
        }
    }
}
