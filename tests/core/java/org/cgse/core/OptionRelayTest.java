// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Compare the already accepted catalyst prefix with its live, public snapshot. */
public final class OptionRelayTest {
    enum At { BEFORE, PREFIX, SAME, FINISH, CANCEL }
    static void check(boolean b, String text) { if (!b) throw new AssertionError(text); }
    static Object read(Object object, String key) throws Exception {
        var field = object.getClass().getDeclaredField(key);
        field.setAccessible(true);
        return field.get(object);
    }
    static GraphRecipe<String> recipe(String name, String out, long copies, String key, long count) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(key, count)), Map.of(out, copies));
    }
    static void replay(GraphPlan<String> bill) {
        check(bill != null && !bill.feasible() && bill.amount() == 1 && bill.target().equals("G"), "wrong order");
        check(bill.initialExact().equals(bill.missingExact()) && !bill.missingExact().containsKey("G"), "wrong inventory");
        PlanVerifier.verifyRuntimeInventory(bill.fundedForVerification());
    }
    static void contains(GraphPlan<String> view, GraphPlan<String> previous) {
        replay(view);
        check(PlanRetention.sameWitness(view, previous), "wrong accepted primary");
        check(view.alternatives().size() == previous.alternatives().size(), "archive size lagged a paid prefix");
        for (var option : previous.alternatives()) {
            replay(option);
            check(view.alternatives().stream().anyMatch(p -> PlanRetention.sameWitness(option, p)),
                    "missing accepted option " + option.missing());
        }
    }
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        for (String config : List.of(
                "BEFORE false",
                "PREFIX false",
                "PREFIX true",
                "SAME false",
                "FINISH false",
                "CANCEL false")) {
            attempt(config.split(" "));
        }
    }

    private static void attempt(String[] args) throws Exception {
        var at = At.valueOf(args[0]);
        boolean next = Boolean.parseBoolean(args[1]);
        var ring = new GraphCompiler<>(List.of(
                new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("A", 1),
                        new GraphRecipe.Slot<>("feed", 1)), Map.of("B", 1L)),
                recipe("return", "A", 2, "B", 1), recipe("finish", "G", 1, "A", 10),
                recipe("fuel", "feed", 2, "ore", 1)));
        var direct = new GraphCompiler<>(List.of(recipe("direct", "G", 1, "X", 1)));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime, next);
        var owner = new CatalystPlanningWork<String>(new CatalystPolicy(16, 10), b,
                policy -> new GraphPlanningWork<>(at == At.SAME || policy.maxExtraCopies() == 0 ? ring : direct,
                        "G", 1, Map.of(), false, true, b).catalysts(policy));
        String key = at + " next=" + next;
        try {
            int remaining = 200_000;
            while (!owner.step()) {
                check(--remaining > 0, "no progress");
                var pub = (RefillPublication<String>) read(owner, "publication");
                if (pub == null) continue;
                var paid = (GraphPlan<String>) read(owner, "preview");
                var prefix = pub.result();
                if ((at == At.BEFORE || at == At.SAME) != prefix.alternatives().isEmpty()) continue;
                if (at == At.SAME && paid.alternatives().isEmpty()) continue;
                if (at != At.SAME && !PlanRetention.sameArchive(paid, prefix)) continue;
                var snap = owner.latest();
                var shown = snap.plan();
                replay(paid);
                for (var option : paid.alternatives()) replay(option);
                long work = b.nodes();
                if (at == At.CANCEL) b.cancel();
                GraphPlan<String> answer;
                try {
                    if (at == At.FINISH) {
                        while (!owner.step()) check(--remaining > 0, "no completion");
                        answer = owner.result();
                    } else answer = owner.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                } catch (CancellationException stop) {
                    if (at != At.CANCEL) throw stop;
                    System.out.println("CANCELLED " + key);
                    return;
                }
                check(at != At.CANCEL, "cancel ignored");
                System.out.println(key + " paid=" + paid.alternatives().size() + " merged=" + prefix.alternatives().size()
                        + " exposed=" + (shown == null ? "NONE" : shown.alternatives().size()) +
                        " terminal=" + answer.alternatives().size() + " revision=" + snap.revision());
                if (at == At.FINISH) {
                    replay(answer);
                    check(answer.alternatives().size() == 3, "wrong final archive");
                    contains(owner.latest().plan(), answer);
                } else {
                    check(work == b.nodes(), "work after limit");
                    contains(answer, paid);
                }
                contains(shown, paid);
                return;
            }
            throw new AssertionError("no real publication boundary " + key);
        } finally {
            owner.close();
            check(b.reservedBytes() == 0, "residual " + b.reservedBytes());
        }
    }
}
