// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;

import static java.math.BigInteger.*;

/** Two live search tables share a planner budget. Optional recording must not displace either table. */
public final class SeparatorDeferredProofTest {
    static final long WORK = 60_000_000, CAP = 32L << 20;
    static final BigInteger[] LOW = { ZERO, ZERO, ZERO };

    static List<ExactLinearProgram.Constraint> input(int sign, int rhs) {
        var s = valueOf(sign);
        return List.of(new ExactLinearProgram.Constraint(Map.of(0, s, 1, s, 2, s), valueOf(rhs)));
    }

    static BigInteger[] point(int value) {
        return new BigInteger[]{valueOf(value), valueOf(value), valueOf(value)};
    }

    static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    static void replay(CountProof.Journal journal) throws Exception {
        var file = Files.createTempFile("deferred-separator-", ".cgp");
        try {
            journal.write(file);
            var restored = CountProof.read(file);
            check(journal.entries().equals(restored.entries()) && journal.truncated() == restored.truncated(), "wire");
            for (var proof : restored.entries())
                check(CountProof.verify(proof, WORK) == CountProof.Verdict.VERIFIED, "invalid proof");
        } finally { Files.deleteIfExists(file); }
    }

    record Result(boolean secondSolved, long afterTwo, long peak, long ticks, int entries, boolean truncated) {}

    static Result overlap(long cap, boolean unsat) throws Exception {
        var budget = new PlanningBudget(0, WORK, 14000, () -> false, System::nanoTime);
        var journal = cap == 0 ? null : new CountProof.Journal(cap);
        budget.proofJournal(journal);
        long afterTwo;
        boolean solved;
        try (var first = new CountSeparator(input(1, 0), LOW, point(3), budget)) {
            while (first.progress() < 2) check(!first.step(), "missing first support table");
            afterTwo = budget.reservedBytes();
            var secondRows = unsat ? input(1, -1) : input(-1, -9);
            try (var second = new CountSeparator(secondRows, LOW, point(3), budget)) {
                while (!second.step()) {}
                solved = unsat ? second.infeasible() : Arrays.equals(second.counts(), point(3));
                check(unsat ? second.counts() == null : !second.infeasible(), "wrong second result");
            }
            while (!first.step()) {}
            check(Arrays.equals(first.counts(), LOW) && !first.infeasible(), "lost first witness");
        }
        check(budget.reservedBytes() == 0, "workspace leak");
        if (journal != null) replay(journal);
        return new Result(solved, afterTwo, budget.peakBytes(), budget.searchTicks(),
                journal == null ? 0 : journal.entries().size(), journal != null && journal.truncated());
    }

    private static void coverage(boolean unsat) throws Exception {
        var off = overlap(0, unsat);
        check(off.secondSolved, "bad control");
        for (long cap : new long[]{1, CAP}) {
            var on = overlap(cap, unsat);
            check(on.secondSolved && off.afterTwo == on.afterTwo && off.peak == on.peak && off.ticks == on.ticks,
                    "journal displaced another table " + off + " " + on);
            check(cap == 1 ? on.truncated && on.entries == 0 : !on.truncated && on.entries == 2, "archive status");
        }
    }

    private static void resume() throws Exception {
        var budget = new PlanningBudget(0, WORK, 8192, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(CAP);
        budget.proofJournal(journal);
        int stops = 0;
        try (var search = new CountSeparator(input(1, 0), LOW, point(7), budget, 1024).retained()) {
            do {
                if (search.paused()) {
                    stops++;
                    check(journal.entries().isEmpty() && !search.infeasible(), "partial publication");
                    search.resume(137);
                }
                while (!search.step()) {}
            } while (search.paused());
            check(stops > 0 && Arrays.equals(search.counts(), LOW), "resume result");
            var previous = budget.nodes();
            check(search.step() && previous == budget.nodes(), "completed search replayed");
        }
        check(!journal.truncated() && journal.entries().size() == 1, "missing replay");
        check(journal.entries().get(0).forbidden().size() == 630, "partial or duplicated tuples");
        check(budget.reservedBytes() == 0, "resume leak");
        replay(journal);
    }

    private static void overflow() throws Exception {
        var budget = new PlanningBudget(0, WORK, CAP, () -> false, System::nanoTime);
        var j = new CountProof.Journal(CAP);
        budget.proofJournal(j);
        try (var search = new CountSeparator(input(1, 0), LOW, point(19), budget)) {
            while (!search.step()) {}
            check(Arrays.equals(search.counts(), LOW), "lost large witness");
        }
        check(budget.peakBytes() < 8192 && budget.reservedBytes() == 0, "excess recording");
        check(j.entries().isEmpty() && j.truncated(), "overlong archive published");
        replay(j);
    }

    public static void main(String[] args) throws Exception {
        coverage(false);
        coverage(true);
        resume();
        overflow();
        System.out.println("Separator workspace isolation, resume, overflow and replay passed");
    }
}
