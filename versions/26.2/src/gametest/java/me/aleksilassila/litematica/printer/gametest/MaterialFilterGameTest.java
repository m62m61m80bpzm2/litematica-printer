package me.aleksilassila.litematica.printer.gametest;

import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.malilib.util.LayerMode;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.SelectionType;
import me.aleksilassila.litematica.printer.gui.ConfigUi;
import me.aleksilassila.litematica.printer.handler.ModuleManager;
import me.aleksilassila.litematica.printer.printer.BlockPosCooldownManager;
import me.aleksilassila.litematica.printer.printer.MissingMaterialTracker;
import me.aleksilassila.litematica.printer.printer.MissingMaterialTracker.Row;
import me.aleksilassila.litematica.printer.printer.inventory.MaterialCatalog;
import me.aleksilassila.litematica.printer.render.MissingMaterialHudRenderer;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.locale.Language;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/**
 * Checks the material table behind "print carried materials only": blocks whose
 * material is not carried never become jobs and never slow the consumer down,
 * while the carried material is printed back to back.
 */
@SuppressWarnings("UnstableApiUsage")
public final class MaterialFilterGameTest implements FabricClientGameTest {
    private static final int MIN_X = -2;
    private static final int MIN_Y = 64;
    private static final int MIN_Z = -3;
    private static final int MAX_X = 6;
    private static final int MAX_Y = 64;
    private static final int MAX_Z = 3;
    /** 63 single-layer positions in XZY scan order: granite first, then stone, then dirt. */
    private static final List<BlockPos> ORDERED = orderedPositions();
    private static final List<BlockPos> GRANITE = ORDERED.subList(0, 30);
    private static final List<BlockPos> STONE = ORDERED.subList(30, 46);
    private static final List<BlockPos> DIRT = ORDERED.subList(46, ORDERED.size());
    private static final int STONE_COUNT = 16;
    /** One placement per tick: the old behaviour needs 46+ ticks to chew through the unavailable jobs first. */
    private static final int COMPLETION_TICK_LIMIT = 60;
    private static final String PRINT_ID = "print";
    private static final Path SHOT_DIR = Path.of("screenshots", "litematica-printer");
    private static final int SHOT_GUI_WIDTH = 1400;
    private static final int SHOT_GUI_HEIGHT = 900;

