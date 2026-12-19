package me.aleksilassila.litematica.printer.gametest;

import fi.dy.masa.malilib.util.LayerMode;
import fi.dy.masa.malilib.util.restrictions.UsageRestriction;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.selection.AreaSelection;
import fi.dy.masa.litematica.selection.Box;
import fi.dy.masa.litematica.selection.SelectionMode;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.AreaSelectionType;
import me.aleksilassila.litematica.printer.handler.ModuleManager;
import me.aleksilassila.litematica.printer.printer.BlockBreaker;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Exercises the mine mode end to end on an integrated server: whitelist
 * filtering, automatic tool selection, and the ghost-block guarantee of breaking
 * through vanilla's block state prediction. A GameTest-only server mixin drops
 * the concluding packet of one block, the same situation as a server that
 * silently ignores a break; the client must restore that block by itself.
 */
@SuppressWarnings("UnstableApiUsage")
public final class MineGameTest implements FabricClientGameTest {
    private static final int Y = 64;
    private static final List<BlockPos> DIRT = column(0, Blocks.DIRT);
    private static final List<BlockPos> STONE = column(1, Blocks.STONE);
    private static final List<BlockPos> PLANKS = column(2, Blocks.OAK_PLANKS);
    private static final List<BlockPos> SAND = column(3, Blocks.SAND);
    private static final List<BlockPos> NETHERRACK = column(4, Blocks.NETHERRACK);
    private static final List<BlockPos> ALL;
    static {
        List<BlockPos> all = new java.util.ArrayList<>();
        all.addAll(DIRT);
        all.addAll(STONE);
        all.addAll(PLANKS);
        all.addAll(SAND);
        all.addAll(NETHERRACK);
        ALL = List.copyOf(all);
    }
    /** The block whose concluding STOP_DESTROY_BLOCK packet never reaches the server. */
    private static final BlockPos GHOST_CANDIDATE = STONE.get(2);

    private static volatile @Nullable BlockPos droppedStopTarget;
    private static final AtomicInteger DROPPED_STOPS = new AtomicInteger();

    /** Called by {@code MineStopDropMixin} on the server thread. */
    public static boolean dropStop(ServerboundPlayerActionPacket packet) {
        BlockPos target = droppedStopTarget;
        if (target == null || packet.getAction() != Action.STOP_DESTROY_BLOCK
                || !target.equals(packet.getPos())) {
            return false;
        }
        DROPPED_STOPS.incrementAndGet();
        return true;
    }

    private static int droppedStops() {
        return DROPPED_STOPS.get();
    }

    @Override
    public void runTest(ClientGameTestContext context) {
        if (GameTestMode.isAnyPerformance() || GameTestMode.isBedrockIntegration()) return;
        for (String mode : new String[] {"quickshulkerStress", "networkFaults",
                "quickshulkerIntegrationOnly", "quickshulkerPacketLoss",
                "quickshulkerLegacyPacketLoss"}) {
            if (Boolean.getBoolean("litematica-printer.gametest." + mode)) return;
        }
        droppedStopTarget = null;
        DROPPED_STOPS.set(0);

        try (TestSingleplayerContext singleplayer = context.worldBuilder().create()) {
            prepareWorld(singleplayer);
            singleplayer.getServer().runCommand("gamemode survival @p");
            singleplayer.getServer().runCommand("attribute @p minecraft:block_interaction_range base set 16");
            singleplayer.getServer().runCommand("tp @p 2.5 64 -3.5");

            context.waitTicks(5);
            singleplayer.getClientLevel().waitForChunksDownload();
            context.waitFor(client -> client.player != null
                    && !client.player.getAbilities().instabuild
                    && client.level != null
                    && client.player.getMainHandItem().is(Items.DIAMOND_PICKAXE)
                    && matchesFixture(client.level::getBlockState, ALL), 200);

            // Phase 1: the whitelist restricts mining to dirt, dug with the shovel.
            context.runOnClient(client -> configureMining(UsageRestriction.ListType.WHITELIST));
            context.waitFor(client -> client.level != null
                    && allMatch(client.level::getBlockState, DIRT, Blocks.AIR), 300);
            context.waitTicks(20);

            WorldState clientState = context.computeOnClient(client ->
                    snapshot(client.level::getBlockState, ALL, client.player.getInventory()));
            WorldState serverState = singleplayer.getServer().computeOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                return snapshot(server.overworld()::getBlockState, ALL, player.getInventory());
            });
            System.out.println("[Mine] whitelist phase: client=" + clientState + " server=" + serverState);
            requireWhitelistPhase(clientState);
            requireWhitelistPhase(serverState);

