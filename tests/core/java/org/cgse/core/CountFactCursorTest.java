// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Every row 2x <= 3 proves x <= 1, equivalently the unit nogood x >= 2. */
public final class CountFactCursorTest {
    private static final int FACTS = 48;
    private static final int COLUMNS = 80;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static ExactLinearProgram.Constraint row(int i, BigInteger a, BigInteger b) {
        return new ExactLinearProgram.Constraint(Map.of(i, a), b);
    }

    private static void pressure(PlanningBudget budget, Runnable operation) {
        long held = budget.availableBytes();
        budget.reserve(held);
        try {
            operation.run();
        } finally {
            budget.release(held);
        }
    }

    private static void bounds(CountModelViews models, CountModelViews.View foreign, CountLcg solver, PlanningBudget budget) {
        var view = models.original();
        var cap = view.upper().clone();
        Arrays.fill(cap, 1, FACTS, ONE);
        var cursor = new CountModelViews.BoundCursor();
        check(!models.publishBounds(foreign, view.lower(), cap), "foreign bound accepted");
        check(models.publishBounds(view, view.lower(), cap), "initial publication failed");
        check(models.importProofBounds(foreign, cursor, solver) == 0, "foreign bound reader");
        // Yield at the first certified implication. No grant chosen by a
        // verifier can skip the rest of the immutable version.
        var queue = new AnytimeQueue(budget);
        var job = queue.add("proof");
        int received;
        try (var turn = queue.select().begin()) {
            received = models.importProofBounds(view, cursor, solver);
        }
        job.finish();
        check(received > 0 && received < FACTS - 1, "expected a partial first delivery");
        // A new fact behind the reader must not displace the unread tail.
        cap[0] = ONE;
        check(models.publishBounds(view, view.lower(), cap) && models.boundVersion() == 2, "missing update");
        check(models.domains(view).upper()[0].equals(TWO), "shared bound became a proof axiom");
        int offset = cursor.next;
        pressure(budget, () -> {
            check(models.importProofBounds(view, cursor, solver) == 0 && cursor.waiting(), "scratch not blocked");
            check(cursor.next == offset, "bound reader skipped a blocked coordinate");
        });
        for (int i = 0; i <= FACTS && received < FACTS; i++) received += models.importProofBounds(view, cursor, solver);
        check(received == FACTS && !cursor.waiting(), "missing bound or tail");
        models.importProofBounds(view, cursor, solver); // Finish a page ending on the last accepted coordinate.
        long work = budget.searchWork();
        check(models.importProofBounds(view, cursor, solver) == 0 && work == budget.searchWork(), "replayed bound page");
    }

    private static void stream(boolean cuts, CountModelViews models, CountModelViews.View foreign,
                               CountLcg solver, PlanningBudget budget) {
        var view = models.original();
        var rows = new ArrayList<CountLpLearning.Cut>();
        var nogoods = new ArrayList<CountConflict>();
        for (int i = 0; i < FACTS; i++) {
            rows.add(new CountLpLearning.Cut(row(i, ONE, ONE), Map.of(i, ONE), TWO));
            nogoods.add(new CountConflict(List.of(row(i, ONE.negate(), TWO.negate()))));
        }
        var writer = new CountFactCursor();
        var reader = new CountFactCursor();
        var scope = models.domains(view);
        class Channel {
            void send(CountModelViews.View source, int end) {
                if (cuts) models.publishCuts(source, rows.subList(0, end), writer, this);
                else models.publishConflicts(source, scope, nogoods.subList(0, end), writer, this);
            }
            int receive(CountModelViews.View destination) {
                return cuts ? models.importCuts(destination, reader, solver, solver) :
                        models.importConflicts(destination, reader, solver, solver);
            }
        }
        var channel = new Channel();
        channel.send(foreign, 1);
        check(writer.next == 0, "foreign publication");
        channel.send(view, 1);
        pressure(budget, () -> {
            channel.send(view, 2);
            check(writer.waiting() && writer.next == 1, "publication skipped the blocked fact");
        });
        channel.send(view, FACTS);
        check(writer.next == FACTS && (cuts ? models.cutVersion() : models.conflictVersion()) == FACTS, "missing publication");
        check(channel.receive(foreign) == 0 && reader.next == 0, "foreign recipient");
        pressure(budget, () -> {
            check(channel.receive(view) == 0 && reader.waiting(), "solver workspace not blocked");
            check(reader.next == 0 && !reader.recorded(budget.proofJournal()),
                    "Zero space cannot certify a transfer");
            long work = budget.searchWork();
            check(channel.receive(view) == 0 && work == budget.searchWork(), "busy retry under pressure");
        });
        int received = 0;
        while (reader.next < FACTS) {
            int before = reader.next;
            received += channel.receive(view);
            check(reader.next > before, "reader stuck after pressure");
        }
        check(received == FACTS, "missing accepted fact");
        long work = budget.searchWork();
        channel.send(view, FACTS);
        check(channel.receive(view) == 0 && work == budget.searchWork(), "replayed stable stream");
    }

