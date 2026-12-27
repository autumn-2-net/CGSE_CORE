// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;
import static org.cgse.core.AnytimeCaptureChecks.*;
import static org.cgse.core.CapturedRecipe.*;

/** A nested funded replay is provisional until the original inventory has paid every opening key. */
public final class AnytimeRecoveryTest {
    private enum Cut { CONTROL, HALF, TOTAL, ACCEPT_FIRST, ACCEPT_SECOND, SOURCES, CANCEL }
    private record Worn() implements StateFamily<String> {
        public String id() { return "wear"; }
        public boolean accepts(String key) { return key.startsWith("tool:"); }
        public long capacity(String key) { return accepts(key) ? Long.parseLong(key.substring(5)) : 0; }
        public String nominalAfterOne(String key) { return capacity(key) > 1 ? "tool:" + (capacity(key) - 1) : null; }
    }

    // Cut on an actual debit in the original-stock pass. All other calls see a fixed clock.
    private static final class Clock implements LongSupplier {
        final int stopAt;
        int visits;
        boolean fired;
        Clock(Cut cut) { stopAt = cut == Cut.ACCEPT_FIRST ? 1 : cut == Cut.ACCEPT_SECOND ? 2 : 0; }
        public long getAsLong() {
            if (stopAt > 0 && !fired && StackWalker.getInstance().walk(s -> s.anyMatch(frame ->
                    frame.getClassName().equals(CapturedRefillRecovery.class.getName()) &&
                    frame.getMethodName().equals("accept")))) fired = ++visits == stopAt;
            return fired ? 2_000_001L : 1L;
        }
    }

    private static List<CapturedCatalog.Entry<String>> entries(boolean reverse) {
        var tool = new Input<>(1, List.of(new Candidate<>(new Amount<>("tool:3", 1),
                "tool:2", false, false, new Worn())), InputMode.INDIVISIBLE);
        var choice = reverse ? slot("spare", "tool:3") : slot("tool:3", "spare");
        return List.of(row("make", "G", slot("raw"), choice), row("dummy", "junk", tool));
    }

    // Resolve the specific original binding using the actual captured domain. No child result is injected.
    private static GraphPlan<String> original(CapturedCatalog.Entry<String> e, boolean reverse) {
        var capture = budget(100_000);
        int ordinal = reverse ? 1 : 0;
        var id = "make#" + ordinal;
        GraphRecipe<String> recipe;
        try (var domain = e.recipe().domain(capture)) {
            recipe = domain.bind(BigInteger.valueOf(ordinal), id, e.binding());
        } finally { clean(capture); }
        var initial = Map.of("raw", 1L, "tool:3", 1L);
        var bill = new GraphPlan<>("G", 1, false, new PlanStep.Batch(id, 1), Map.of(id, recipe),
                initial, Map.of(), initial, GraphPlan.Result.INCOMPLETE_MODEL, 0, 0)
                .withMissingSources(GraphPlan.MissingSource.UNASSESSED,
                        Map.of("raw", GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE));
        replay(bill, Map.of("spare", 1L));
        return bill;
    }

    private static void recovered(GraphPlan<String> p, Map<String, Long> stock, boolean reverse) {
        replay(p, stock);
        var id = "make#" + (reverse ? 0 : 1);
        require(p.conditionalPreview() && p.initial().equals(Map.of("raw", 1L, "spare", 1L)) &&
                p.missing().equals(Map.of("raw", 1L)), "wrong original ledger " + p.missingExact());
        require(p.patternTimes().equals(Map.of(id, 1L)) && p.recipes().get(id).binding().equals("binding-make"),
                "old binding retained " + p.patternTimes());
        require(p.alternatives().isEmpty() && p.seedOptimality() == null, "borrowed trial evidence");
    }

