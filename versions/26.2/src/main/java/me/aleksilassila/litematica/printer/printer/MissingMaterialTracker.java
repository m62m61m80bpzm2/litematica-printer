package me.aleksilassila.litematica.printer.printer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/**
 * The material table of the print module: which blocks the in-range part of the
 * schematic still needs, how many of each, and whether the player carries them.
 *
 * <p>Rows are produced by the search workers every round (fast, complete and
 * independent of what the consumer happens to be doing) and merged here on the
 * main thread. Modules without a schematic scan still report ad-hoc entries
 * through {@link #recordMissing(Item, Component)}.</p>
 *
 * <p>All mutating methods run on the client main thread. The HUD reads the
 * immutable {@link Table} snapshot published through a volatile field.</p>
 */
public class MissingMaterialTracker {
    private static final MissingMaterialTracker INSTANCE = new MissingMaterialTracker();

    /** Ad-hoc entries vanish one tick after their last report. */
    private static final int ADHOC_KEEP_GENERATIONS = 2;
    /** A material the consumer failed to use is not retried for this long. */
    private static final int EXCLUSION_KEEP_GENERATIONS = 200;

    /** One material type required by the in-range schematic blocks. */
    public static final class Row {
        public final Item item;
        public final Component displayName;
        /** True when the item is carried (loose or inside a usable shulker box). */
        public final boolean carried;
        private volatile int count;

        public Row(Item item, Component displayName, boolean carried, int count) {
            this.item = item;
            this.displayName = displayName;
            this.carried = carried;
            this.count = count;
        }

        public int count() {
            return count;
        }

        /** Merges one search tile's demand. Only valid before the row is published. */
        public void addCount(int delta) {
            count += delta;
        }

        public Component name() {
            return displayName != null ? displayName
                    : item.getDefaultInstance().getHoverName();
        }
    }

    /** Consumer-side report of a missing material (non-schematic modules). */
    public static class Entry {
        public final Item item;
        public Component displayName;
        public int lastSeenGeneration;
        public int count;

        public Entry(Item item, Component displayName, int generation) {
            this.item = item;
            this.displayName = displayName;
            this.lastSeenGeneration = generation;
        }

        public Entry(Item item) {
            this(item, null, 0);
        }
    }

    private record Table(List<Row> available, List<Row> missing) {
        static final Table EMPTY = new Table(List.of(), List.of());
    }

    private record Exclusion(long expireGeneration, long catalogFingerprint) {}

    private static final Comparator<Row> MOST_DEMANDED_FIRST =
            Comparator.comparingInt(Row::count).reversed();

    private volatile Table table = Table.EMPTY;
    private List<Row> scanRows = List.of();
    private long scanCatalogFingerprint = Long.MIN_VALUE;
    private final Map<Item, Exclusion> exclusions = new HashMap<>();
    private final Map<Item, Entry> adhoc = new ConcurrentHashMap<>();
    private int generation;

    private MissingMaterialTracker() {}

    public static MissingMaterialTracker getInstance() {
        return INSTANCE;
    }

    /** Advances one client tick and expires stale ad-hoc entries and exclusions. */
    public void startCycle() {
        generation++;
        int adhocThreshold = generation - ADHOC_KEEP_GENERATIONS + 1;
        if (!adhoc.isEmpty()) {
            adhoc.values().removeIf(e -> e.lastSeenGeneration < adhocThreshold);
        }
        if (!exclusions.isEmpty()
                && exclusions.values().removeIf(e -> e.expireGeneration() <= generation)) {
            rebuildTable();
        }
    }

    /**
     * Replaces the schematic-derived part of the table. Called once per published
     * search round of the print module.
     *
     * @param fingerprint the {@code MaterialCatalog} fingerprint the round used
     */
    public void publishScan(List<Row> rows, long fingerprint) {
        scanRows = List.copyOf(rows);
        scanCatalogFingerprint = fingerprint;
        // An exclusion only stays while the carried materials are unchanged. Once
        // the player picks up or consumes items the same material may become usable.
        if (!exclusions.isEmpty()) {
            exclusions.values().removeIf(e -> e.catalogFingerprint() != fingerprint);
        }
        rebuildTable();
    }

