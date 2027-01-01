// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/** The count solver may recover a different cycle than the first source projection. */
public final class CarrierProjectionTest {
    private static final int N = 8;

    public static void main(String[] args) {
        for (int chains : List.of(1, 6)) for (int turns : List.of(0, 1, 2))
            for (int extra : List.of(0, 1, 3)) for (boolean move : List.of(false, true)) {
                var input = new CarrierProjectionTest(chains, turns, extra, move);
                input.run(false);
                input.run(true);
            }
    }

    private final int chains, extra;
    private final List<GraphRecipe<String>> rows = new ArrayList<>();
    private final Map<String, Long> stock = new LinkedHashMap<>();

    CarrierProjectionTest(int chains, int turns, int extra, boolean move) {
        this.chains = chains;
        this.extra = extra;
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < chains; ++i) {
            String a = "a" + i, b = "b" + i, raw = "raw" + i;
            String carrier = turns == 1 || turns == 2 && i % 2 == 1 ? b : a;
            String part = chains == 1 ? "end" : "part" + i;
            parts.add(part);
            add("ab" + i, List.of(a, raw), b);
            add("ba" + i, List.of(b), a, part);
            add("start" + i, List.of("shared"), carrier);
            stock.put(carrier, 1L);
            stock.put(raw, (long) N);
        }
        if (chains > 1) add("finish", parts, "end");
        if (move) Collections.shuffle(rows, new Random(54723));
        if (extra > 0) stock.put("shared", (long) chains * extra);
    }

    private void add(String id, List<String> in, String... out) {
        var slots = in.stream().map(k -> new GraphRecipe.Slot<>(k, 1)).toList();
        var outputs = new LinkedHashMap<String, Long>();
        for (String key : out) outputs.put(key, 1L);
        rows.add(new GraphRecipe<>(id, id, slots, outputs));
    }

    private CapturedCatalog.Entry<String> capture(GraphRecipe<String> row) {
        var inputs = new ArrayList<Input<String>>();
        for (var k : row.inputs().keySet())
            inputs.add(new Input<>(1, List.of(new Candidate<>(new Amount<>(k, 1), null, false))));
        var outputs = row.outputs().keySet().stream().map(k -> new Amount<>(k, 1)).toList();
        return new CapturedCatalog.Entry<>(row.id(), row.id(), new CapturedRecipe<>(inputs, outputs, false, false));
    }

    private void run(boolean symbolic) {
        var budget = new PlanningBudget(0, 200_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var policy = new CatalystPolicy(4, 3);
        var graph = symbolic ? null : new GraphPlanner<>(new GraphCompiler<>(rows))
                .begin("end", N, stock, true, true, budget).catalysts(policy);
        var live = symbolic ? new CapturedCatalog<>(rows.stream().map(this::capture).toList())
                .begin("end", N, stock, true, true, budget).catalysts(policy) : null;
        try {
            long version = 0;
            boolean funded = false;
            while (true) {
                boolean done = symbolic ? live.step() : graph.step();
                var update = symbolic ? live.latest() : graph.latest();
                if (update.revision() != version) {
                    version = update.revision();
                    var plan = update.plan();
                    if (funded || plan != null && plan.status().executable()) {
                        replay(plan);
                        funded = true;
                    }
                }
                if (done) break;
            }
            var result = symbolic ? live.result().plan() : graph.result();
            replay(result);
            check(funded, "no publication");
            check(result.initial().getOrDefault("shared", 0L) == (long) extra * chains,
                    "lost lanes for " + stock + " symbolic=" + symbolic + " result=" + result.initial());
            for (var key : stock.keySet()) if (key.startsWith("a") || key.startsWith("b"))
                check(result.seeds().getOrDefault(key, 0L) == 1L + extra, "missing working stock " + key);
        } finally {
            if (symbolic) live.close();
            else graph.close();
            check(budget.reservedBytes() == 0, "leak");
        }
    }

    private void replay(GraphPlan<String> plan) {
        check(plan != null && plan.status().executable() && plan.missingExact().isEmpty(), "lost payment");
        var local = new HashMap<>(plan.initial());
        local.forEach((key, n) -> check(n <= stock.getOrDefault(key, 0L), "overdraft"));
        var cursor = new PlanCursor(plan.steps());
        while (cursor.current() != null) {
            var batch = cursor.current();
            var recipe = plan.recipes().get(batch.recipe());
            check(batch.runs() <= N, "overproduction");
            for (long i = 0; i < batch.runs(); i++) {
                recipe.inputs().forEach((k, n) -> check(local.merge(k, -n, Math::addExact) >= 0, "underflow"));
                recipe.outputs().forEach((k, n) -> local.merge(k, n, Math::addExact));
            }
            cursor.dispatched(batch.runs());
        }
        check(local.getOrDefault("end", 0L) == N, "delivery");
        plan.seeds().forEach((k, n) -> check(local.getOrDefault(k, 0L) >= n, "unrestored"));
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
