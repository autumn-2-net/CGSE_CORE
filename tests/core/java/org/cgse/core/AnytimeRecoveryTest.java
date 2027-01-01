// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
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
                initial, Map.of(), initial, PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0)
                .withMissingSources(GraphPlan.MissingSource.UNASSESSED,
                        Map.of("raw", GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE));
        replay(bill, Map.of("spare", 1L));
        return bill;
    }

    private static void recovered(GraphPlan<String> p, Map<String, Long> stock, boolean reverse) {
        replay(p, stock);
        require(p.patternTimes().size() == 1, "unexpected redundant firings");
        var id = p.patternTimes().keySet().iterator().next();
        var recipe = p.recipes().get(id);
        require(p.status().conditionalPreview() && p.initial().equals(Map.of("raw", 1L, "spare", 1L)) &&
                p.missing().equals(Map.of("raw", 1L)), "wrong original ledger " + p.missingExact());
        require(p.patternTimes().equals(Map.of(id, 1L)) && recipe.binding().equals("binding-make") &&
                recipe.outputs().equals(Map.of("G", 1L)) && recipe.slots().equals(List.of(
                        new GraphRecipe.Slot<>("raw", 1L, 0), new GraphRecipe.Slot<>("spare", 1L, 1))),
                "old or foreign binding retained " + recipe.slots() + " reverse=" + reverse);
        require(p.seedOptimality() == null, "borrowed trial proof");
    }

    // The control observes the first completed original-stock ledger. Varying
    // its two charges tests the physical transfer without inspecting child fields.
    private record Handoff(long search, long compilation, int visit) {}

    private static Handoff run(Cut cut, boolean reverse, Handoff control) {
        var rows = entries(reverse);
        var stock = Map.of("spare", 1L);
        var old = original(rows.get(0), reverse);
        var channel = new PlanChannel<String>(1);
        channel.selectPrimary(old);
        var prior = channel.latest();
        long compile = switch (cut) {
            case ACCEPT_FIRST -> control.compilation() - 2;
            case ACCEPT_SECOND -> control.compilation() - 1;
            default -> 4_000_000;
        };
        var b = new PlanningBudget(0, 2000, compile, 8192, 64 * MIB, () -> false, System::nanoTime);
        var scope = new CapturedCatalog<>(rows);
        String label = cut + "/reverse=" + reverse;
        Handoff first = null;
        boolean injected = false;
        try (var retry = new CapturedRefillRecovery<>(scope, rows, old, stock, Set.of(), Map.of(),
                true, CatalystPolicy.MINIMAL, b)) {
            retry.publishTo(plan -> channel.selectArchive(plan, false));
            boolean done = false;
            for (int visit = 0; !done && visit < GUARD; visit++) {
                if (control != null && visit == control.visit()) {
                    if (cut == Cut.CANCEL) {
                        b.cancel();
                        injected = true;
                    } else if (cut == Cut.HALF || cut == Cut.TOTAL) {
                        long slack = 2000 - control.search();
                        require(slack > 0, label + " no spare work");
                        b.charge(cut == Cut.HALF ? slack / 2 : slack);
                        injected = true;
                    }
                }
                try { done = retry.step(); }
                catch (PlanningBudget.Exhausted stop) {
                    if (cut != Cut.ACCEPT_FIRST && cut != Cut.ACCEPT_SECOND) throw stop;
                    require(stop.limit() == PlanningStatus.Stop.SEARCH_LIMIT && b.remainingCompilationWork() == 0 &&
                            visit == control.visit() && b.searchWork() == control.search(), label + " missed ledger boundary");
                    require(channel.latest() == prior && retry.result() == null && retry.finishTransfer() == null,
                            label + " partial debt was published");
                    replay(prior.plan(), stock);
                    return null;
                } catch (CancellationException cancelled) {
                    if (cut != Cut.CANCEL || !injected) throw cancelled;
                    require(channel.latest() == prior && retry.result() == null, label + " cancelled ledger replaced earlier plan");
                    replay(prior.plan(), stock);
                    return null;
                }
                if (retry.result() == null) {
                    require(channel.latest() == prior, label + " published before original inventory check");
                    continue;
                }
                if (first == null) {
                    first = new Handoff(b.searchWork(), b.compilationWork(), visit);
                    require(!done && channel.latest().revision() > prior.revision() && !channel.latest().status().originalInfeasible(),
                            label + " missing initial transfer or transferred a foreign proof");
                    var head = channel.latest().plan();
                    recovered(head, stock, reverse);
                    // The channel may retain the original checked invoice.
                    // A separate loan-only trial option has no such authority.
                    for (var other : head.alternatives()) {
                        replay(other, stock);
                        require(PlanRetention.sameWitness(other, old) && other.seedOptimality() == null,
                                label + " foreign trial option");
                    }
                    require(retry.result().alternatives().isEmpty(), label + " nested trial archive");
                    if (cut == Cut.SOURCES) {
                        searchCut(b);
                        var cost = Cost.of(b);
                        var accepted = retry.finishTransfer();
                        require(cost.equals(Cost.of(b)), label + " continued source annotations after stop");
                        recovered(accepted, stock, reverse);
                        require(accepted.missingBoundary("raw").source() == GraphPlan.MissingSource.UNASSESSED,
                                label + " borrowed source label before transfer");
                        return null;
                    }
                }
            }
            require(done && first != null && (cut == Cut.CONTROL || injected), label + " missed checkpoint");
            var answer = retry.result();
            require(retry.finishTransfer() == answer, label + " no stable bill");
            recovered(answer, stock, reverse);
            require(answer.missingBoundary("raw").source() == GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE,
                    label + " lost checked source after completed transfer");
            require(old.missing().equals(Map.of("raw", 1L, "tool:3", 1L)), "original bill mutated");
            return first;
        } finally { clean(b); }
    }

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            var handoff = run(Cut.CONTROL, reverse, null);
            for (var cut : Cut.values()) if (cut != Cut.CONTROL) run(cut, reverse, handoff);
        }
    }
}