    /**
     * Drops the schematic-derived rows, e.g. when the print module is switched off.
     * Ad-hoc reports of the other modules are left alone; they expire on their own.
     */
    public void clearScanTable() {
        if (scanRows.isEmpty() && exclusions.isEmpty()) return;
        scanRows = List.of();
        exclusions.clear();
        rebuildTable();
    }

    public boolean hasScanRows() {
        return !scanRows.isEmpty();
    }

    /**
     * The consumer confirmed that {@code item} cannot be used right now (not in
     * the inventory, extraction failed, no hotbar slot). The material is treated as
     * missing until the inventory changes or the exclusion expires.
     */
    public void markUnavailable(Item item, Component displayName) {
        if (item == null || item == Items.AIR) return;
        exclusions.put(item, new Exclusion(
                generation + EXCLUSION_KEEP_GENERATIONS, scanCatalogFingerprint));
        if (!hasScanRow(item)) recordMissing(item, displayName);
        rebuildTable();
    }

    /** Whether jobs needing {@code item} should currently be discarded unseen. */
    public boolean isExcluded(Item item) {
        return item != null && exclusions.containsKey(item);
    }

    /** One in-range position needing {@code item} has been satisfied. */
    public void recordPlaced(Item item) {
        if (item == null) return;
        for (Row row : scanRows) {
            if (row.item == item && row.count > 0) {
                row.count--;
                return;
            }
        }
    }

    /** Ad-hoc report from a module that has no schematic scan of its own. */
    public void recordMissing(Item item, Component displayName) {
        if (item == null || item == Items.AIR) return;
        adhoc.compute(item, (key, existing) -> {
            Entry entry = existing != null ? existing : new Entry(item, displayName, generation);
            entry.displayName = displayName;
            entry.lastSeenGeneration = generation;
            return entry;
        });
    }

    /** Materials the player does not carry, most demanded first. */
    public List<Row> getMissing() {
        List<Row> missing = table.missing();
        if (adhoc.isEmpty()) return missing;
        List<Row> result = new ArrayList<>(missing);
        for (Entry entry : adhoc.values()) {
            if (hasScanRow(entry.item)) continue;
            result.add(new Row(entry.item, entry.displayName, false, 1));
        }
        result.sort(MOST_DEMANDED_FIRST);
        return result;
    }

    /** Materials the player carries and that the in-range schematic still needs. */
    public List<Row> getAvailable() {
        return table.available();
    }

    public boolean hasMissing() {
        return !table.missing().isEmpty() || !adhoc.isEmpty();
    }

    public boolean hasAvailable() {
        return !table.available().isEmpty();
    }

    public int size() {
        return table.missing().size();
    }

    public int getGeneration() {
        return generation;
    }

    public void reset() {
        scanRows = List.of();
        exclusions.clear();
        adhoc.clear();
        table = Table.EMPTY;
    }

    private boolean hasScanRow(Item item) {
        for (Row row : scanRows) {
            if (row.item == item) return true;
        }
        return false;
    }

    private void rebuildTable() {
        if (scanRows.isEmpty()) {
            table = Table.EMPTY;
            return;
        }
        List<Row> available = new ArrayList<>();
        List<Row> missing = new ArrayList<>();
        for (Row row : scanRows) {
            if (row.count <= 0) continue;
            (row.carried && !exclusions.containsKey(row.item) ? available : missing).add(row);
        }
        available.sort(MOST_DEMANDED_FIRST);
        missing.sort(MOST_DEMANDED_FIRST);
        table = new Table(List.copyOf(available), List.copyOf(missing));
    }
}
