// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import static org.cgse.core.AnytimeCaptureChecks.*;

/** Public factories share a budget. Only the request coordinator guarantees a shared physical domain. */
public final class AnytimeFactoryTest {
    private enum Case { NEW_STOCK, NEW_BINDING, FIXED_REQUEST }
    private static GraphRecipe<String> make(String resource) {
        return new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>(resource, 1)), Map.of("G", 1L));
    }

    private static void run(Case test, boolean next) throws Exception {
        var b = new PlanningBudget(0, 1_000_000, 4_000_000, 8192, 64 * MIB,
                () -> false, System::nanoTime, next);
        var firstRule = make(test == Case.NEW_BINDING ? "other" : "raw");
        var secondRule = test == Case.NEW_BINDING ? make("raw") : firstRule;
        var firstCompiler = new GraphCompiler<>(List.of(firstRule));
        var secondCompiler = firstRule == secondRule ? firstCompiler : new GraphCompiler<>(List.of(secondRule));
        var empty = Map.<String, Long>of();
        var full = Map.of("raw", 1L);
        var firstStock = test == Case.NEW_BINDING ? full : empty;
        var secondStock = test == Case.FIXED_REQUEST ? empty : full;
        var children = new ArrayList<GraphPlanningWork<String>>();
        var owner = new CatalystPlanningWork<String>(CatalystPolicy.STOCK, b, policy -> {
            boolean first = children.isEmpty();
            var child = new GraphPlanningWork<>(first ? firstCompiler : secondCompiler, "G", 1,
                    first ? firstStock : secondStock, false, true, b);
            if (test == Case.FIXED_REQUEST) child.requestTrial(policy);
            else child.catalysts(policy);
            child.missingPreview(false);
            children.add(child);
            return child;
        });
        var tracker = new Tracker(owner.updates(), b);
        String label = test + "/next=" + next;
        try {
            int turns = 0;
            boolean done;
            do {
                require(++turns < GUARD, label + " no completion");
                done = owner.step();
                var view = tracker.sample();
                if (children.size() == 2 && view.plan() != null)
                    replay(view.plan(), secondStock);
            } while (!done);
            require(children.size() == 2, label + " expected stock and minimum policies " + children.size());
            var first = children.get(0);
            require(first.originalProofComplete() && first.result().result() == GraphPlan.Result.INFEASIBLE,
                    label + " missing first-domain control proof");
            var answer = owner.result();
            System.out.println(label + " child1=" + first.result().result() + " result=" + answer.result()
                    + (" latestProof=" + tracker.previous.proof()
                    + " latestPlan=" + (tracker.previous.plan() == null ? "none" : tracker.previous.plan().result())));
            if (test == Case.FIXED_REQUEST) {
                require(answer.result() == GraphPlan.Result.INFEASIBLE && owner.originalProofComplete(),
                        label + " dropped exact request proof");
                require(tracker.previous.proof() && tracker.previous.plan() == null,
                        label + " wrong exact snapshot");
            } else {
                require(answer.feasible() && !owner.originalProofComplete(), label + " first-domain negative vetoed second word");
                replay(answer, secondStock);
                require(answer.recipes().get("make") == secondRule, label + " stale binding");
                var current = tracker.previous;
                require(!current.proof() && current.plan() != null && current.plan().feasible(),
                        label + " foreign proof poisoned the channel");
                replay(current.plan(), secondStock);
                require(current.plan().recipes().get("make") == secondRule, label + " wrong snapshot binding");
            }
        } finally {
            owner.close();
            tracker.stable();
            clean(b);
        }
    }

    public static void main(String[] args) throws Exception {
        var tests = args.length == 0 ? List.of(Case.FIXED_REQUEST, Case.NEW_STOCK, Case.NEW_BINDING)
                : Arrays.stream(args).map(Case::valueOf).toList();
        for (var test : tests) for (boolean next : List.of(false, true)) run(test, next);
    }
}
