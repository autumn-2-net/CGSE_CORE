// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import static org.cgse.core.CapturedRecipe.*;

/** A later, fully paid support can replace the saved projection bill. */
public final class CapturedSavedBillHandoffTest {
    private static Input<String> slot(String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k -> new Candidate<>(new Amount<>(k, 1), null, false)).toList());
    }
    private static CapturedCatalog.Entry<String> entry(String id, List<Input<String>> inputs, String output) {
        return new CapturedCatalog.Entry<>(id, id,
                new CapturedRecipe<>(inputs, List.of(new Amount<>(output, 2)), false, false));
    }
    @SuppressWarnings("unchecked")
    static GraphPlanningWork<String> current(CapturedCatalog<String>.Work w) throws ReflectiveOperationException {
        // Observe a real generated child as in CapturedHandoffTest. No state is injected.
        var field = w.getClass().getDeclaredField("solving");
        field.setAccessible(true);
        return (GraphPlanningWork<String>) field.get(w);
    }
    // The original A,D -> T is now paid immediately. Here the count
    // proposal asks for two net units and first finds a bill via Q. One
    // P produces both required outputs with a positive gain of one and
    // leaves a T seed in stock. Its gain per output is indispensable.
    static List<CapturedCatalog.Entry<String>> turnover(boolean tail) {
        var d = new Input<>(1,List.of(new Candidate<>(new Amount<>("D",1), null, true, false)));
        var rows = new ArrayList<CapturedCatalog.Entry<String>>();
        rows.add(entry("P",List.of(slot("A","B"), d, slot("T")),"T"));
        rows.add(entry("Q",List.of(slot("Z","Y")),"T"));
        if (tail) rows.add(entry("R", List.of(slot("T")), "out"));
        return rows;
    }
    static void run(String test) throws Exception {
        var tail = test.startsWith("tail");
        var guard = test.endsWith("Guard");
        var before = test.endsWith("Before");
        var cancel = test.endsWith("Cancel");
        var natural = test.endsWith("Natural");
        var control = test.endsWith("Control");
        var b = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime, true);
        var rows = turnover(tail);
        var stock = Map.of("A",1L,"D",1L,"T",2L);
        var catalog = new CapturedCatalog<>(rows);
        try (var w = catalog.begin(tail ? "out" : "T",2,stock,guard,true,b).conditionalPreviews(true)) {
            boolean saved = false, cut = false;
            while(!w.step()) {
                var notes = b.diagnostics();
                saved |= notes.contains("retained verified preview");
                if (!saved || control) continue;
                if (natural && notes.lastIndexOf("outcome=ACCEPTED") <= notes.lastIndexOf("source_search@")) continue;
                var gp = current(w);
                if (gp == null) continue;
                if (!natural && !before) {
                    while (!gp.step()) {}
                    var child = gp.result();
                    if (!child.feasible()) throw new AssertionError("unpaid support");
                    PlanVerifier.verify(child);
                }
                cut = true;
                break;
            }
            if (cancel && cut) b.cancel();
            var answer = cut ? w.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT)) : w.result();
            var plan = answer.plan();
            System.out.println(test + " cut=" + cut + " saved=" + saved + " result=" + plan.result() +
                    " missing=" + plan.missingExact() + " events=" + b.diagnostics());
            if (!saved || !control && !cut) throw new AssertionError("no requested handoff");
            if (cancel) throw new AssertionError("cancel suppressed");
            if (guard || before) {
                if (plan.feasible() || !plan.conditionalPreview()) throw new AssertionError("skipped startup or lost previous bill");
            } else {
                if (!plan.feasible() || !plan.missingExact().isEmpty()) throw new AssertionError("old bill displaced paid support");
                PlanVerifier.verify(plan);
            }
            if (answer.coverage().complete()) throw new AssertionError("support broadened to full model");
            var replay = CapturedProof.verify(w.certificate(1_000_000, 16L<<20), 1_000_000, 16L<<20);
            if (replay.coverage()!=CountProof.Verdict.VERIFIED || plan.feasible() && replay.execution()!=CountProof.Verdict.VERIFIED)
                throw new AssertionError("wrong binding owner " + replay);
        } catch (CancellationException ex) {
            if (!cancel) throw ex;
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("leaked support " + b.reservedBytes());
        }
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"base","baseControl","baseBefore","baseGuard","baseCancel"};
        for (String test : args) run(test);
    }
}