            // Phase 2: everything is mined while the server "loses" the concluding
            // packet of one stone block. The client must bring that block back.
            int stopsBefore = droppedStops();
            context.runOnClient(client -> {
                droppedStopTarget = GHOST_CANDIDATE;
                Configs.Mine.MINE_LIMIT.setOptionListValue(UsageRestriction.ListType.NONE);
                ModuleManager.MINE.resetScanState();
            });
            context.waitFor(client -> droppedStops() > stopsBefore
                    && client.level != null
                    && client.level.getBlockState(GHOST_CANDIDATE).is(Blocks.STONE), 600);
            context.waitFor(client -> client.level != null
                    && allMatch(client.level::getBlockState, except(ALL, GHOST_CANDIDATE), Blocks.AIR), 600);
            // While the server keeps rejecting, every retry briefly predicts the block away
            // before its acknowledgement restores it. Stop re-attempting the block and let
            // the last acknowledgement settle: what remains must agree with the server.
            context.runOnClient(client -> {
                Configs.Mine.MINE_LIMIT.setOptionListValue(UsageRestriction.ListType.BLACKLIST);
                Configs.Mine.MINE_BLACKLIST.setStrings(List.of("minecraft:stone"));
                ModuleManager.MINE.resetScanState();
            });
            context.waitTicks(10);

