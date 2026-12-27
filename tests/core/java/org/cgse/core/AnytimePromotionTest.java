// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import static org.cgse.core.AnytimeCaptureChecks.*;
import static org.cgse.core.CapturedRecipe.*;

/** A saved bill survives a new trial. Only a guarded, funded word can improve it. */
public final class AnytimePromotionTest {
    private enum Cut { SAVED, WAITING_FOR_STARTUP, FUNDED, COMPLETE }

    private static Input<String> legacy(String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k -> new Candidate<>(new Amount<>(k, 1), null, false)).toList());
    }

    private static CapturedCatalog.Entry<String> entry(String id, List<Input<String>> ports) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(ports, List.of(new Amount<>("T", 1)), false, false));
    }

    private static void sameWord(GraphPlan<String> snapshot, GraphPlan<String> selected, Map<String, Long> stock) {
        replay(snapshot, stock, "T");
        require(snapshot.preserveSeeds() == selected.preserveSeeds() &&
                snapshot.feasible() == selected.feasible() &&
                snapshot.initialExact().equals(selected.initialExact()) &&
                snapshot.missingExact().equals(selected.missingExact()) &&
                snapshot.seeds().equals(selected.seeds()) &&
                snapshot.patternTimesExact().equals(selected.patternTimesExact()), "snapshot changed the selected bill");
        for (String id : snapshot.patternTimesExact().keySet())
            require(snapshot.recipes().get(id) == selected.recipes().get(id), "detached binding " + id);
        require(snapshot.seedOptimality() == null, "restricted optimality claim");
    }

    @SuppressWarnings("unchecked")
    private static void run(Cut cut, boolean preserve) throws Exception {
        // Same capture order as CapturedSavedBillHandoffTest. D is a configuration input.
        var d = new Input<>(1, List.of(new Candidate<>(new Amount<>("D", 1), null, true, false)));
        var catalog = new CapturedCatalog<>(List.of(entry("P", List.of(legacy("A", "B"), d)),
                entry("Q", List.of(legacy("Z", "Y")))));
        var stock = Map.of("A", 1L, "D", 1L);
        var b = budget(4_000_000);
        var w = catalog.begin("T", 1, stock, preserve, true, b).conditionalPreviews(true);
        var tracker = new Tracker(w, b);
        View frozen = null;
        GraphPlan<String> saved = null;
        boolean edge = false;
        try (w) {
            CapturedCatalog.Result<String> answer = null;
            for (int i = 0; i < GUARD; i++) {
                boolean done = w.step();
                tracker.restricted();
                var symbolic = field(w, "symbolic");
                if (saved == null && field(symbolic, "savedPreview") != null) {
                    saved = (GraphPlan<String>) field(symbolic, "savedPreview");
                    require(saved.conditionalPreview(), "first receipt not conditional");
                    replay(saved, stock, "T");
                    frozen = tracker.previous;
                    sameWord(frozen.plan(), saved, stock);
                }
                if (done) { answer = w.result(); break; }
                if (saved == null) continue;
                var pending = (GraphPlan<String>) field(w, "startupPlan");
                var accepted = (GraphPlan<String>) field(symbolic, "verified");
                boolean guarded = pending != null && pending.feasible() &&
                        !Boolean.TRUE.equals(field(w, "startupPrimaryVerified"));
                if (guarded) sameWord(tracker.previous.plan(), saved, stock);
                boolean cutNow = switch (cut) {
                    case SAVED -> field(w, "solving") != null;
                    case WAITING_FOR_STARTUP -> guarded;
                    case FUNDED -> accepted != null && accepted.feasible();
                    case COMPLETE -> false;
                };
                if (!cutNow) continue;
                edge = true;
                var stop = searchCut(b);
                long s = b.searchWork(), c = b.compilationWork();
                answer = w.limited(stop);
                require(s == b.searchWork() && c == b.compilationWork(), "continued after budget stop");
                break;
            }
            require(saved != null && answer != null && edge == (cut != Cut.COMPLETE), "missing " + cut + " boundary");
            var result = answer.plan();
            require(!answer.coverage().complete() && !w.originalProofComplete(), "promoted a support proof");
            boolean funded = cut == Cut.FUNDED || cut == Cut.COMPLETE;
            require(result.feasible() == funded, "premature upgrade or lost funded result " + cut);
            if (!funded) sameWord(result, saved, stock);
            else replay(result, stock, "T");
            tracker.restricted();
            sameWord(tracker.previous.plan(), result, stock);
            if (funded) require(tracker.previous.revision() > frozen.revision(), "no revision for funded upgrade");
            frozen.unchanged();
            sameWord(frozen.plan(), saved, stock);
            System.out.println("OK promotion " + cut + " preserve=" + preserve + " " + result.result()
                    + " " + result.missingExact());
        } finally {
            clean(b);
            tracker.stable();
        }
        frozen.unchanged();
        sameWord(frozen.plan(), saved, stock);
    }

    public static void main(String[] args) throws Exception {
        for (boolean preserve : List.of(false, true)) for (var cut : Cut.values())
            if (preserve || cut != Cut.WAITING_FOR_STARTUP) run(cut, preserve);
    }
}