    /** Hold all remaining space only after the journal has accepted the proof.
     * The reader retries the destination without appending a duplicate certificate. */
    private static void recorded(boolean cuts) {
        var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(1L << 20);
        budget.proofJournal(journal);
        var rows = List.of(row(0, TWO, valueOf(3)));
        var lo = new BigInteger[]{ZERO};
        var hi = new BigInteger[]{TWO};
        var cursor = new CountFactCursor();
        try (var models = CountModelViews.create(rows, lo, hi, budget);
             var solver = new CountLcg(rows, lo, hi, budget);
             var linear = CountViewCuts.create(budget, models.original());
             var conflicts = CountViewConflicts.create(budget, models.original())) {
            var v = models.original();
            int first;
            if (cuts) {
                linear.publish(v, List.of(new CountLpLearning.Cut(row(0, ONE, ONE), Map.of(0, ONE), TWO)), 0, v);
                first = linear.transfer(v, cursor, solver, value -> {
                    pressure(budget, () -> check(!solver.learn(value, cursor), "Unfunded cut"));
                    return false;
                });
            } else {
                var clause = new CountConflict(List.of(row(0, ONE.negate(), TWO.negate())));
                conflicts.publish(v, lo, hi, List.of(clause), 0, v);
                first = conflicts.transfer(v, cursor, solver, value -> {
                    pressure(budget, () -> check(!solver.learn(value, cursor), "Unfunded clause"));
                    return false;
                });
            }
            check(first == 0 && cursor.waiting() && cursor.next == 0 && cursor.recorded(journal),
                    "Lost pending certificate");
            int copied = cuts ? linear.transfer(v, cursor, solver, item -> solver.learn(item, cursor)) :
                    conflicts.transfer(v, cursor, solver, item -> solver.learn(item, cursor));
            check(copied == 1 && cursor.next == 1 && !cursor.waiting(), "Lost certified fact");
            check(journal.affine().size() + journal.affineConflicts().size() == 1, "Duplicate proof");
            while (!solver.step()) {}
            check(!solver.infeasible() && solver.counts() != null && solver.counts()[0].compareTo(ONE) <= 0,
                    "Invalid destination witness");
        }
        check(budget.reservedBytes() == 0, "Leaked receipt workspace");
    }

    private static void run(String mode) {
        boolean cuts = mode.equals("cuts");
        if (!mode.equals("bounds")) recorded(cuts);
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(32L << 20);
        budget.proofJournal(journal);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var low = new BigInteger[COLUMNS];
        var high = new BigInteger[COLUMNS];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, TWO);
        var expected = new HashSet<CountProof.Row>();
        for (int i = 0; i < FACTS; i++) {
            rows.add(row(i, TWO, valueOf(3)));
            expected.add(CountProof.row(cuts ? row(i, ONE, ONE) : row(i, ONE.negate(), TWO.negate())));
        }
        try (var models = CountModelViews.create(rows, low, high, budget);
             var other = CountModelViews.create(rows, low, high, budget);
             var solver = new CountLcg(rows, low, high, budget)) {
            if (mode.equals("bounds")) bounds(models, other.original(), solver, budget);
            else stream(cuts, models, other.original(), solver, budget);
            for (var proof : journal.affine()) {
                check(CountAffineProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED, "invalid cut proof");
                check(cuts && expected.remove(proof.targetCut()), "unexpected or repeated cut");
            }
            for (var proof : journal.affineConflicts()) {
                check(CountAffineConflictProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED, "invalid unit proof");
                check(!cuts && proof.originalClause().size() == 1 && expected.remove(proof.originalClause().get(0)),
                        "unexpected or repeated unit");
            }
            check(!journal.truncated() && expected.isEmpty(), "incomplete journal");
        } finally {
            check(budget.reservedBytes() == 0, "leaked cursor workspace");
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"cuts", "conflicts", "bounds"} : args) run(mode);
    }
}
