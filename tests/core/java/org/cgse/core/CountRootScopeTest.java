// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** Check that verifying a local scope cannot hide an independently present full root. */
public final class CountRootScopeTest {
    private static final long WORK = 100_000;
    private static final List<CountProof.Row> ROWS = List.of(
            new CountProof.Row(Map.of(0, ONE), ONE.negate()),
            new CountProof.Row(Map.of(0, ONE.negate()), ZERO),
            new CountProof.Row(Map.of(0, ONE), ONE));

    private static CountRootProof.Target add(CountProof.Journal journal, GraphMode mode) {
        var scope = new CountRootProof.Coordinates(mode, List.of(52));
        var target = new CountRootProof.Target(scope, ROWS);
        var input = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), ONE.negate()));
        var budget = new PlanningBudget(0, 1_000_000, 4L << 20, () -> false, System::nanoTime);
        budget.proofJournal(journal);
        int prior = journal.entries().size();
        try (var solver = new CountCdcl(input, new BigInteger[] { ZERO }, new BigInteger[] { ONE },
                budget, 32768, CountCdcl.Branching.ACTIVITY, new CountProof.Source(journal, scope))) {
            while (!solver.step()) {}
            if (!solver.infeasible()) throw new AssertionError("Fixture");
        }
        var entry = journal.entries().get(prior);
        if (CountRootProof.verify(target, new CountRootProof.Leaf(scope, entry), WORK) != VERIFIED)
            throw new AssertionError("No valid evidence for " + mode);
        return target;
    }

    public static void main(String[] args) {
        var journal = new CountProof.Journal(1L << 20);
        var restricted = add(journal, GraphMode.ACYCLIC);
        var full = add(journal, GraphMode.FULL);
        if (CountProof.verify(restricted, journal, WORK) != VERIFIED) throw new AssertionError("First root");
        var selected = journal.root();
        if (CountRootProof.verify(full, selected, WORK) == VERIFIED) throw new AssertionError("Wrong domain");
        var verdict = CountProof.verify(full, journal, WORK);
        if (verdict != VERIFIED) throw new AssertionError("Matching FULL evidence hidden by first root " + verdict);
        if (journal.root() != selected) throw new AssertionError("Original root displaced");
    }
}
