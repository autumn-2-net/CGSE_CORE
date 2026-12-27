// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongSupplier;
import static org.cgse.core.CapturedRecipe.*;

/** A competing memory account may exhaust all workspace for support source annotations. */
public final class CapturedSourcePressureTest {
    static class Clock implements LongSupplier {
        final int cut;
        final StackWalker walker = StackWalker.getInstance();
        PlanningBudget budget;
        int deepest;
        boolean fired;
        long held;
        boolean unpaid;
        Clock(String id) {
            cut = id.equals("control") ? Integer.MAX_VALUE : id.equals("option") ? 2 : 1;
            unpaid = id.equals("unpaid");
        }
        public long getAsLong() {
            if (!fired && budget != null && budget.searchWork() > 0 && budget.diagnostics().contains("missing_preview@")) {
                int depth = walker.walk(frames -> (int)frames.filter(f -> f.getMethodName().equals("checkedPreview") &&
                        f.getClassName().contains("CapturedCatalog$")).count());
                deepest = Math.max(deepest, depth);
                fired = depth >= cut;
                if (fired && !unpaid) {
                    held = budget.availableBytes();
                    budget.reserve(held);
                }
            }
            return fired && unpaid ? 1_000_001L : 1L;
        }
    }

    private static Candidate<String> item(String key, long count) {
        return new Candidate<>(new Amount<>(key, count), null, false);
    }
    private static Input<String> fixed(String key, long count) {
        return new Input<>(1, List.of(item(key, count)), InputMode.INDIVISIBLE);
    }
    @SafeVarargs
    private static CapturedCatalog.Entry<String> recipe(String id, String output, Input<String>... inputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(List.of(inputs),
                List.of(new Amount<>(output, 1)), false, false));
    }

    static void run(String id) {
        boolean preserve = id.equals("guard");
        var clock = new Clock(id);
        var b = new PlanningBudget(1, 24_000, 4_000_000, 8192, 64L << 20, () -> false, clock, true);
        clock.budget = b;
        var candidates = new ArrayList<Candidate<String>>();
        var stock = new LinkedHashMap<String,Long>();
        stock.put("B",5L); stock.put("C",3L);
        for(int i=0;i<2048;i++) {
            String key = "token:" + i;
            candidates.add(item(key,1)); stock.put(key,1L);
        }
        var goal = recipe("goal", "P", fixed("A", 4), fixed("B", 3), fixed("C", 2),
                new Input<>(1, candidates, InputMode.INDIVISIBLE));
        var rows = List.of(goal, recipe("b2a", "A", fixed("B",1)), recipe("c2a", "A", fixed("C",1)));
        var catalog = new CapturedCatalog<>(rows);
        try (var work = catalog.begin("P", 1, stock, preserve, true, b).conditionalPreviews(true)) {
            GraphPlan<String> plan;
            try {
                while (!work.step()) {}
                plan = work.result().plan();
            } catch (PlanningBudget.Exhausted stop) {
                if (!clock.fired || stop.limit() != (clock.unpaid ? PlanningBudget.Limit.TIMEOUT :
                        PlanningBudget.Limit.MEMORY_LIMIT)) throw stop;
                plan = work.limited(stop).plan();
            }
            System.out.println(id + " depth=" + clock.deepest + " fired=" + clock.fired +
                    " result=" + plan.result() + " missing=" + plan.missingExact() + " options=" + plan.alternatives().size() +
                    " work=" + b.searchWork() + "/" + b.compilationWork() + " notes=" + b.diagnostics());
            if (clock.deepest < Math.min(clock.cut, 2)) throw new AssertionError("did not visit requested support step");
            if (plan.feasible()) throw new AssertionError("insufficient B+C");
            if (preserve || id.equals("unpaid")) {
                if (!plan.missingExact().isEmpty()) throw new AssertionError("escaped before validation");
                return;
            }
            if (!plan.conditionalPreview() || !plan.missingExact().values().stream().reduce(BigInteger.ZERO,BigInteger::add).equals(BigInteger.ONE))
                throw new AssertionError("lost one-unit supplied witness");
            if (plan.alternatives().size() != 1)
                throw new AssertionError("unexpected option frontier");
            PlanVerifier.verify(plan.fundedForVerification());
            var alt = plan.alternatives().get(0);
            System.out.println("alternative=" + alt.result() + " bill=" + alt.missingExact() + " initial=" + alt.initialExact());
            // The selected C route uses two c2a and two b2a. The earlier
            // all-b2a route needs seven B, leaving two to buy. Check actual
            // physical debt, not a one-item optimum applied to every option.
            if (!plan.missingExact().equals(Map.of("C", BigInteger.ONE)) ||
                    !alt.conditionalPreview() || alt.missingExact().isEmpty() ||
                    alt.missingExact().equals(plan.missingExact()))
                throw new AssertionError("not two distinct supplied words");
            for (var word : List.of(plan, alt)) {
                var debt = new LinkedHashMap<String,BigInteger>();
                for (var input : word.initialExact().entrySet()) {
                    var gap = input.getValue().subtract(BigInteger.valueOf(stock.getOrDefault(input.getKey(), 0L)));
                    if (gap.signum() > 0) debt.put(input.getKey(), gap);
                }
                if (!debt.equals(word.missingExact()) || debt.containsKey("P"))
                    throw new AssertionError("wrong original-stock debt " + debt + " != " + word.missingExact());
            }
            PlanVerifier.verify(alt.fundedForVerification());
            if (clock.fired) {
                for (var bill : id.equals("primary") ? List.of(plan, alt) : List.of(alt))
                    for (var k : bill.missingExact().keySet())
                        if (bill.missingBoundary(k).source() != GraphPlan.MissingSource.UNASSESSED)
                            throw new AssertionError("transferred unchecked source classification for " + k);
            }
        } finally {
            b.release(clock.held);
            if (b.reservedBytes() != 0) throw new AssertionError("unreleased support bytes");
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"control","primary","option","guard","unpaid"};
        for (String id : args) run(id);
    }
}
