// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Test the drivers without needing a faulty solver to return malformed data. */
public final class CorpusEvidenceTest {
    private static void check(boolean yes, String reason) {
        if (!yes) throw new AssertionError(reason);
    }

    private static String audit(String expected, BigInteger[] vector, boolean negative, BigInteger high,
                                long coefficient, long rhs) {
        var row = new ExactLinearProgram.Constraint(Map.of(0, valueOf(coefficient)), valueOf(rhs));
        return CountModelRegression.check(expected, List.of(row), new BigInteger[]{valueOf(-2)},
                new BigInteger[]{high}, new CountModelReplay.Result(vector, negative));
    }

    private static void reject(Runnable fault) {
        try { fault.run(); }
        catch (AssertionError correct) { return; }
        throw new AssertionError("Malformed evidence accepted");
    }

    private static GraphRecipe<String> recipe(String key, long input, String product) {
        return new GraphRecipe<>(key, key, List.of(new GraphRecipe.Slot<>(key, input)), Map.of(product, 1L));
    }

    private static void journal() throws Exception {
        var rows = List.of(new CountProof.Row(Map.of(0, TWO), ONE),
                new CountProof.Row(Map.of(0, TWO.negate()), ONE.negate()));
        var proof = new CountProof.Divisibility("half", 1, rows, List.of(ONE, ZERO));
        var log = new CountProof.Journal(65536);
        var empty = CountProof.checkEntries(log, 100, null);
        check(empty.verified() == 0 && !empty.truncated(), "empty journal has no evidence");
        log.add(proof);
        var file = java.nio.file.Files.createTempFile("scope-", ".cgp");
        try {
            log.write(file);
            var decoded = CountProof.read(file);
            var ok = CountProof.checkEntries(decoded, 100, null);
            check(ok.verified() == 1 && ok.invalid() == 0 && ok.incomplete() == 0, "divisibility lost");
            var stop = CountProof.checkEntries(decoded, 1, null);
            check(stop.incomplete() == 1 && stop.invalid() == 0, "checker cutoff is inconclusive");
            log.add(new CountProof.Divisibility("bad", 1, rows, List.of(ZERO, ZERO)));
            log.write(file);
            var mixed = CountProof.checkEntries(CountProof.read(file), 100, null);
            check(mixed.invalid() == 1 && mixed.verified() == 1, "invalid non-LP certificate hidden");
            var tiny = new CountProof.Journal(1);
            tiny.add(proof);
            tiny.write(file);
            check(CountProof.checkEntries(CountProof.read(file), 100, null).truncated(), "lost truncation");
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    private static void reviewWitness() {
        var original = recipe("ore", 1, "goal");
        var source = Map.of("ore", original);
        var stock = Map.of("ore", 1L);
        var word = new PlanStep.Batch("ore", 2);
        var bill = new GraphPlan<>("goal", 2, false, word, source, Map.of("ore", 2), Map.of(),
                Map.of("ore", 1), PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
        check(GraphFixtureRegression.review(bill, "SAT", "goal", 2, false, true, stock, Set.of(), source)
                .equals("open"), "conditional answer decided SAT");
        var reported = bill.reportedInDomain(PlanningStatus.refill(false), 0, 0);
        var open = new PlanningSnapshot<>(1, 2, reported, reported.status(), null, null);
        var verified = reported.withStatus(reported.status().proven());
        var proved = new PlanningSnapshot<>(2, 2, verified, verified.status(), null, null);
        check(GraphFixtureRegression.review(reported, open, "UNSAT", "goal", 2, false, true, stock,
                Set.of(), source).equals("open"), "A bill cannot replace the original proof");
        check(GraphFixtureRegression.review(verified, proved, "UNSAT", "goal", 2, false, true, stock,
                Set.of(), source).isEmpty(), "Lost a matching proof");
        reject(() -> GraphFixtureRegression.review(verified, proved, "SAT", "goal", 2, false, true,
                stock, Set.of(), source));
        try {
            new PlanningSnapshot<>(1, 3, verified, verified.status(), null, null);
            throw new AssertionError("A bill was transferred to a different quantity");
        } catch (IllegalArgumentException expected) {
            // The snapshot enforces this before the replay verifier is invoked.
        }
        reject(() -> GraphFixtureRegression.review(bill, open, "UNSAT", "goal", 2, false, true,
                stock, Set.of(), source));
        var invalid = new GraphPlan<>("goal", 2, false, word, source, Map.of("ore", 2), Map.of(),
                Map.of("ore", 2), PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
        reject(() -> GraphFixtureRegression.review(invalid, "SAT", "goal", 2, false, true, stock, Set.of(), source));
        reject(() -> GraphFixtureRegression.review(bill.withAlternatives(List.of(invalid)), "SAT", "goal", 2,
                false, true, stock, Set.of(), source));
        var unbound = new GraphPlan<String>("goal", 2, false, word, Map.of(), Map.of("ore", 2),
                Map.of(), Map.of("ore", 1), PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
        reject(() -> GraphFixtureRegression.review(unbound, "SAT", "goal", 2, false, true, stock, Set.of(), source));
        var doubleUse = new GraphRecipe<>("two", "two", List.of(new GraphRecipe.Slot<>("ore", 1),
                new GraphRecipe.Slot<>("ore", 1)), Map.of("goal", 1L));
        check(GraphFixtureRegression.negativeEvidence("goal", 2, stock, Set.of(), List.of(doubleUse))
                .equals("no_first_firing"), "slot debits must aggregate");
    }

    // Independent hand-executable counterexamples to judging gross production alone.
    private static void auditProduction() {
        var rich = Map.of("ore", 1L, "goal", 1L);
        var source = Map.of("ore", recipe("ore", 1, "goal"), "goal", recipe("goal", 1, "goal"));
        var first = new PlanStep.Batch("ore", 1);
        var padded = new PlanStep.Sequence(List.of(first, new PlanStep.Batch("goal", 1)));
        var plan = new GraphPlan<>("goal", 2, false, padded, source, rich, Map.of(), Map.of(),
                PlanningStatus.funded(), 0, 0);
        reject(() -> GraphFixtureRegression.review(plan, "SAT", "goal", 2, false, true, rich, Set.of(), source));
        check(GraphFixtureRegression.review(plan, "SAT", "goal", 2, false, false, rich, Set.of(), source).isEmpty(),
                "turnover is allowed without forced manufacture");
        var out = new GraphRecipe<>("out", "out", List.of(new GraphRecipe.Slot<>("goal", 1)), Map.of("goal", 3L));
        var lot = new GraphPlan<>("goal", 3, false, new PlanStep.Batch("out", 1), Map.of("out", out),
                Map.of("goal", 1), Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        check(GraphFixtureRegression.review(lot, "SAT", "goal", 3, false, true, rich, Set.of(), lot.recipes()).isEmpty(),
                "indivisible lot");
        var split = new GraphRecipe<>("split", "split", List.of(new GraphRecipe.Slot<>("ore", 1)),
                Map.of("goal", 1L, "token", 1L));
        var extend = new GraphRecipe<>("extend", "extend", List.of(new GraphRecipe.Slot<>("token", 1),
                new GraphRecipe.Slot<>("goal", 1)), Map.of("goal", 2L));
        var pair = new GraphPlan<>("goal", 3, false, new PlanStep.Sequence(List.of(
                new PlanStep.Batch("split", 1), new PlanStep.Batch("extend", 1))),
                Map.of("split", split, "extend", extend), rich, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        check(GraphFixtureRegression.review(pair, "SAT", "goal", 3, false, true, rich, Set.of(), pair.recipes()).isEmpty(),
                "both firings needed to reach the submitted gain");
        var word = new PlanStep.Sequence(List.of(first, new PlanStep.Repeat(new PlanStep.Batch("goal", 1), Long.MAX_VALUE)));
        var large = new GraphPlan<>("goal", 2, false, word, source, rich, Map.of(), Map.of(),
                PlanningStatus.funded(), 0, 0);
        String reason = GraphFixtureRegression.review(large, "SAT", "goal", 2, false, true, rich, Set.of(), source);
        check(GraphFixtureRegression.unresolved(reason) && reason.equals("force_pending"), "unchecked turnover counted");
    }

    public static void main(String[] args) throws Exception {
        journal();
        reviewWitness();
        auditProduction();
        BigInteger[] x = {ONE};
        check(audit("UNKNOWN", x, false, TWO, 2, 2).isEmpty(), "feasible witness");
        reject(() -> audit("UNKNOWN", x, true, TWO, 2, 2));
        reject(() -> audit("UNKNOWN", new BigInteger[]{}, false, TWO, 2, 2));
        reject(() -> audit("UNKNOWN", new BigInteger[]{ONE, ONE}, false, TWO, 2, 2));
        reject(() -> audit("UNKNOWN", new BigInteger[]{null}, false, TWO, 2, 2));
        reject(() -> audit("UNKNOWN", x, false, ZERO, 2, 2));
        reject(() -> audit("UNKNOWN", x, false, TWO, 2, 1));
        reject(() -> audit("UNSAT", x, false, TWO, 2, 2));
        reject(() -> audit("SAT", null, true, TWO, 2, -12));
        reject(() -> audit("CONFLICT", x, false, TWO, 2, 2));
        check(audit("UNKNOWN", null, true, null, -1, -5).equals("pending"), "unbounded minimum");
        check(audit("UNKNOWN", null, true, valueOf(-3), 2, 1).equals("empty_domain"), "empty box");
        for (int a = -4; a <= 4; a++) for (int b = -10; b <= 10; b++) {
            boolean exists = false;
            for (int i = -2; i <= 2; i++) if (a * i <= b) exists = true;
            if (-2 * a <= b) {
                int coefficient = a, rhs = b;
                reject(() -> audit("UNKNOWN", null, true, TWO, coefficient, rhs));
                continue;
            }
            check(audit("UNKNOWN", null, true, TWO, a, b).equals(exists ? "pending" : "box_conflict"),
                    "incorrect row bound " + a + "/" + b);
        }
        var huge = ONE.shiftLeft(200);
        var lower = new BigInteger[]{huge, ZERO};
        var upper = new BigInteger[]{null, huge};
        var contradiction = new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, ONE.negate()), huge.subtract(ONE));
        var unknown = new CountModelReplay.Result(null, true);
        check(CountModelRegression.check("UNKNOWN", List.of(contradiction), lower, upper, unknown).equals("box_conflict"),
                "large exact minimum");
        var grow = recipe("ore", 1, "goal");
        var returned = recipe("goal", 1, "goal");
        var stock = Map.of("ore", 1L, "goal", 1L);
        check(GraphFixtureRegression.negativeEvidence("goal", 2, stock, Set.of(), List.of(grow)).equals("pending"), "reachable");
        check(GraphFixtureRegression.negativeEvidence("goal", 2, stock, Set.of(), List.of(returned)).equals("no_target_gain"), "no net goal");
        check(GraphFixtureRegression.negativeEvidence("goal", 2, Map.of(), Set.of(), List.of(grow)).equals("no_first_firing"), "no start");
        check(GraphFixtureRegression.negativeEvidence("goal", 2, Map.of(), Set.of("ore"), List.of(grow)).equals("pending"), "external");
        check(GraphFixtureRegression.negativeEvidence("goal", 2, Map.of(), Set.of("goal"), List.of()).equals("pending"), "external target");
        check(GraphFixtureRegression.negativeEvidence("goal", 1, stock, Set.of(), List.of()).equals("pending"), "already stocked");
        var config = new GraphRecipe<>("config", "config",
                List.of(new GraphRecipe.Slot<>("goal", 1, 0, true)), Map.of("goal", 1L));
        check(GraphFixtureRegression.negativeEvidence("goal", 2, Map.of(), Set.of(), List.of(config)).equals("pending"), "configuration");
    }
}
