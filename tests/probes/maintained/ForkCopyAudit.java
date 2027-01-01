// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from ForkCopyAudit-cedc3b26c0ed. The original is archived in probes/java.
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Fork a real failed support from a circulating A/B pair. Either supply A
 * directly or repair its producer through B. Closing one owner must not
 * clear the other branch's selected graph, exclusions or material goals. */
public final class ForkCopyAudit {
    private enum Stop { NONE, MEMORY, CANCEL, WORK }
    private record Transfer(int step, long ticks, long bytes) {}

    private static GraphRecipe<String> r(String id, String in, int n, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, n)), Map.of(out, 1L));
    }

    private static void verify(GraphStockViewWork<String> view, Map<String, Long> stock, Set<String> excluded,
                               String required) {
        while (!view.step()) {}
        var plan = view.result();
        if (plan == null || !plan.status().executable() || !plan.missingExact().isEmpty()
                || !plan.patternTimes().containsKey(required) || !Collections.disjoint(plan.patternTimes().keySet(), excluded))
            throw new AssertionError("Failed repair through " + required);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        var flow = GraphFixtureRegression.summary(plan.steps(), plan.recipes(), new IdentityHashMap<>());
        for (var e : flow.need().entrySet())
            if (e.getValue().longValueExact() > stock.getOrDefault(e.getKey(), 0L))
                throw new AssertionError("Unfunded " + e.getKey());
        if (flow.delta().get("T").longValueExact() != 1) throw new AssertionError("Wrong output");
    }

    private static Transfer run(int leaves, int banned, int groups, int tried, boolean parentFirst,
                                Transfer reference, Stop stop) {
        var inventory = new LinkedHashMap<String, Long>();
        inventory.put("raw", 120L);
        inventory.put("A", 1L);
        for (int i = 0; i < leaves; i++) inventory.put("s" + i, 1L);
        var stock = Map.copyOf(inventory);
        var recipes = new ArrayList<GraphRecipe<String>>();
        var excluded = new LinkedHashSet<String>();
        for (int i = 0; i < banned; ++i) {
            excluded.add("e" + i);
            recipes.add(r("e" + i, "raw", 1, "T"));
        }
        for (int i = 0; i < groups; ++i) for (int j = 0; j < tried; ++j) {
            String id = "p" + i + "/" + j;
            excluded.add(id);
            recipes.add(r(id, "raw", 1, List.of("A", "B", "T").get(i)));
        }
        recipes.add(r("target", "A", 2, "T"));
        recipes.add(r("back", "B", 1, "A"));
        recipes.add(r("forward", "A", 1, "B"));
        for (int i = 0; i < 4; i++) recipes.add(r("path" + i, i == 0 ? "raw" : "k" + (i - 1), 1, "k" + i));
        for (String out : List.of("A", "B", "T")) recipes.add(r("sub" + out, "k3", 1, out));
        var compiler = new GraphCompiler<>(recipes);
        var b = new PlanningBudget(0, stop == Stop.WORK ? 8 : 10_000_000, 16L << 20, () -> false, System::nanoTime);
        b.reserve(128);
        long pressure = 0;
        try (var rank = GraphSourceRanking.create(compiler, stock, Set.of(), "T", true, b);
             var parent = new GraphStockViewWork<>(compiler, "T", 1, stock, Set.of(), Map.of(), excluded, true,
                     true, CatalystPolicy.MINIMAL, b, 0, GraphStockViewWork.Variant.RANKED, () -> rank)) {
            for (int step = 1; ; step++) {
                if (reference != null && step == reference.step()) {
                    if (stop == Stop.MEMORY) {
                        pressure = b.availableBytes() - 1;
                        b.reserve(pressure);
                    }
                    if (stop == Stop.CANCEL) b.cancel();
                }
                long before = b.threadTicks();
                boolean done = parent.step();
                try (var child = parent.takeFork()) {
                    if (child == null) {
                        if (stop == Stop.MEMORY && step == reference.step()) return null;
                        if (done) throw new AssertionError("No independent repair");
                        continue;
                    }
                    if (stop != Stop.NONE || parent.takeFork() != null) throw new AssertionError("Invalid fork");
                    long ticks = b.threadTicks() - before;
                    if (parentFirst) {
                        verify(parent, stock, excluded, "subB");
                        parent.close();
                        long size = b.reservedBytes() - rank.retainedBytes() - 128;
                        if (size <= 0) throw new AssertionError("Parent released the child");
                        verify(child, stock, excluded, "subA");
                        return new Transfer(step, ticks, size);
                    }
                    verify(child, stock, excluded, "subA");
                    child.close();
                    verify(parent, stock, excluded, "subB");
                    return new Transfer(step, ticks, 0);
                }
            }
        } catch (CancellationException expected) {
            if (stop != Stop.CANCEL) throw expected;
        } catch (PlanningBudget.Exhausted expected) {
            if (stop != Stop.WORK || expected.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw expected;
        } finally {
            b.release(pressure);
            if (b.reservedBytes() != 128) throw new AssertionError("Partial fork leak " + b.reservedBytes());
            b.release(128);
        }
        return null;
    }

    public static void main(String[] args) {
        for (int groups : new int[]{0, 1, 3}) {
            Transfer base = null;
            for (int leaves : new int[]{0, 1, 3, 4, 5, 1024, 2049}) {
                var result = run(leaves, 5, groups, 17, true, null, Stop.NONE);
                if (base == null) base = result;
                // Only opened leaves are copied now. Neither the transfer cost
                // nor retained bytes may grow with unrelated stock.
                if (base.ticks() <= 0 || result.ticks() != base.ticks() || result.bytes() != base.bytes())
                    throw new AssertionError("Copied unrelated stock " + result + " vs " + base);
            }
        }
        var transfer = run(2049, 9, 3, 17, false, null, Stop.NONE);
        for (var stop : List.of(Stop.MEMORY, Stop.CANCEL, Stop.WORK))
            run(2049, 9, 3, 17, false, transfer, stop);
    }
}