            WorldState ghostClient = context.computeOnClient(client ->
                    snapshot(client.level::getBlockState, ALL, client.player.getInventory()));
            WorldState ghostServer = singleplayer.getServer().computeOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                return snapshot(server.overworld()::getBlockState, ALL, player.getInventory());
            });
            int drops = droppedStops() - stopsBefore;
            System.out.println("[Mine] dropped-stop phase: dropped=" + drops
                    + " client=" + ghostClient + " server=" + ghostServer);
            requireDroppedStopPhase(ghostClient, drops);
            requireDroppedStopPhase(ghostServer, drops);

            // Phase 3: once the server accepts the packet again the block is mined normally.
            context.runOnClient(client -> {
                droppedStopTarget = null;
                Configs.Mine.MINE_LIMIT.setOptionListValue(UsageRestriction.ListType.NONE);
                ModuleManager.MINE.resetScanState();
            });
            context.waitFor(client -> client.level != null
                    && allMatch(client.level::getBlockState, ALL, Blocks.AIR), 600);
            context.waitTicks(10);
            context.runOnClient(client -> {
                if (BlockBreaker.isBreaking()) {
                    throw new AssertionError("A break is still in progress after the selection was mined");
                }
                allMatch(client.level::getBlockState, ALL, Blocks.AIR);
            });
            singleplayer.getServer().runOnServer(server -> {
                var level = server.overworld();
                allMatch(level::getBlockState, ALL, Blocks.AIR);
                if (level.getBlockState(GHOST_CANDIDATE).is(Blocks.STONE)) {
                    throw new AssertionError("Server still holds the ghost candidate");
                }
            });
            System.out.println("[Mine] PASS whitelist, auto tool, dropped-stop recovery, "
                    + "server/client agreement; dropped=" + drops);
        } finally {
            droppedStopTarget = null;
            context.runOnClient(client -> disableMining());
        }
    }

    private static void requireWhitelistPhase(WorldState state) {
        if (!allMatch(state::at, DIRT, Blocks.AIR)
                || !allMatch(state::at, STONE, Blocks.STONE)
                || !allMatch(state::at, PLANKS, Blocks.OAK_PLANKS)
                || !allMatch(state::at, SAND, Blocks.SAND)
                || !allMatch(state::at, NETHERRACK, Blocks.NETHERRACK)) {
            throw new AssertionError("Whitelist mining changed blocks outside the list: " + state);
        }
        ItemStack pickaxe = state.stack(0);
        ItemStack shovel = state.stack(1);
        ItemStack axe = state.stack(2);
        if (shovel.getDamageValue() < DIRT.size() || pickaxe.getDamageValue() != 0
                || axe.getDamageValue() != 0) {
            throw new AssertionError("Mining did not use the fastest tool per block: " + state.toolSummary());
        }
    }

    private static void requireDroppedStopPhase(WorldState state, int drops) {
        if (drops < 1) {
            throw new AssertionError("The dropped STOP packet scenario was never exercised");
        }
        if (!allMatch(state::at, except(ALL, GHOST_CANDIDATE), Blocks.AIR)
                || !state.at(GHOST_CANDIDATE).is(Blocks.STONE)) {
            throw new AssertionError("Client and server disagree after a lost break packet: " + state);
        }
    }

    private static List<BlockPos> except(List<BlockPos> positions, BlockPos excluded) {
        return positions.stream().filter(pos -> !pos.equals(excluded)).toList();
    }

    private static List<BlockPos> column(int x, Block block) {
        return List.of(new BlockPos(x, Y, -1), new BlockPos(x, Y, 0), new BlockPos(x, Y, 1));
    }

    private static boolean matchesFixture(Function<BlockPos, BlockState> state, List<BlockPos> positions) {
        for (BlockPos pos : positions) {
            Block expected = fixtureBlock(pos);
            if (!state.apply(pos).is(expected)) return false;
        }
        return true;
    }

    private static Block fixtureBlock(BlockPos pos) {
        if (DIRT.contains(pos)) return Blocks.DIRT;
        if (STONE.contains(pos)) return Blocks.STONE;
        if (PLANKS.contains(pos)) return Blocks.OAK_PLANKS;
        if (SAND.contains(pos)) return Blocks.SAND;
        return Blocks.NETHERRACK;
    }

    private static boolean allMatch(Function<BlockPos, BlockState> state, List<BlockPos> positions, Block block) {
        return !positions.isEmpty() && positions.stream().allMatch(pos -> state.apply(pos).is(block));
    }

    private static WorldState snapshot(Function<BlockPos, BlockState> state, List<BlockPos> positions,
                                       net.minecraft.world.entity.player.Inventory inventory) {
        return new WorldState(positions.stream().map(state::apply).toList(),
                positions,
                new ItemStack[]{
                        inventory.getItem(0).copy(), inventory.getItem(1).copy(),
                        inventory.getItem(2).copy(), inventory.getItem(3).copy()});
    }

    private static void prepareWorld(TestSingleplayerContext singleplayer) {
        singleplayer.getServer().runOnServer(server -> {
            var level = server.overworld();
            var player = server.getPlayerList().getPlayers().getFirst();
            player.getInventory().clearContent();
            for (int x = -3; x <= 7; x++) {
                for (int z = -5; z <= 5; z++) {
                    level.setBlockAndUpdate(new BlockPos(x, 63, z), Blocks.COBBLESTONE.defaultBlockState());
                }
            }
            for (int x = -1; x <= 5; x++) {
                for (int z = -2; z <= 2; z++) {
                    for (int y = Y; y <= Y + 3; y++) {
                        level.setBlockAndUpdate(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState());
                    }
                }
            }
            for (BlockPos pos : ALL) {
                level.setBlockAndUpdate(pos, fixtureBlock(pos).defaultBlockState());
            }
            player.getInventory().setItem(0, new ItemStack(Items.DIAMOND_PICKAXE));
            player.getInventory().setItem(1, new ItemStack(Items.DIAMOND_SHOVEL));
            player.getInventory().setItem(2, new ItemStack(Items.DIAMOND_AXE));
            player.getInventory().setItem(3, new ItemStack(Items.DIAMOND_SWORD));
            player.getInventory().setSelectedSlot(0);
            player.inventoryMenu.sendAllDataToRemote();
        });
    }

    private static void configureMining(UsageRestriction.ListType limit) {
        var selectionManager = DataManager.getSelectionManager();
        if (selectionManager.getSelectionMode() != SelectionMode.SIMPLE) {
            selectionManager.switchSelectionMode();
        }
        AreaSelection selection = DataManager.getSimpleArea();
        Box box = selection.getSubRegionBox(selection.getName());
        if (box == null) box = selection.getSelectedSubRegionBox();
        if (box == null) {
            throw new AssertionError("Litematica simple selection has no box");
        }
        box.setPos1(ALL.getFirst());
        box.setPos2(ALL.getLast());
        DataManager.getRenderLayerRange().setLayerMode(LayerMode.ALL);

        Configs.Core.LAG_CHECK.setBooleanValue(false);
        // 20 blocks of range selects the slow (one second) material table cadence.
        Configs.Core.WORK_RANGE.setDoubleValue(20.0D);
        Configs.Mine.MINE_SELECTION_TYPE.setOptionListValue(AreaSelectionType.ALL);
        Configs.Mine.MINE_INTERVAL.setIntegerValue(0);
        Configs.Mine.MINE_BLOCKS_PER_TICK.setIntegerValue(8);
        Configs.Mine.MINE_COOLDOWN.setIntegerValue(2);
        Configs.Mine.MINE_AUTO_TOOL.setBooleanValue(true);
        Configs.Mine.MINE_INSTANT_BREAK.setBooleanValue(false);
        Configs.Mine.MINE_PROGRESS_THRESHOLD.setIntegerValue(100);
        Configs.Mine.MINE_CHECK_HARDNESS.setBooleanValue(true);
        Configs.Mine.MINE_LIMIT.setOptionListValue(limit);
        Configs.Mine.MINE_WHITELIST.setStrings(List.of("minecraft:dirt"));
        Configs.Mine.MINE_BLACKLIST.setStrings(List.of());
        Configs.Print.ENABLED.setBooleanValue(false);
        Configs.Fill.ENABLED.setBooleanValue(false);
        Configs.Fluid.ENABLED.setBooleanValue(false);
        Configs.Bedrock.ENABLED.setBooleanValue(false);
        Configs.Mine.ENABLED.setBooleanValue(true);
        ModuleManager.MINE.resetScanState();
        Configs.Core.WORK_SWITCH.setBooleanValue(true);
    }

    private static void disableMining() {
        Configs.Core.WORK_SWITCH.setBooleanValue(false);
        Configs.Mine.ENABLED.setBooleanValue(false);
        ModuleManager.MINE.resetScanState();
    }

    private record WorldState(List<BlockState> states, List<BlockPos> positions, ItemStack[] tools) {
        BlockState at(BlockPos pos) {
            return states.get(positions.indexOf(pos));
        }

        ItemStack stack(int slot) {
            return tools[slot];
        }

        String toolSummary() {
            StringBuilder builder = new StringBuilder();
            for (ItemStack stack : tools) {
                builder.append(stack).append(" damage=").append(stack.getDamageValue()).append("; ");
            }
            return builder.toString();
        }

        @Override
        public String toString() {
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < positions.size(); i++) {
                if (!states.get(i).isAir()) {
                    builder.append(positions.get(i)).append('=').append(states.get(i).getBlock()).append(' ');
                }
            }
            return builder.append('|').append(toolSummary()).toString();
        }
    }
}
