// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** A sibling can loosen the previous bounds. Only basis indices survive. */
public final class ExactRevisedRhsTest {
    private static final BigInteger[] COST = { valueOf(3), valueOf(3) };

    private static List<ExactLinearProgram.Constraint> rows(int low, int high) {
        return List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), valueOf(high)),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), valueOf(-low)),
                new ExactLinearProgram.Constraint(Map.of(1, ONE), valueOf(9)),
                new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, ONE), valueOf(12)),
                new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, TWO), valueOf(12)));
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static void sibling(ExactLinearProgram.Basis prior, PlanningBudget budget,
                                int low, int high, int x, int y) {
        var current = rows(low, high);
        try (var lp = new ExactLinearProgram(2, current, COST, budget, prior, true)) {
            while (!lp.step()) {}
            check(lp.hot(), "Missed revised basis");
            if (high < low) {
                check(lp.result() == ExactLinearProgram.Result.INFEASIBLE, "Empty sibling");
                var proof = CountProof.certificate("sibling", 2, current, List.of(), lp.certificate(), true);
                check(CountProof.verify(proof, 10000) == CountProof.Verdict.VERIFIED, "Stale infeasibility proof");
                return;
            }
            check(lp.result() == ExactLinearProgram.Result.OPTIMAL, "Sibling status");
            check(lp.point()[0].equals(ExactRational.of(valueOf(x))) &&
                    lp.point()[1].equals(ExactRational.of(valueOf(y))), "Stale sibling solution");
            try (var saved = lp.takeBasis()) {
                check(saved != null && saved.constraints.equals(current), "Inherited an obsolete bound");
            }
        }
    }

    // Two coupled negative right-hand sides force x=y=1/2 at cap=1.
    // Tightening only the cap gives a contradiction for both cold and warm LPs.
    private static void feasibility(PlanningBudget budget) {
        var cost = new BigInteger[]{ZERO, ZERO};
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, valueOf(-3), 1, ONE.negate()), TWO.negate()));
        rows.add(new ExactLinearProgram.Constraint(Map.of(1, valueOf(-3), 0, ONE.negate()), TWO.negate()));
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE), ONE));
        try (var root = new ExactRevisedProgram(2, rows, cost, budget)) {
            while (!root.step()) {}
            check(root.result() == ExactLinearProgram.Result.OPTIMAL, "Lost feasible face");
            for (var value : root.point())
                check(value.multiply(ExactRational.of(TWO)).equals(ExactRational.ONE), "Wrong exact point");
            var tighter = new ArrayList<>(rows);
            tighter.set(2, new ExactLinearProgram.Constraint(rows.get(2).terms(), ZERO));
            try (var basis = root.snapshot()) {
                check(basis != null, "Lost feasibility basis");
                for (boolean warm : new boolean[]{false, true})
                    try (var child = new ExactRevisedProgram(2, tighter, cost, budget, warm ? basis : null)) {
                        while (!child.step()) {}
                        check(child.result() == ExactLinearProgram.Result.INFEASIBLE, "Missed empty face");
                        var proof = CountProof.certificate("feasibility", 2, tighter, List.of(), child.certificate(), true);
                        check(CountProof.verify(proof, 10000) == CountProof.Verdict.VERIFIED, "Unverifiable dual");
                    }
            }
        }
    }

    public static void main(String[] args) {
        snapshotAdmission();
        var budget = new PlanningBudget(0, 1_000_000, 8L << 20, () -> false, System::nanoTime);
        budget.start();
        feasibility(budget);
        var original = rows(1, 2);
        ExactLinearProgram.Basis prior;
        try (var root = new ExactRevisedProgram(2, original, COST, budget)) {
            while (!root.step()) {}
            prior = root.snapshot();
        }
        check(prior != null, "No basis");
        try (prior) {
            sibling(prior, budget, 5, 8, 5, 2);
            sibling(prior, budget, 1, 0, 0, 0);
            sibling(prior, budget, 1, 8, 4, 4);
            sibling(prior, budget, 1, 2, 2, 5);
            var reordered = new ArrayList<>(original);
            Collections.swap(reordered, 0, 1);
            var changed = new ArrayList<>(original);
            changed.set(3, new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, TWO), valueOf(12)));
            long before = budget.threadTicks(), service = budget.serviceTicks();
            check(ExactRevisedProgram.match(prior, rows(1, 8), budget) != null &&
                    ExactRevisedProgram.match(prior, changed, budget) == null &&
                    ExactRevisedProgram.match(prior, reordered, budget) == null, "Basis scope misclassified");
            check(budget.threadTicks() == before && budget.serviceTicks() > service && budget.cacheAccessWork() > 0,
                    "Basis matching used solver work");
            for (var altered : List.of(reordered, changed))
                try (var lp = new ExactRevisedProgram(2, altered, COST, budget, prior)) {
                    while (!lp.step()) {}
                    check(!lp.hot() && lp.result() == ExactLinearProgram.Result.OPTIMAL, "Reused positions on a different matrix");
                }
            try (var lp = new ExactRevisedProgram(2, original, new BigInteger[]{ ONE, TWO }, budget, prior)) {
                while (!lp.step()) {}
                check(!lp.hot() && lp.result() == ExactLinearProgram.Result.OPTIMAL, "Inherited stale prices");
            }
        }
        check(budget.reservedBytes() == 0, "Leaked basis storage");
        System.out.println("ExactRevisedRhsTest PASS");
    }

    private static void snapshotAdmission() {
        var current = rows(1, 2);
        for (boolean disabled : new boolean[] {false, true}) {
            var armed = new java.util.concurrent.atomic.AtomicInteger();
            var b = new PlanningBudget(0, 100_000, 100_000, disabled ? 0 : 4096, 1L << 20,
                    () -> armed.get() > 0 && armed.decrementAndGet() == 0, System::nanoTime);
            try (var root = new ExactRevisedProgram(2, current, COST, b)) {
                while (!root.step()) {}
                long before = b.threadTicks(), held = b.reservedBytes();
                if (!disabled) {
                    long room = b.availableBytes();
                    b.reserve(room);
                    try (var guard = b.retained((bytes, pressure) -> { throw new AssertionError("Snapshot reclaimed"); })) {
                        check(root.snapshot() == null, "Snapshot ignored memory");
                    } finally { b.release(room); }
                    armed.set(3);
                    try { root.snapshot(); throw new AssertionError("Cancelled before publication"); }
                    catch (java.util.concurrent.CancellationException expected) { /* May retry with a fresh grant. */ }
                    check(b.reservedBytes() == held, "Snapshot leaked after cancellation");
                }
                try (var basis = root.snapshot()) {
                    check((basis == null) == disabled && (b.cachePreparationWork() == 0) == disabled,
                            "Revised snapshot ignored write admission");
                }
                check(b.threadTicks() == before && b.reservedBytes() == held, "Basis preparation borrowed search");
            }
            check(b.reservedBytes() == 0, "Revised workspace leak");
        }
    }
}