    @SuppressWarnings("unchecked")
    private static void run(Cut cut, boolean reverse) throws Exception {
        var rows = entries(reverse);
        var stock = Map.of("spare", 1L);
        var old = original(rows.get(0), reverse);
        var clock = new Clock(cut);
        // Half the global search budget is below the auxiliary state model's 1024 admission floor.
        var b = new PlanningBudget(1, 2000, 4_000_000, 8192, 64 * MIB, () -> false, clock, true);
        var scope = new CapturedCatalog<>(rows);
        String label = cut + "/reverse=" + reverse;
        boolean paid = false, injected = false;
        try (var retry = new CapturedRefillRecovery<>(scope, rows, old, stock, Set.of(), Map.of(),
                true, CatalystPolicy.MINIMAL, b)) {
            long start = (Long) field(retry, "started");
            long allowance = (Long) field(retry, "allowance");
            require(allowance == 500, "unexpected allowance " + allowance);
            boolean done = false;
            for (int i = 0; !done && i < GUARD; i++) {
                Object priorWork = field(retry, "work");
                try { done = retry.step(); }
                catch (PlanningBudget.Exhausted stop) {
                    if (!clock.fired || stop.limit() != PlanningBudget.Limit.TIMEOUT) throw stop;
                    require(retry.result() == null && retry.finishTransfer() == null, label + " partial debt was published");
                    replay(old, stock);
                    System.out.println("REJECTED incomplete ledger " + label + " debit=" + clock.visits);
                    return;
                } catch (CancellationException cancelled) {
                    if (cut != Cut.CANCEL || !injected) throw cancelled;
                    System.out.println("CANCELLED " + label);
                    return;
                }
                if (cut == Cut.SOURCES && retry.result() != null && !done) {
                    require(field(retry, "sources") != null, "not a source transfer");
                    searchCut(b);
                    var prior = Cost.of(b);
                    var accepted = retry.finishTransfer();
                    require(prior.equals(Cost.of(b)), "continued source annotations after stop");
                    recovered(accepted, stock, reverse);
                    require(accepted.missingBoundary("raw").source() == GraphPlan.MissingSource.UNASSESSED,
                            "borrowed source label before transfer");
                    System.out.println("OK suspended diagnostics " + label);
                    return;
                }
                if (paid) continue;
                var child = field(retry, "work");
                if (child == null) child = priorWork;
                var symbolic = field(child, "symbolic");
                var word = (GraphPlan<String>) field(symbolic, "verified");
                if (word == null || !"DELIVER".equals(String.valueOf(field(symbolic, "stage")))) continue;
                paid = true;
                require(word.feasible() && "MATERIALS".equals(String.valueOf(field(retry, "trial"))),
                        label + " wrong child trial");
                replay(word, Map.of("raw", 1L, "spare", 1L));
                if (retry.result() != null) recovered(retry.result(), stock, reverse);
                if (cut == Cut.HALF || cut == Cut.TOTAL) {
                    long edge = cut == Cut.HALF ? allowance / 2 : allowance;
                    long remaining = edge - (b.nodes() - start);
                    require(remaining >= 0 && remaining < b.remainingWork(), label + " missed local cut " + remaining);
                    b.charge(remaining);
                    injected = true;
                    done = retry.step();
                    require(retry.result() != null, label + " dropped paid child before original-stock handoff");
                } else if (cut == Cut.CANCEL) {
                    b.cancel();
                    injected = true;
                }
            }
            require(paid && done && clock.stopAt == 0 && cut != Cut.CANCEL && cut != Cut.SOURCES,
                    label + " missed checkpoint");
            var answer = retry.result();
            require(answer != null && retry.finishTransfer() == answer, label + " no stable bill");
            recovered(answer, stock, reverse);
            require(answer.missingBoundary("raw").source() == GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE,
                    label + " lost checked source after completed transfer");
            require(old.missing().equals(Map.of("raw", 1L, "tool:3", 1L)), "original bill mutated");
            System.out.println("OK " + label + " injected=" + injected + " " + answer.missingExact()
                    + " search=" + b.searchWork() + " compile=" + b.compilationWork());
        } finally { clean(b); }
    }

    public static void main(String[] args) throws Exception {
        var cuts = args.length == 0 ? List.of(Cut.CONTROL, Cut.ACCEPT_FIRST, Cut.ACCEPT_SECOND, Cut.SOURCES, Cut.CANCEL,
                Cut.HALF, Cut.TOTAL) : Arrays.stream(args).map(Cut::valueOf).toList();
        for (var cut : cuts) for (boolean reverse : List.of(false, true)) run(cut, reverse);
    }
}
