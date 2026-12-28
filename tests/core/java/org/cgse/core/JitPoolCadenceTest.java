// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.cgse.core.GraphJobRuntime.Outcome;

/** A rotating deadline must eventually sample a recurring vacancy on an exact shared provider. */
public final class JitPoolCadenceTest implements GraphJobRuntime.Adapter<String> {
    private final Object pool = new Object();
    private final Map<String, Long> stock = new LinkedHashMap<>(), expected = new LinkedHashMap<>();
    private final Map<String, Integer> delay = new LinkedHashMap<>();
    private final Map<Integer, Map<String, Long>> deliveries = new TreeMap<>();
    private final Set<String> seen = new HashSet<>(), paid = new HashSet<>();
    private final GraphPlan<String> plan;
    private final int period, offset;
    private final boolean lazy;
    private int turn, checks, sent, fulfilled;
    private String quote;
    private boolean offered, busy;

    public static void main(String[] args) {
        for (int step = 1; step <= 4; step++) {
            int period = (GraphJobRuntime.PROVIDER_RETRY_TICKS + step - 1) / step;
            for (int offset = 0; offset < period; offset++)
                for (boolean lazy : new boolean[]{true, false})
                    new JitPoolCadenceTest(period, offset, lazy).run(step);
        }
        System.out.println("JitPoolCadenceTest PASS");
    }

    private JitPoolCadenceTest(int period, int offset, boolean lazy) {
        this.period = period;
        this.offset = offset;
        this.lazy = lazy;
        int[] setup = lazy ? new int[]{4, 7, 11, 15} : new int[]{4, 8, 12, 16};
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        var word = new ArrayList<PlanStep>();
        for (int i = 0; i < setup.length; i++) {
            String raw = "raw" + i, prep = "prep" + i, press = "press" + i;
            stock.put(raw, 1L);
            delay.put(prep, setup[i]);
            rules.put(prep, new GraphRecipe<>(prep, prep, List.of(one(raw)), Map.of(prep, 1L)));
            rules.put(press, new GraphRecipe<>(press, press, List.of(one(prep)), Map.of("part", 1L)));
            word.add(new PlanStep.Batch(prep, 1));
            word.add(new PlanStep.Batch(press, 1));
        }
        stock.put("fuel", 1L);
        delay.put("aux", 180);
        rules.put("aux", new GraphRecipe<>("aux", "aux", List.of(one("fuel")), Map.of("aux", 1L)));
        rules.put("join", new GraphRecipe<>("join", "join",
                List.of(new GraphRecipe.Slot<>("part", setup.length), one("aux")), Map.of("out", 1L)));
        word.add(new PlanStep.Batch("aux", 1));
        word.add(new PlanStep.Batch("join", 1));
        plan = new GraphPlan<>("out", 1, false, new PlanStep.Sequence(word), rules, new LinkedHashMap<>(stock),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
    }

    private static GraphRecipe.Slot<String> one(String key) { return new GraphRecipe.Slot<>(key, 1); }

    private void run(int step) {
        var job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        for (turn = 0; turn < 4_000 && !job.finished(); turn++) {
            var ready = deliveries.remove(turn);
            if (ready != null) ready.forEach((key, amount) -> {
                if (key.equals("part")) busy = false;
                JitMachineSimulation.debit(expected, key, amount);
                require(job.accept(key, amount, false) == amount, "rejected receipt");
                stock.merge(key, amount, Math::addExact);
            });
            sent = 0;
            require(job.tick(this, (long) step * turn, 16, () -> 0L) == sent, "unexpected dispatch count");
            require(stock.equals(job.owned()) && expected.equals(job.expected()), "stock diverged");
        }
        require(job.finished() && paid.equals(plan.recipes().keySet()) && fulfilled == 1, "locked out");
        require(!busy && stock.isEmpty() && expected.isEmpty() && deliveries.isEmpty(), "unsettled");
        require(checks <= turn / period + 2 * paid.size(), "excess retry probes");
    }

    @Override public long capacity(GraphRecipe<String> recipe, long requested) {
        JitMachineSimulation.requireRecipe(plan, recipe);
        require(requested == 1, "unexpected lot");
        quote = recipe.id();
        offered = true;
        if (quote.startsWith("press")) {
            checks++;
            seen.add(quote);
            offered = !busy && turn >= 220 && turn % period == offset;
        }
        return offered ? 1 : 0;
    }

    @Override public Object providerPool() {
        return quote.startsWith("press") && (offered || !lazy || seen.size() > 1) ? pool : null;
    }

    @Override public boolean retryOnOutput() { return true; }

    @Override public Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        require(runs == 1 && offered && recipe.id().equals(quote) && paid.add(quote), "invalid acceptance");
        if (quote.startsWith("press")) {
            require(!busy && turn >= 220 && turn % period == offset, "occupied press");
            busy = true;
        }
        var batch = deliveries.computeIfAbsent(turn + delay.getOrDefault(quote, 1), k -> new LinkedHashMap<>());
        JitMachineSimulation.pay(recipe, runs, inputs, stock).forEach((key, amount) -> {
            batch.merge(key, amount, Math::addExact);
            expected.merge(key, amount, Math::addExact);
        });
        offered = false;
        sent++;
        return Outcome.ACCEPTED;
    }

    @Override public long deliver(String key, long count) {
        require(key.equals("out") && count == 1 && ++fulfilled == 1, "invalid delivery");
        JitMachineSimulation.debit(stock, key, count);
        return count;
    }

    @Override public long refund(String key, long count) { throw new AssertionError("unexpected refund"); }

    private void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason + " at " + turn + " vacancy " + offset + "/" + period + " lazy " + lazy);
    }
}
