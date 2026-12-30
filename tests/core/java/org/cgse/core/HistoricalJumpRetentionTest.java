// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.math.BigInteger.*;
import static org.cgse.core.HistoricalCountAssertions.row;

/** Both JumpRetainedProbe variants draw the same systems. The old 1024/8192
 * private grants now exercise owner turns without partitioning the request. */
public final class HistoricalJumpRetentionTest {
    private static final long MEMORY = 64L << 20;
    private static final BigInteger[] LOW = {ZERO, ZERO, ZERO}, HIGH = {ONE, ONE, ONE};
    // At least two binary values must be one, but their sum cannot exceed one.
    private static final List<ExactLinearProgram.Constraint> UNSAT = List.of(
            row(-1, -1, -1, 0), row(-1, 0, -1, -1), row(-1, -1, 0, -1), row(1, 1, 1, 1));
    private static int witnesses, pauses, exhausted, cancelled;

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 16_000_000, MEMORY, () -> false, System::nanoTime);
    }

    private static void released(PlanningBudget budget) {
        if (budget.reservedBytes() != 0) throw new AssertionError("Jump workspace leak");
    }

    private static void sample(Random random) {
        int n = 2 + random.nextInt(5);
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            lo[i] = valueOf(random.nextInt(5) - 2);
            hi[i] = lo[i].add(valueOf(1 + random.nextInt(4)));
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int j = 0; j < 2 + random.nextInt(10); j++) {
            var terms = new long[n];
            for (int i = 0; i < n; i++) terms[i] = random.nextInt(9) - 4;
            rows.add(row(random.nextInt(25) - 12, terms));
        }
        boolean possible = HistoricalCountAssertions.possible(rows, lo, hi);
        var budget = budget();
        try (var search = new CountJump(rows, lo, hi, budget, null)) {
            for (int visit = 0; visit < 8; visit++) {
                boolean done = CountFrontierChecks.visit(budget, 1024, search::step);
                if (search.counts() != null) {
                    if (!possible) throw new AssertionError("Witness outside the enumerated box");
                    HistoricalCountAssertions.verify(rows, lo, hi, search.counts());
                    witnesses++;
                    break;
                }
                if (done) {
                    if (!search.paused()) break;
                    search.resume();
                    pauses++;
                }
            }
        }
        released(budget);
    }

    private static final class Walk implements AutoCloseable {
        final PlanningBudget budget = budget();
        final CountJumpActivity point = new CountJumpActivity(UNSAT, LOW, HIGH, budget, null);
        final CountJump walk = new CountJump(point);
        final AnytimeQueue owner = new AnytimeQueue(budget);
        AnytimeQueue.Turn turn;
        int turns;

        Walk(long units) {
            owner.add(walk, units * PlanningBudget.WORK_SCALE, 0);
        }

        void advance() {
            if (turn == null || turn.yielded()) {
                if (turn != null) turn.close();
                turn = owner.select().begin();
                turns++;
            }
            if (walk.step()) {
                if (walk.counts() != null || !walk.paused()) throw new AssertionError("Lost stationary walk");
                pauses++;
                walk.resume();
            }
        }

        public void close() {
            if (turn != null) turn.close();
            walk.close();
            released(budget);
        }
    }

    private static void resumeEquivalence() {
        try (var a = new Walk(1024); var b = new Walk(8192)) {
            long progress = 0;
            for (int step = 0; step < 4000; step++) {
                a.advance();
                b.advance();
                CountJumpChecks.sameState(a.point, b.point);
                if (a.walk.progress() < progress || a.walk.progress() != b.walk.progress() ||
                        a.budget.searchTicks() != b.budget.searchTicks())
                    throw new AssertionError("Owner handoff changed progress or cost");
                progress = a.walk.progress();
            }
            if (a.turns <= b.turns || b.turns <= 1 || a.point.moves == 0 || a.point.bumps == 0)
                throw new AssertionError("Expected actual resumptions and perturbations");
        }
    }

    private static void interrupted(PlanningBudget budget, int remaining) {
        try (var walk = new CountJump(UNSAT, LOW, HIGH, budget, null)) {
            if (remaining >= 0) budget.charge(budget.remainingWork() - remaining);
            for (int i = 0; i < 3000; i++) {
                if (!walk.step()) continue;
                if (walk.counts() != null) throw new AssertionError("UNSAT witness");
                if (!walk.paused()) break;
                walk.resume();
            }
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT &&
                    stop.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw stop;
            exhausted++;
        } catch (CancellationException stop) {
            cancelled++;
        } finally {
            released(budget);
        }
    }

    private static void emptyResumption() {
        var b = budget();
        var point = new CountJumpActivity(UNSAT, LOW, HIGH, b, null);
        try (var walk = new CountJump(point)) {
            while (!walk.step()) {}
            if (!walk.paused()) throw new AssertionError("Missing pause");
            b.charge(b.remainingWork());
            var saved = point.values.clone();
            walk.resume();
            for (int i = 0; i < 3; i++) {
                try {
                    walk.step();
                    throw new AssertionError("Zero-quota search continued");
                } catch (PlanningBudget.Exhausted stop) {
                    if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT ||
                            !Arrays.equals(saved, point.values) || walk.counts() != null)
                        throw new AssertionError("Movement without work");
                }
            }
        }
        released(b);
    }

    private static void wide() {
        var huge = ONE.shiftLeft(160);
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, huge.negate(), 1, huge), huge.negate()));
        BigInteger[] lo = {huge, huge}, hi = {huge.add(valueOf(3)), huge.add(valueOf(3))};
        var b = budget();
        try (var walk = new CountJump(rows, lo, hi, b, null)) {
            if (!CountFrontierChecks.visit(b, 65_536, walk::step) || walk.counts() == null)
                throw new AssertionError("Missing wide witness");
            HistoricalCountAssertions.verify(rows, lo, hi, walk.counts());
        }
        released(b);
    }

    public static void main(String[] args) {
        var random = new Random(202610031);
        for (int t = 0; t < 500; t++) sample(random);
        resumeEquivalence();
        for (int work = 1; work <= 1400; work++) interrupted(budget(), work);
        for (int i = 1; i <= 1200; i++) {
            int stop = i;
            var polls = new AtomicInteger();
            interrupted(new PlanningBudget(0, 1_000_000, MEMORY,
                    () -> polls.incrementAndGet() > stop, System::nanoTime), -1);
        }
        for (int bytes = 0; bytes <= 20000; bytes += 64)
            interrupted(new PlanningBudget(0, 1_000_000, Math.max(1, bytes), () -> false, System::nanoTime), -1);
        emptyResumption();
        wide();
        if (witnesses == 0 || pauses == 0 || exhausted == 0 || cancelled == 0)
            throw new AssertionError("Missing jump coverage");
        System.out.println("PASS 500 systems, witnesses=" + witnesses + " pauses=" + pauses +
                " exhausted=" + exhausted + " cancelled=" + cancelled);
    }
}