    @Override
    public void runTest(ClientGameTestContext context) {
        if (GameTestMode.isAnyPerformance() || GameTestMode.isBedrockIntegration()) return;
        for (String mode : new String[] {"quickshulkerStress", "networkFaults",
                "quickshulkerIntegrationOnly", "quickshulkerPacketLoss",
                "quickshulkerLegacyPacketLoss"}) {
            if (Boolean.getBoolean("litematica-printer.gametest." + mode)) return;
        }

        try (TestSingleplayerContext singleplayer = context.worldBuilder().create()) {
            prepareWorld(singleplayer);
            singleplayer.getServer().runCommand("gamemode survival @p");
            // A permissive server reach keeps every fixture position legal.
            singleplayer.getServer().runCommand("attribute @p minecraft:block_interaction_range base set 16");
            singleplayer.getServer().runCommand("tp @p 2.5 64 -4.5");

            context.waitTicks(5);
            singleplayer.getClientLevel().waitForChunksDownload();
            context.waitFor(client -> client.player != null
                    && !client.player.getAbilities().instabuild
                    && client.level != null
                    && client.player.getInventory().countItem(Items.STONE) == STONE_COUNT
                    && client.player.getInventory().getItem(9).is(Items.SHULKER_BOX), 200);

            long[] started = new long[1];
            context.runOnClient(client -> {
                configurePrinter();
                started[0] = ModuleManager.getCurrentHandlerTime();
            });

            context.waitFor(client -> client.level != null
                    && allMatch(client.level::getBlockState, STONE, Blocks.STONE), COMPLETION_TICK_LIMIT);
            long elapsed = context.computeOnClient(client -> ModuleManager.getCurrentHandlerTime()) - started[0];
            context.waitTicks(3);

            context.runOnClient(client -> {
                Function<BlockPos, BlockState> state = client.level::getBlockState;
                if (!allMatch(state, STONE, Blocks.STONE)
                        || anyMatch(state, GRANITE, Blocks.GRANITE)
                        || anyMatch(state, DIRT, Blocks.DIRT)) {
                    throw new AssertionError("Client world disagrees with the expected print result");
                }
            });
            VerifyResult serverState = singleplayer.getServer().computeOnServer(server -> {
                var level = server.overworld();
                var player = server.getPlayerList().getPlayers().getFirst();
                boolean boxedGraniteIntact = player.getInventory().getItem(9)
                        .getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY)
                        .nonEmptyItemCopyStream().allMatch(stack -> stack.is(Items.GRANITE));
                return new VerifyResult(
                        allMatch(level::getBlockState, STONE, Blocks.STONE),
                        !anyMatch(level::getBlockState, GRANITE, Blocks.GRANITE),
                        !anyMatch(level::getBlockState, DIRT, Blocks.DIRT),
                        player.getInventory().countItem(Items.STONE),
                        player.getInventory().countItem(Items.GRANITE),
                        boxedGraniteIntact);
            });

            System.out.println("[MaterialFilter] stone placed within " + elapsed + " ticks, server=" + serverState);

            if (!serverState.stonePlaced() || !serverState.graniteUntouched() || !serverState.dirtUntouched()) {
                throw new AssertionError("Unexpected world state after printing carried materials: " + serverState);
            }
            if (serverState.remainingStone() != 0 || serverState.looseGranite() != 0
                    || !serverState.boxedGraniteIntact()) {
                throw new AssertionError("Materials were not consumed exactly as placed: " + serverState);
            }
            if (elapsed > COMPLETION_TICK_LIMIT / 2) {
                throw new AssertionError("Printing a carried material took " + elapsed
                        + " ticks; unavailable materials still delay the consumer");
            }

            context.runOnClient(client -> verifyLedger(client));

            // Visual review of the material table and of the new config pages.
            captureVisuals(context, singleplayer);
        } finally {
            context.runOnClient(client -> disablePrinter());
        }
    }

    private static void verifyLedger(Minecraft client) {
        MissingMaterialTracker tracker = MissingMaterialTracker.getInstance();
        for (Row row : tracker.getAvailable()) {
            if (row.item == Items.STONE) {
                throw new AssertionError("An exhausted material is still listed as carried: " + row.count());
            }
        }
        requireCount(tracker.getMissing(), Items.GRANITE, GRANITE.size());
        requireCount(tracker.getMissing(), Items.DIRT, DIRT.size());

        // Unavailable materials are filtered by the search: their positions must
        // never reach the consumer's cooldown bookkeeping (cooldown is 40 ticks).
        for (BlockPos pos : GRANITE) {
            if (BlockPosCooldownManager.INSTANCE.isOnCooldown(client.level, PRINT_ID, pos)) {
                throw new AssertionError("An unmaterialized position was attempted by the consumer: " + pos);
            }
        }

        // A consumer-side failure hides the material until the inventory changes.
        tracker.markUnavailable(Items.DIRT, Items.DIRT.getDefaultInstance().getHoverName());
        if (!tracker.isExcluded(Items.DIRT)) {
            throw new AssertionError("markUnavailable did not exclude the material");
        }
        tracker.reset();

        MaterialCatalog empty = MaterialCatalog.capture(client.player);
        if (empty.classify(new Item[]{Items.STONE, Items.DIRT}) != MaterialCatalog.Availability.UNAVAILABLE) {
            throw new AssertionError("An inventory without the item must not offer the material");
        }
        var inventory = client.player.getInventory();
        ItemStack previous = inventory.getItem(20);
        inventory.setItem(20, new ItemStack(Items.STONE, 3));
        try {
            MaterialCatalog restocked = MaterialCatalog.capture(client.player);
            if (restocked.classify(new Item[]{Items.STONE, Items.DIRT}) != MaterialCatalog.Availability.IN_INVENTORY
                    || restocked.fingerprint() == empty.fingerprint()) {
                throw new AssertionError("Picking up a material must change the catalog");
            }
        } finally {
            inventory.setItem(20, previous);
        }
    }

    /**
     * Renders the material table in the player's language, then the new config
     * pages, and restores the client's language and GUI scale afterwards.
     */
    private static void captureVisuals(ClientGameTestContext context, TestSingleplayerContext singleplayer) {
        String previousLanguage = context.computeOnClient(client -> client.options.languageCode);
        int previousScale = context.computeOnClient(client -> client.options.guiScale().get());
        try {
            useLanguage(context, "zh_cn", 2);
            captureHud(context, singleplayer);
            captureConfigPages(context);
        } finally {
            useLanguage(context, previousLanguage, previousScale);
        }
    }

    /**
     * Switching the language reloads all resources behind the vanilla loading
     * overlay, so wait for the reload to finish and the overlay to fade out.
     */
    private static void useLanguage(ClientGameTestContext context, String language, int guiScale) {
        CompletableFuture<Void> reload = context.computeOnClient(client -> {
            client.options.languageCode = language;
            client.getLanguageManager().setSelected(language);
            client.options.guiScale().set(guiScale);
            return client.reloadResourcePacks();
        });
        context.waitFor(client -> reload.isDone(), 600);
        context.runOnClient(client -> reload.join());
        context.waitTicks(40);
    }

    /**
     * Renders the material table while a carried material is still being printed
     * (both sections) and again once only missing materials remain.
     */
    private static void captureHud(ClientGameTestContext context, TestSingleplayerContext singleplayer) {
        // Litematica draws its info HUD renderers only while its rendering toggle is on.
        context.runOnClient(client -> LitematicaVisuals.ENABLE_RENDERING.setBooleanValue(true));
        try {
            // Restocking a carried material brings the "carried" section back next to the missing ones.
            singleplayer.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                player.getInventory().setItem(20, new ItemStack(Items.DIRT, RESTOCKED_DIRT));
                player.inventoryMenu.sendAllDataToRemote();
            });
            context.waitFor(client -> client.player != null
                    && client.player.getInventory().countItem(Items.DIRT) == RESTOCKED_DIRT, 100);
            context.waitFor(client -> hasRow(MissingMaterialTracker.getInstance().getAvailable(), Items.DIRT)
                    && hasRow(MissingMaterialTracker.getInstance().getMissing(), Items.GRANITE), 60);

            // This test runs after other tests have left their worlds: Litematica clears every
            // info HUD renderer on logout, so the table must have re-registered itself.
            // The screenshot uses the window's own size: the HUD is laid out for that size.
            int hudFramesBefore = context.computeOnClient(client ->
                    MissingMaterialHudRenderer.INSTANCE.getRenderedFrames());
            Path mixed = context.takeScreenshot(
                    TestScreenshotOptions.of("material-hud-mixed").withDestinationDir(SHOT_DIR));
            int hudRows = context.computeOnClient(client ->
                    MissingMaterialHudRenderer.INSTANCE.getRenderedRows());
            if (hudRows < 2
                    || context.computeOnClient(client -> MissingMaterialHudRenderer.INSTANCE.getRenderedFrames())
                            <= hudFramesBefore) {
                throw new AssertionError("The material table HUD was not drawn in a frame that shows the world");
            }
            System.out.println("[MaterialFilter] HUD rows drawn in the mixed screenshot: " + hudRows
                    + " table: missing="
                    + context.computeOnClient(client -> describe(MissingMaterialTracker.getInstance().getMissing()))
                    + " carried="
                    + context.computeOnClient(client -> describe(MissingMaterialTracker.getInstance().getAvailable())));

            context.waitFor(client -> client.level != null
                    && countMatch(client.level::getBlockState, DIRT, Blocks.DIRT) == RESTOCKED_DIRT, 100);
            // The server must confirm the placements; a block only the client placed would come back as air.
            context.waitTicks(20);
            int serverDirt = singleplayer.getServer().computeOnServer(server -> {
                var level = server.overworld();
                var player = server.getPlayerList().getPlayers().getFirst();
                return countMatch(level::getBlockState, DIRT, Blocks.DIRT)
                        + 1000 * player.getInventory().countItem(Items.DIRT);
            });
            int clientDirt = context.computeOnClient(client ->
                    countMatch(client.level::getBlockState, DIRT, Blocks.DIRT)
                            + 1000 * client.player.getInventory().countItem(Items.DIRT));
            if (serverDirt != RESTOCKED_DIRT || clientDirt != serverDirt) {
                throw new AssertionError("Restocked material was not placed consistently: client=" + clientDirt
                        + " server=" + serverDirt);
            }
            Path missingOnly = context.takeScreenshot(
                    TestScreenshotOptions.of("material-hud-missing").withDestinationDir(SHOT_DIR));
            System.out.println("[MaterialFilter] restocked dirt confirmed by the server; HUD screenshots: "
                    + mixed + ", " + missingOnly);
        } finally {
            context.runOnClient(client -> LitematicaVisuals.ENABLE_RENDERING.setBooleanValue(false));
        }
    }

    private static final class LitematicaVisuals {
        static final fi.dy.masa.malilib.config.options.ConfigBooleanHotkeyed ENABLE_RENDERING =
                fi.dy.masa.litematica.config.Configs.Visuals.ENABLE_RENDERING;
    }

    private static final int RESTOCKED_DIRT = 6;

    private static boolean hasRow(List<Row> rows, Item item) {
        return rows.stream().anyMatch(row -> row.item == item);
    }

    private static int countMatch(
            Function<BlockPos, BlockState> state, List<BlockPos> positions, Block block) {
        return (int) positions.stream().filter(pos -> state.apply(pos).is(block)).count();
    }

    /** Renders the printing and mining config pages as a player sees them. */
    private static void captureConfigPages(ClientGameTestContext context) {
        context.setScreen(ConfigUi::new);
        context.waitTicks(4);
        context.runOnClient(client -> selectConfigTab(client, ConfigUi.Tab.PRINT));
        context.waitTicks(4);
        Path print = context.takeScreenshot(TestScreenshotOptions.of("config-print")
                .withSize(SHOT_GUI_WIDTH, SHOT_GUI_HEIGHT).withDestinationDir(SHOT_DIR));
        context.runOnClient(client -> selectConfigTab(client, ConfigUi.Tab.MINE));
        context.waitTicks(4);
        Path mine = context.takeScreenshot(TestScreenshotOptions.of("config-mine")
                .withSize(SHOT_GUI_WIDTH, SHOT_GUI_HEIGHT).withDestinationDir(SHOT_DIR));
        context.runOnClient(client -> client.gui.setScreen(null));
        System.out.println("[MaterialFilter] config screenshots: " + print + ", " + mine);
    }

    private static void selectConfigTab(Minecraft client, ConfigUi.Tab tab) {
        if (client.gui.screen() instanceof ConfigUi screen) {
            new ConfigUi.ButtonListener(tab, screen).actionPerformedWithButton(null, 0);
        } else {
            throw new AssertionError("The printer config screen is not open: " + client.gui.screen());
        }
    }

    private static void requireCount(List<Row> rows, Item item, int expected) {
        var match = rows.stream().filter(row -> row.item == item).findFirst();
        if (match.isEmpty() || match.get().count() != expected) {
            throw new AssertionError("Material table row " + item + " should count " + expected
                    + ", table=" + describe(rows));
        }
    }

    private static String describe(List<Row> rows) {
        StringBuilder builder = new StringBuilder("[");
        for (Row row : rows) {
            builder.append(row.item).append("x").append(row.count()).append(' ');
        }
        return builder.append(']').toString();
    }

    private static boolean allMatch(Function<BlockPos, BlockState> state, List<BlockPos> positions, Block block) {
        return !positions.isEmpty() && positions.stream().allMatch(pos -> state.apply(pos).is(block));
    }

    private static boolean anyMatch(Function<BlockPos, BlockState> state, List<BlockPos> positions, Block block) {
        return positions.stream().anyMatch(pos -> state.apply(pos).is(block));
    }

    private static List<BlockPos> orderedPositions() {
        List<BlockPos> positions = new ArrayList<>();
        for (int x = MIN_X; x <= MAX_X; x++) {
            for (int z = MIN_Z; z <= MAX_Z; z++) {
                for (int y = MIN_Y; y <= MAX_Y; y++) {
                    positions.add(new BlockPos(x, y, z));
                }
            }
        }
        return List.copyOf(positions);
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
            for (int x = MIN_X; x <= MAX_X; x++) {
                for (int z = MIN_Z; z <= MAX_Z; z++) {
                    for (int y = 64; y <= 67; y++) {
                        level.setBlockAndUpdate(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState());
                    }
                }
            }
            // Shulker contents stay unavailable while the quick shulker is switched off.
            List<ItemStack> slots = new ArrayList<>(Collections.nCopies(27, ItemStack.EMPTY));
            slots.set(0, new ItemStack(Items.GRANITE, 64));
            ItemStack box = new ItemStack(Items.SHULKER_BOX);
            box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(slots));
            player.getInventory().setItem(9, box);
            player.getInventory().setItem(0, new ItemStack(Items.STONE, STONE_COUNT));
            player.getInventory().setSelectedSlot(0);
            player.inventoryMenu.sendAllDataToRemote();
        });
    }

    private static void configurePrinter() {
        var schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) {
            throw new AssertionError("Litematica schematic world is unavailable");
        }
        for (BlockPos pos : GRANITE) schematic.setBlock(pos, Blocks.GRANITE.defaultBlockState(), 3);
        for (BlockPos pos : STONE) schematic.setBlock(pos, Blocks.STONE.defaultBlockState(), 3);
        for (BlockPos pos : DIRT) schematic.setBlock(pos, Blocks.DIRT.defaultBlockState(), 3);
        TestSchematicRegion.activate(ORDERED.getFirst(), new BlockPos(MAX_X, MAX_Y, MAX_Z));

        DataManager.getRenderLayerRange().setLayerMode(LayerMode.ALL);
        Configs.Core.LAG_CHECK.setBooleanValue(false);
        Configs.Core.WORK_RANGE.setDoubleValue(9.0D);
        Configs.Placement.PRINT_USE_PACKET.setBooleanValue(false);
        Configs.Placement.PLACE_INTERVAL.setIntegerValue(0);
        Configs.Placement.PLACE_BLOCKS_PER_TICK.setIntegerValue(1);
        Configs.Placement.PLACE_COOLDOWN.setIntegerValue(40);
        Configs.Print.PRINT_SELECTION_TYPE.setOptionListValue(SelectionType.LITEMATICA_SELECTION);
        Configs.Print.PRINT_REPLACE.setBooleanValue(false);
        Configs.Print.BREAK_WRONG_BLOCK.setBooleanValue(false);
        Configs.Print.BREAK_EXTRA_BLOCK.setBooleanValue(false);
        Configs.Print.PRINT_SKIP.setBooleanValue(false);
        Configs.Print.USE_QUICK_SHULKER.setBooleanValue(false);
        Configs.Print.MATERIAL_FILTER.setBooleanValue(true);
        Configs.Mine.ENABLED.setBooleanValue(false);
        Configs.Fill.ENABLED.setBooleanValue(false);
        Configs.Fluid.ENABLED.setBooleanValue(false);
        Configs.Bedrock.ENABLED.setBooleanValue(false);
        MissingMaterialTracker.getInstance().reset();
        Configs.Print.ENABLED.setBooleanValue(true);
        ModuleManager.PRINT.resetScanState();
        Configs.Core.WORK_SWITCH.setBooleanValue(true);
    }

    private static void disablePrinter() {
        Configs.Core.WORK_SWITCH.setBooleanValue(false);
        Configs.Print.ENABLED.setBooleanValue(false);
        ModuleManager.PRINT.resetScanState();
        TestSchematicRegion.clear();
        var schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic != null) {
            for (BlockPos pos : ORDERED) schematic.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
        }
    }

    private record VerifyResult(boolean stonePlaced, boolean graniteUntouched, boolean dirtUntouched,
                                int remainingStone, int looseGranite, boolean boxedGraniteIntact) {
    }
}
