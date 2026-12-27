// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.BooleanSupplier;

import static java.math.BigInteger.*;

/** Fault injection. A consumer must not use a different model's pending journal receipt. */
public final class CountCursorScopeTest {
    private static final class Pressure implements BooleanSupplier {
        PlanningBudget budget;
        boolean active;
        long held;

        @Override
        public boolean getAsBoolean() {
            if (active && entries() > 0) {
                active = false;
                held = budget.availableBytes();
                budget.reserve(held);
            }
            return false;
        }

        int entries() {
            var journal = budget.proofJournal();
            return journal.affine().size() + journal.affineConflicts().size();
        }
    }

    private static ExactLinearProgram.Constraint row(BigInteger coefficient, BigInteger rhs) {
        return new ExactLinearProgram.Constraint(Map.of(0, coefficient), rhs);
    }

    private static int receive(String stream, CountFactCursor cursor, CountModelViews models, CountLcg solver, BigInteger upper) {
        var view = models.original();
        switch (stream) {
            case "bounds" -> {
                models.publishBounds(view, view.lower(), new BigInteger[]{upper});
                return models.importProofBounds(view, (CountModelViews.BoundCursor) cursor, solver);
            }
            case "cuts" -> {
                models.publishCuts(view, List.of(new CountLpLearning.Cut(row(ONE, upper), Map.of(0, ONE), TWO)), 0, models);
                return models.importCuts(view, cursor, solver, solver);
            }
            case "conflicts" -> {
                var clause = new CountConflict(List.of(row(ONE.negate(), upper.add(ONE).negate())));
                models.publishConflicts(view, models.domains(view), List.of(clause), 0, models);
                return models.importConflicts(view, cursor, solver, solver);
            }
            default -> throw new IllegalArgumentException(stream);
        }
    }

    private static void run(String stream) {
        var pressure = new Pressure();
        var budget = pressure.budget = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 8L << 20,
                pressure, System::nanoTime, true);
        var journal = new CountProof.Journal(4L << 20);
        budget.proofJournal(journal);
        var low = new BigInteger[]{ZERO};
        var high = new BigInteger[]{TWO};
        var first = List.of(row(TWO, valueOf(3)));
        var second = List.of(row(TWO, ONE));
        try (var a = CountModelViews.create(first, low, high, budget);
             var b = CountModelViews.create(second, low, high, budget);
             var left = new CountLcg(first, low, high, budget, 100_000);
             var right = new CountLcg(second, low, high, budget, 100_000)) {
            CountFactCursor cursor = stream.equals("bounds") ? new CountModelViews.BoundCursor() : new CountFactCursor();
            pressure.active = true;
            try {
                if (receive(stream, cursor, a, left, ONE) != 0 || pressure.held == 0 ||
                        !cursor.waiting() || !cursor.recorded(journal) || pressure.entries() != 1)
                    throw new AssertionError("fixture missed the pending receipt");
            } finally {
                budget.release(pressure.held);
            }
            // The same slot and journal but a new owner, receiving solver, axiom and consequence.
            try {
                receive(stream, cursor, b, right, ZERO);
                throw new AssertionError("accepted foreign " + stream + " cursor");
            } catch (IllegalArgumentException expected) {
                if (!"Foreign fact stream".equals(expected.getMessage())) throw expected;
            }
            if (pressure.entries() != 1) throw new AssertionError("foreign receipt changed stream");
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"cuts", "conflicts", "bounds"} : args) run(mode);
    }
}
