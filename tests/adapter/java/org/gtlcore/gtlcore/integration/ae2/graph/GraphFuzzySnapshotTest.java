package org.gtlcore.gtlcore.integration.ae2.graph;

import org.cgse.core.PlanningStatus;
import org.gtlcore.gtlcore.integration.ae2.InventorySnapshot;

import appeng.api.config.FuzzyMode;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import org.cgse.core.PlanningBudget;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Fuzzy stock coverage must yield inside a family without retaining a live iterator. */
final class GraphFuzzySnapshotTest {
    private static final int WIDTH = 8193;

    static void run() {
        discoveryMemory();
        var publisher = new InventorySnapshot.Publisher();
        var potential = new KeyCounter();
        var paper = new ArrayList<AEKey>();
        for (int from = 0; from < WIDTH; from += 3000) {
            var delta = new InventorySnapshot.Changes();
            for (int i = from; i < Math.min(WIDTH, from + 3000); i++) {
                var key = variant(Items.PAPER, i);
                paper.add(key);
                potential.add(key, 1);
                delta.add(key, 1);
            }
            publisher.publish(delta);
        }
        publisher.current().prepare();
        AEKey book = variant(Items.BOOK, 0), extra = variant(Items.PAPER, WIDTH);
        AEKey late = variant(Items.PAPER, WIDTH + 1), lateBook = variant(Items.BOOK, 1);
        List<AEKey> templates = List.of(paper.get(0), book);
        potential.add(variant(Items.STICK, 0), 1);
        var order = new ArrayList<AEKey>();
        for (var entry : potential.findFuzzy(paper.get(0), FuzzyMode.IGNORE_ALL)) order.add(entry.getKey());
        var cold = scan(templates, null, potential, () -> {});
        check(cold.size() == WIDTH && cold.equals(order), "cold capture lost or reordered variants");

        var overlay = new InventorySnapshot.Changes();
        overlay.add(paper.get(0), 0);
        overlay.add(paper.get(1), 0);
        overlay.add(paper.get(1), 7);
        for (int i = 0; i < 520; i++) overlay.add(variant(Items.STICK, i), 1);
        publisher.publish(overlay);
        var frozen = publisher.current();
        var additional = new KeyCounter();
        additional.add(extra, 1);
        additional.add(book, 1);
        var warm = scan(templates, frozen, additional, () -> {
            // Compact the view currently being visited and replace the publisher's
            // head. Neither operation can change the identities in this pass.
            frozen.prepare();
            var delta = new InventorySnapshot.Changes();
            delta.add(late, 1);
            delta.add(lateBook, 1);
            delta.add(paper.get(2), 0);
            publisher.publish(delta);
        });
        var expected = new HashSet<>(paper);
        expected.remove(paper.get(0));
        expected.add(extra);
        expected.add(book);
        check(warm.size() == expected.size() && new HashSet<>(warm).equals(expected), "warm coverage or tombstone mismatch");
        check(warm.get(WIDTH - 1).equals(extra) && warm.get(WIDTH).equals(book), "extra key or empty bucket skipped");
        check(publisher.current().mayHaveChangesSince(frozen, lateBook::equals), "empty bucket insertion went unnoticed");
        publisher.current().prepare();
        check(publisher.current().mayHaveChangesSince(frozen, k -> false), "compaction must request a family check");
        var validated = scan(templates, publisher.current(), null, () -> {});
        expected.remove(extra);
        expected.remove(book);
        expected.remove(paper.get(2));
        expected.add(late);
        expected.add(lateBook);
        check(validated.size() == expected.size() && new HashSet<>(validated).equals(expected), "late validation lost a key");
        System.out.println("GraphFuzzySnapshotTest passed, variants=" + WIDTH + ", cold=" + cold.size() +
                ", warm=" + warm.size() + ", validated=" + validated.size());
    }

    private static void discoveryMemory() {
        AEKey paper = variant(Items.PAPER, 1), book = variant(Items.BOOK, 2);
        var publisher = new InventorySnapshot.Publisher();
        var delta = new InventorySnapshot.Changes();
        delta.add(paper, 1);
        delta.add(book, 2);
        publisher.publish(delta);
        // Two families with one key each cost 2 * (144 + 96). Preserve
        // independent memory held by the caller even on partial admission.
        for (long limit : new long[]{512, 511}) {
            var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, limit, () -> false, System::nanoTime);
            budget.reserve(32);
            for (int attempt = 0; attempt < 2; attempt++) {
                var families = publisher.current().families();
                try {
                    while (!families.prepare(budget::reserve)) budget.compilationCharge(1);
                    check(limit == 512 && budget.reservedBytes() == 512, "cold overlay admission mismatch");
                    var found = new ArrayList<AEKey>();
                    for (var template : List.of(paper, book)) {
                        families.begin(template);
                        while (!families.step((key, count) -> found.add(key))) budget.compilationCharge(1);
                    }
                    check(found.equals(List.of(paper, book)), "late discovery of a second family lost its key");
                } catch (PlanningBudget.Exhausted failure) {
                    check(limit == 511 && failure.limit() == PlanningStatus.Stop.MEMORY_LIMIT &&
                            budget.reservedBytes() == 416, "wrong partial reservation");
                } finally {
                    families.release(budget::release);
                    families.release(budget::release);
                }
                check(budget.reservedBytes() == 32, "discarded discovery overlay charged to the next attempt");
            }
            budget.release(32);
        }
        System.out.println("GraphFuzzySnapshotTest discovery memory passed, limits=512/511, attempts=2");
    }

    private static List<AEKey> scan(List<AEKey> templates, InventorySnapshot inventory, KeyCounter candidates,
                                    Runnable midway) {
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20, () -> false, System::nanoTime);
        var result = new ArrayList<AEKey>();
        var families = Set.of(templates.get(0).getPrimaryKey(), templates.get(1).getPrimaryKey());
        int steps = 0;
        try (var scan = new GtlPatternCatalog.FuzzyScan(templates.iterator(), inventory, candidates, families, budget)) {
            while (!scan.step()) {
                budget.compilationCharge(1);
                if (++steps > 2 * WIDTH) throw new AssertionError("family cursor stalled");
                if (scan.key != null) {
                    result.add(scan.key);
                    if (result.size() == 32) midway.run();
                }
            }
        }
        check(steps >= WIDTH, "bucket consumed without yielding");
        check(budget.peakBytes() < 1024, "unrelated stock allocated a delta index");
        check(budget.reservedBytes() == 0, "temporary overlay reservation leaked");
        return result;
    }

    private static AEKey variant(Item item, int index) {
        var tag = new CompoundTag();
        tag.putInt("variant", index);
        return AEItemKey.of(item, tag);
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
