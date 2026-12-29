// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** Arithmetic has closed the final decision diagram. Change or fail the
 * export during construction of the certificate from the original rows. */
public final class CountArchiveFailureTest {
    private static final class Inputs extends AbstractList<ExactLinearProgram.Constraint> {
        private final List<ExactLinearProgram.Constraint> rows;
        private final String mode;
        private final PlanningBudget budget;
        private final CountProof.Journal next;
        private CountDecisionDiagram owner;
        private int observed;

        Inputs(String mode, PlanningBudget budget, CountProof.Journal next) {
            this.mode = mode;
            this.budget = budget;
            this.next = next;
            var one = BigInteger.ONE;
            rows = List.of(new ExactLinearProgram.Constraint(Map.of(0,one), BigInteger.ZERO),
                           new ExactLinearProgram.Constraint(Map.of(0,one.negate()), one.negate()));
        }

        public int size() { return rows.size(); }
        public ExactLinearProgram.Constraint get(int index) {
            // Arithmetic is closed, but the source rows have not yet been archived.
            if (observed == 0 && owner != null && owner.infeasible()) {
                observed++;
                switch (mode) {
                    case "switch" -> budget.proofJournal(next);
                    case "cancel" -> throw new CompletionException(new CancellationException());
                    case "fatal" -> throw new CompletionException(new LinkageError());
                    case "memory" -> throw new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT);
                    case "time" -> throw new PlanningBudget.Exhausted(PlanningBudget.Limit.TIMEOUT);
                    default -> throw new IllegalStateException("archive offline");
                }
            }
            return rows.get(index);
        }
    }

    private static void test(String mode) {
        var b = new PlanningBudget(0, 1_000_000, 4L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(1L << 20);
        var next = new CountProof.Journal(1L << 20);
        b.proofJournal(journal);
        var rows = new Inputs(mode,b,next);
        try (var s = new CountDecisionDiagram(rows, new BigInteger[]{BigInteger.ZERO},
                new BigInteger[]{BigInteger.ONE}, b)) {
            rows.owner = s;
            try {
                while (!s.step()) {}
                if (mode.equals("cancel") || mode.equals("fatal")) throw new AssertionError("hidden signal");
            } catch (CancellationException signal) {
                if (!mode.equals("cancel")) throw signal;
                return;
            } catch (LinkageError signal) {
                if (!mode.equals("fatal")) throw signal;
                return;
            }
            long work = b.nodes();
            if (!s.infeasible() || s.counts()!=null || !s.step() || b.nodes()!=work)
                throw new AssertionError("lost or replayed arithmetic proof "+ mode);
            if (mode.equals("switch")) {
                if (journal.diagrams().size()!=1 || !next.diagrams().isEmpty() ||
                        CountProof.verify(journal.diagrams().get(0),1_000_000)!=CountProof.Verdict.VERIFIED)
                    throw new AssertionError("split export");
            } else if (!journal.truncated() || !journal.diagrams().isEmpty()) throw new AssertionError("unflagged export");
        } finally {
            if (rows.observed != 1 || b.reservedBytes()!=0) throw new AssertionError("missed failure or memory leak");
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length==0 ? new String[]{"switch", "memory", "time", "cancel", "fatal", "error"}:args)
            test(mode);
    }
}
