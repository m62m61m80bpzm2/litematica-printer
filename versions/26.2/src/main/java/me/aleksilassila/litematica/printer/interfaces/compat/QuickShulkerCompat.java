package me.aleksilassila.litematica.printer.interfaces.compat;

import java.util.Set;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.ShulkerSource;
import me.aleksilassila.litematica.printer.utils.ModUtils;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * Single optional-dependency boundary for all Quick Shulker material access.
 * Protocol selection is intentionally hidden from printer business logic.
 */
public final class QuickShulkerCompat {
    private static Path selectedPath = Path.UNRESOLVED;

    private QuickShulkerCompat() {
    }

    /** Selects one Quick Shulker implementation for the lifetime of this play connection. */
    public static void onPlayJoin() {
        QuickShulkerDirectBridge.reset();
        QuickShulkerLegacySession.reset();
        selectedPath = QuickShulkerDirectBridge.isAvailable()
                ? Path.DIRECT
                : Path.LEGACY;
    }

    public static void onDisconnect() {
        selectedPath = Path.UNRESOLVED;
        QuickShulkerDirectBridge.reset();
        QuickShulkerLegacySession.reset();
    }

    public static boolean requestShulkerItem(LocalPlayer player, Item[] items) {
        if (!Configs.Print.USE_QUICK_SHULKER.getBooleanValue()
                || player == null || items == null || items.length == 0
                || isBusy() || getCooldown() > 0) {
            return false;
        }

        ShulkerSource source = (ShulkerSource) Configs.Print.SHULKER_SOURCE.getOptionListValue();
        return switch (source) {
            case TAKE_IT_OUT -> TakeItOutCompat.tryExtract(player, items);
            case PLUGIN -> QuickShulkerLegacySession.request(player, items, source);
            case MOD -> switch (selectedPath()) {
                case DIRECT -> QuickShulkerDirectBridge.request(player, items);
                case LEGACY -> QuickShulkerLegacySession.request(player, items, source);
                case UNRESOLVED -> false;
            };
        };
    }

    /**
     * Whether a configured shulker source can actually be reached right now.
     * Boxes whose content cannot be extracted must not count as "carried" material.
     */
    public static boolean isSourceUsable() {
        ShulkerSource source = (ShulkerSource) Configs.Print.SHULKER_SOURCE.getOptionListValue();
        return switch (source) {
            case TAKE_IT_OUT -> ModUtils.isTakeItOutLoaded();
            case PLUGIN -> true;
            case MOD -> ModUtils.isQuickShulkerLoaded();
        };
    }

    /**
     * Adds every item type stored inside the shulker boxes the player carries.
     * Main thread only; the caller publishes the resulting set as an immutable snapshot.
     */
    public static void collectShulkerItemTypes(Inventory inventory, Set<Item> out) {
        for (int slot = 0, size = QuickShulkerInventory.storageSize(inventory);
                slot < size; slot++) {
            ItemStack box = inventory.getItem(slot);
            if (!QuickShulkerInventory.isSingleShulker(box)) continue;
            for (ItemStack stored : QuickShulkerInventory.contents(box)) {
                if (!stored.isEmpty()) out.add(stored.getItem());
            }
        }
    }

    public static void tick() {
        QuickShulkerDirectBridge.tick();
        QuickShulkerLegacySession.tick();
    }

    public static boolean isBusy() {
        return QuickShulkerDirectBridge.isBusy() || QuickShulkerLegacySession.isBusy();
    }

    public static int getCooldown() {
        return Math.max(QuickShulkerDirectBridge.cooldown(),
                QuickShulkerLegacySession.cooldown());
    }

    public static boolean captureLegacyScreen(AbstractContainerScreen<?> screen) {
        return QuickShulkerLegacySession.captureScreen(screen);
    }

    /** The player inventory may still contain predicted clicks after the menu closed. */
    public static boolean isInventoryReserved() {
        return QuickShulkerLegacySession.isBusy();
    }

    public static void handleLegacyContainerContent(int menuId) {
        QuickShulkerLegacySession.handleContainerContent(menuId);
    }

    private static Path selectedPath() {
        if (selectedPath == Path.UNRESOLVED) onPlayJoin();
        return selectedPath;
    }

    private enum Path {
        UNRESOLVED,
        DIRECT,
        LEGACY
    }
}
