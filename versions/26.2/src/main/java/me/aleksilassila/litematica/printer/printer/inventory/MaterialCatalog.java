package me.aleksilassila.litematica.printer.printer.inventory;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.interfaces.compat.QuickShulkerCompat;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

/**
 * Immutable snapshot of the materials the printer may use, captured on the main
 * thread once per search round and read concurrently by the worker threads.
 *
 * <p>The snapshot answers one question for every missing schematic block: is the
 * item needed to place it carried by the player, either loose in the inventory or
 * stored inside a carried shulker box? Positions whose material is missing never
 * become print jobs, so they cannot slow the consumer down.</p>
 */
public final class MaterialCatalog {
    public enum Availability {
        /** No item is needed at all (state adjustment, break-only action). */
        NONE_REQUIRED,
        /** Carried loose in the inventory. */
        IN_INVENTORY,
        /** Only available inside a carried shulker box. */
        IN_SHULKER,
        /** Not carried anywhere. */
        UNAVAILABLE
    }

    public static final MaterialCatalog EMPTY =
            new MaterialCatalog(Set.of(), Set.of(), false, 0L);

    private final Set<Item> inventoryItems;
    private final Set<Item> shulkerItems;
    private final boolean unrestricted;
    private final long fingerprint;

    private MaterialCatalog(
            Set<Item> inventoryItems,
            Set<Item> shulkerItems,
            boolean unrestricted,
            long fingerprint) {
        this.inventoryItems = Collections.unmodifiableSet(inventoryItems);
        this.shulkerItems = Collections.unmodifiableSet(shulkerItems);
        this.unrestricted = unrestricted;
        this.fingerprint = fingerprint;
    }

    /** Main thread only. Call once per search round, not per block. */
    public static MaterialCatalog capture(@Nullable LocalPlayer player) {
        if (player == null) return EMPTY;

        Set<Item> inventory = new HashSet<>();
        Set<Item> shulker = new HashSet<>();
        Inventory playerInventory = player.getInventory();
        int size = playerInventory.getContainerSize();
        for (int slot = 0; slot < size; slot++) {
            ItemStack stack = playerInventory.getItem(slot);
            if (!stack.isEmpty()) inventory.add(stack.getItem());
        }
        // Shulker contents only count when the printer can actually extract them.
        if (Configs.Print.USE_QUICK_SHULKER.getBooleanValue()
                && QuickShulkerCompat.isSourceUsable()) {
            QuickShulkerCompat.collectShulkerItemTypes(playerInventory, shulker);
        }

        boolean unrestricted = PlayerUtils.getAbilities(player).instabuild;
        return new MaterialCatalog(inventory, shulker, unrestricted,
                fingerprint(inventory, shulker));
    }

    /**
     * Order-independent signature of the carried item types. Two catalogs with the
     * same fingerprint offer exactly the same materials, so the consumer can tell
     * whether a failed material request may succeed on a later retry.
     */
    private static long fingerprint(Set<Item> inventory, Set<Item> shulker) {
        long hash = 1L;
        for (Item item : inventory) hash = 31L * hash + System.identityHashCode(item);
        for (Item item : shulker) hash = 31L * hash + System.identityHashCode(item);
        return hash;
    }

    public Availability classify(@Nullable Item[] items) {
        if (items == null || items.length == 0) return Availability.NONE_REQUIRED;
        boolean any = false;
        for (Item item : items) {
            if (item == null) continue;
            any = true;
            if (inventoryItems.contains(item)) return Availability.IN_INVENTORY;
        }
        if (!any) return Availability.NONE_REQUIRED;
        // Creative players pick any item straight into their hand.
        if (unrestricted) return Availability.IN_INVENTORY;
        for (Item item : items) {
            if (item != null && shulkerItems.contains(item)) return Availability.IN_SHULKER;
        }
        return Availability.UNAVAILABLE;
    }

    public boolean isUnrestricted() {
        return unrestricted;
    }

    /** The first item of {@code items} that is carried, or null when none is. */
    @Nullable
    public Item firstAvailable(Item[] items) {
        if (items == null) return null;
        for (Item item : items) {
            if (item != null && inventoryItems.contains(item)) return item;
        }
        for (Item item : items) {
            if (item != null && shulkerItems.contains(item)) return item;
        }
        return unrestricted && items[0] != null ? items[0] : null;
    }

    public long fingerprint() {
        return fingerprint;
    }

    public boolean sameMaterials(MaterialCatalog other) {
        return this.fingerprint == other.fingerprint;
    }
}
