// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** Independent subset enumeration and original-coordinate checks for the four-list candidate path. */
public final class CountResidueJoinTest {
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {}
    private record Result(BigInteger[] counts, long work, int pauses) {}

    public static void main(String[] args) throws Exception {
        smallOracle();
        continuation();
        limits();
        scope();
        expandedHalves();
        skewedBuckets();
        parallel();
        System.out.println("Residue join: 240 finite models / 720 orders; signed and duplicate sums; " +
                "continuation, skewed tables, original bounds, cancellation and shared budgets passed");
    }

    private static void smallOracle() {
        Random random = new Random(490821);
        int sat = 0, unsat = 0, full = 0;
        long assignments = 0;
        for (int seed = 0; seed < 240; seed++) {
            int n = 6 + seed % 8;
            long[] values = new long[n];
            long target = 0;
            for (int i = 0; i < n; i++) {
                values[i] = ((long) (random.nextInt(33) - 16) << (seed % 3 * 17)) + random.nextInt(3) - 1;
                if (random.nextBoolean()) target += values[i];
            }
            if (seed % 3 == 0) target += 257;
            boolean feasible = false;
            for (int mask = 0; mask < 1 << n; mask++) feasible |= sum(values, mask) == target;
            assignments += 1 << n;
            if (feasible) sat++; else unsat++;
            for (int order = 0; order < 3; order++) {
                if (order > 0) for (int i = n - 1; i > 0; i--) {
                    int other = random.nextInt(i + 1);
                    long value = values[i]; values[i] = values[other]; values[other] = value;
                }
                long span = 0;
                for (long value : values) span += Math.abs(value);
                var shape = CountResidueJoin.Shape.create(n, span);
                var budget = budget(4_000_000, 32L << 20);
                try (var join = new CountResidueJoin(values, target, budget, shape)) {
                    while (!join.step()) {}
                    long mask = join.candidate();
                    if (mask >= 0) check(mask < 1L << n && sum(values, mask) == target, "Invalid subset witness");
                    check(feasible || mask < 0, "Contradicted independent exhaustive oracle");
                    if (budget.diagnostics().contains("truncated=0")) {
                        check((mask >= 0) == feasible, "Untruncated join lost a finite subset");
                        full++;
                    }
                    long before = budget.searchWork();
                    check(join.step() && before == budget.searchWork(), "Completed join repeated work");
                }
                check(budget.reservedBytes() == 0, "Oracle join leaked memory");
            }
        }
        check(sat >= 100 && unsat >= 40 && full >= 650, "Insufficient oracle coverage");
        System.out.println("Independent subset assignments=" + assignments + "; SAT=" + sat + "; UNSAT=" + unsat + "; untruncated=" + full);
    }

    private static Model model(int variables, int seed, int offsetBits) {
        Random random = new Random(509201L + seed);
        var forward = new LinkedHashMap<Integer, BigInteger>();
        var reverse = new LinkedHashMap<Integer, BigInteger>();
        BigInteger[] low = new BigInteger[variables], high = new BigInteger[variables];
        BigInteger target = BigInteger.ZERO;
        for (int i = 0; i < variables; i++) {
            low[i] = BigInteger.ONE.shiftLeft(offsetBits).add(BigInteger.valueOf(random.nextInt(11) - 5));
            if (i % 3 == 0) low[i] = low[i].negate();
            high[i] = low[i].add(BigInteger.ONE);
            BigInteger coefficient = BigInteger.valueOf((1 << 18) + random.nextInt(1 << 18));
            if (i % 5 == 0) coefficient = coefficient.negate();
            forward.put(i, coefficient);
            reverse.put(i, coefficient.negate());
            target = target.add(coefficient.multiply(random.nextBoolean() ? low[i] : high[i]));
        }
        return new Model(List.of(new ExactLinearProgram.Constraint(forward, target),
                new ExactLinearProgram.Constraint(reverse, target.negate())), low, high);
    }

    private static Result solve(Model model, long quantum) {
        var budget = budget(20_000_000, 128L << 20);
        Result result;
        int pauses = 0;
        try (var match = new CountMeetInMiddle(model.rows, model.low, model.high, budget)) {
            try {
                pauses = CountFrontierChecks.finish(match, budget, quantum);
            } catch (PlanningBudget.Exhausted stop) {
                // An unrepresentable primitive may be attempted by the general
                // BigInteger enumerator. A budget refusal gives no negative
                // answer. Planted joins and the finite controls must deliver.
                if (stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT || !budget.workRejected() ||
                        match.counts() != null || match.infeasible()) throw stop;
            }
            check(!match.infeasible(), "Candidate-only join claimed infeasibility");
            if (match.counts() != null) check(valid(model, match.counts()), "Witness escaped original coordinates");
            result = new Result(match.counts(), budget.searchWork(), pauses);
        }
        check(budget.reservedBytes() == 0, "Matching workspace leaked");
        return result;
    }

    private static void continuation() {
        for (int seed = 0; seed < 12; seed++) {
            Model model = model(41 + seed, seed, seed % 2 == 0 ? 100 : 1100);
            Result sliced = solve(model, 53), whole = solve(model, 0);
            check(sliced.counts != null, "Planted matching instance was not solved");
            verifyJoin(model);
            check(sliced.pauses > 50, "Too few retained join handoffs");
            check(Arrays.equals(sliced.counts, whole.counts) && sliced.work == whole.work,
                    "Paused join rebuilt or discarded paid work");
        }
    }

    private static void verifyJoin(Model model) {
        int n = model.low.length;
        long[] weights = new long[n];
        var row = model.rows.get(0);
        BigInteger target = row.upper();
        for (int i = 0; i < n; i++) {
            BigInteger weight = row.terms().get(i);
            weights[i] = weight.longValueExact();
            target = target.subtract(weight.multiply(model.low[i]));
        }
        var shape = CountResidueJoin.Shape.create(n, Arrays.stream(weights).map(Math::abs).sum());
        long previousMask = -1, previousWork = -1;
        for (boolean sliced : new boolean[]{false, true}) {
            var budget = budget(20_000_000, 128L << 20);
            try (var join = new CountResidueJoin(weights, target.longValueExact(), budget, shape)) {
                if (sliced) {
                    check(CountFrontierChecks.finish(budget, 53, join::step) > 50, "Too few retained table handoffs");
                    check(join.candidate() == previousMask && budget.searchWork() == previousWork,
                            "Retained join repeated work or changed its witness");
                } else while (!join.step()) {}
                long mask = join.candidate();
                check(mask >= 0 && mask < (1L << n), "Retained join lost the planted subset");
                var point = model.low.clone();
                for (int i = 0; i < n; i++) if ((mask & (1L << i)) != 0) point[i] = model.high[i];
                check(valid(model, point), "Restored four-list choice failed its original rows");
                previousMask = mask;
                previousWork = budget.searchWork();
            }
            check(budget.reservedBytes() == 0, "Retained join leaked");
        }
    }

    private static void limits() {
        long[] values = new long[48];
        for (int i = 0; i < values.length; i++) values[i] = (1L << 32) + 1009L * i * i;
        long span = Arrays.stream(values).sum(), target = span / 2;
        var shape = CountResidueJoin.Shape.create(values.length, span);
        for (int mode = 0; mode < 3; mode++) {
            var budget = budget(mode == 0 ? 100 : 20_000_000, mode == 1 ? shape.bytes() - 1 : 128L << 20);
            boolean interrupted = false;
            try (var join = new CountResidueJoin(values, target, budget, shape)) {
                if (mode == 2) {
                    while (budget.searchWork() < 100) check(!join.step(), "Expected quarter construction");
                    budget.cancel();
                }
                while (!join.step()) {}
                check(mode == 1 && join.candidate() < 0, "Refusal exposed a candidate");
            } catch (PlanningBudget.Exhausted limit) {
                check(mode == 0 && limit.limit() == PlanningStatus.Stop.SEARCH_LIMIT, "Wrong work refusal");
                interrupted = true;
            } catch (CancellationException cancelled) {
                check(mode == 2, "Unexpected cancellation");
                interrupted = true;
            }
            check(mode == 1 || interrupted, "Work/cancellation ignored");
            check(budget.reservedBytes() == 0, "Interrupted quarter lists leaked");
        }
        check(CountResidueJoin.Shape.create(61, span) == null && CountResidueJoin.Shape.create(48, Long.MAX_VALUE) == null,
                "Invalid shape admitted");
    }

    private static void expandedHalves() {
        for (int n : new int[]{53, 59, 60}) {
            Model m = model(n, 71 + n, 100);
            var b = budget(2_000_000, 8L << 20);
            try (var match = new CountMeetInMiddle(m.rows, m.low, m.high, b)) {
                CountFrontierChecks.finish(match, b, 4096);
                check(!match.infeasible() && match.counts() != null && valid(m, match.counts()),
                        "Lost original-coordinate mask in expanded address range");
            }
            check(b.reservedBytes() == 0 && b.peakBytes() <= 8L << 20, "Expanded join escaped request");
        }
        long span = 1L << 48;
        var full = CountResidueJoin.Shape.create(48, span);
        var fit = full.fit(1L << 20);
        check(fit != null && fit.bytes() <= 1L << 20 && fit.residueBits() > full.residueBits() &&
                fit.fit(1024) == null, "Failed to trade groups for actual memory");
    }

    private static void scope() {
        Model base = model(48, 83, 100);
        var rows = new ArrayList<>(base.rows);
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO, 1, BigInteger.valueOf(3)),
                base.low[0].multiply(BigInteger.TWO).add(base.low[1].multiply(BigInteger.valueOf(3))).add(BigInteger.TWO)));
        solve(new Model(rows, base.low, base.high), 0);
        BigInteger scale = BigInteger.ONE.shiftLeft(65);
        var wideRows = new ArrayList<ExactLinearProgram.Constraint>();
        // Coprime low bits keep normalization from erasing the unsafe prefix.
        var terms = new LinkedHashMap<Integer, BigInteger>();
        BigInteger target = BigInteger.ZERO;
        for (int i = 0; i < 48; i++) {
            BigInteger coefficient = scale.multiply(BigInteger.valueOf(i + 1)).add(BigInteger.ONE);
            terms.put(i, coefficient);
            target = target.add(coefficient.multiply(i % 2 == 0 ? base.low[i] : base.high[i]));
        }
        var opposite = new LinkedHashMap<Integer, BigInteger>();
        terms.forEach((id, a) -> opposite.put(id, a.negate()));
        wideRows.add(new ExactLinearProgram.Constraint(terms, target));
        wideRows.add(new ExactLinearProgram.Constraint(opposite, target.negate()));
        solve(new Model(wideRows, base.low, base.high), 0);

        // The two zero-origin controls each have the same candidate if a
        // signature drops the extra row or loses the high bits. The true
        // answer switches between a unique assignment and no assignment.
        for (boolean wide : new boolean[]{false, true}) {
            for (boolean feasible : new boolean[]{false, true}) scopeOracle(wide, feasible);
        }
    }

    private static void scopeOracle(boolean wide, boolean feasible) {
        int n = 10;
        BigInteger[] low = new BigInteger[n], high = new BigInteger[n];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.ONE);
        var terms = new LinkedHashMap<Integer, BigInteger>();
        var opposite = new LinkedHashMap<Integer, BigInteger>();
        BigInteger scale = BigInteger.ONE.shiftLeft(65);
        for (int i = 0; i < n; i++) {
            BigInteger weight = wide ? scale.multiply(BigInteger.valueOf(i + 1)).add(BigInteger.ONE)
                    : i < 2 ? BigInteger.ONE : BigInteger.ONE.shiftLeft(i);
            terms.put(i, weight);
            opposite.put(i, weight.negate());
        }
        BigInteger target = wide ? scale.multiply(BigInteger.valueOf(feasible ? n : n + 1)).add(BigInteger.ONE) : BigInteger.ONE;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(terms, target));
        rows.add(new ExactLinearProgram.Constraint(opposite, target.negate()));
        if (!wide) rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO, 1, BigInteger.valueOf(3)),
                feasible ? BigInteger.TWO : BigInteger.ONE));
        var model = new Model(rows, low, high);
        var expected = low.clone();
        expected[wide ? n - 1 : 0] = BigInteger.ONE;
        int choices = 0;
        for (int mask = 0; mask < 1 << n; mask++) {
            var point = low.clone();
            for (int i = 0; i < n; i++) if ((mask & (1 << i)) != 0) point[i] = BigInteger.ONE;
            if (valid(model, point)) {
                check(Arrays.equals(point, expected), "Unexpected assignment in scope oracle");
                choices++;
            }
        }
        check(choices == (feasible ? 1 : 0), "Invalid scope control");
        var budget = budget(1_000_000, 32L << 20);
        try (var match = new CountMeetInMiddle(rows, low, high, budget)) {
            CountFrontierChecks.finish(match, budget, 17);
            check(match.infeasible() == !feasible && Arrays.equals(match.counts(), feasible ? expected : null),
                    "Signature dropped an active row or truncated the original coefficients");
        }
        check(budget.reservedBytes() == 0, "Scoped matching leaked");
    }

    private static void skewedBuckets() {
        long[] values = new long[12];
        for (int i = 0; i < 6; i++) { values[i] = 2L << i; values[i + 6] = 1000 + (1L << i); }
        var shape = CountResidueJoin.Shape.create(12, Arrays.stream(values).sum());
        var budget = budget(100_000, 32L << 20);
        try (var join = new CountResidueJoin(values, 1_000_000, budget, shape)) {
            while (!join.step()) {}
            check(join.candidate() < 0 && budget.diagnostics().contains("truncated=") &&
                    !budget.diagnostics().contains("truncated=0"), "Skewed-table boundary not exercised");
        }
        check(budget.reservedBytes() == 0, "Truncated table leaked");
    }

    private static void parallel() throws Exception {
        Model model = model(44, 31, 100);
        for (long work : new long[] {20_000, 2_000_000}) {
            var budget = budget(work, 64L << 20);
            var executor = Executors.newFixedThreadPool(4);
            try {
                var receipts = new java.util.concurrent.atomic.AtomicLong();
                var refused = new java.util.concurrent.atomic.AtomicLong();
                var tasks = new ArrayList<Callable<Boolean>>();
                for (int i = 0; i < 4; i++) tasks.add(() -> {
                    long mark = budget.threadSearchTicks();
                    long before = budget.measuredWorker().refusedTicks;
                    try (var match = new CountMeetInMiddle(model.rows, model.low, model.high, budget)) {
                        CountFrontierChecks.finish(match, budget, 113);
                        check(!match.infeasible(), "Parallel candidate became a negative proof");
                        if (match.counts() != null) check(valid(model, match.counts()), "Parallel reconstruction failed");
                        return match.counts() != null;
                    } catch (PlanningBudget.Exhausted limit) {
                        check(limit.limit() == PlanningStatus.Stop.SEARCH_LIMIT, "Wrong parallel limit");
                        return false;
                    } finally {
                        receipts.addAndGet(budget.threadSearchTicks() - mark);
                        refused.addAndGet(budget.measuredWorker().refusedTicks - before);
                    }
                });
                int solved = 0;
                for (var result : executor.invokeAll(tasks)) if (result.get()) solved++;
                check(receipts.get() > 0 && PlanningBudget.units(receipts.get()) == budget.searchWork(),
                        "Worker receipts and shared join cost disagree");
                // A refused join debit can contain a whole batch. Reconcile exact ticks
                // independently of how many workers happened to hit that boundary.
                long paid = budget.admittedTicks(false);
                check(paid <= work * PlanningBudget.WORK_SCALE && receipts.get() == paid + refused.get(),
                        "Rejected work was admitted or a worker receipt was lost");
                if (work == 2_000_000) check(solved == 4 && refused.get() == 0, "Failed dense join");
                else {
                    // Solving all four with less work is legal. Prove the shared cap with
                    // a known, inelastic debit instead of requiring a failed search.
                    System.out.println("Join coverage at " + work + " work: " + solved + "/4");
                    sharedLimit(executor);
                }
            } finally {
                executor.shutdownNow();
                check(executor.awaitTermination(10, TimeUnit.SECONDS), "Join workers remained live");
            }
            check(budget.reservedBytes() == 0, "Shared join memory leaked");
        }
    }

    private static void sharedLimit(ExecutorService executor) throws Exception {
        int workers = 4, perWorker = 5_000;
        var budget = budget((long) workers * perWorker, 64L << 20);
        var barrier = new CyclicBarrier(workers);
        Callable<Integer> task = () -> {
            barrier.await(10, TimeUnit.SECONDS);
            int paid = 0;
            try {
                while (paid <= perWorker) {
                    budget.charge(1);
                    paid++;
                }
            } catch (PlanningBudget.Exhausted e) {
                check(e.limit() == PlanningStatus.Stop.SEARCH_LIMIT, "Wrong scripted stop");
            }
            return paid;
        };
        int total = 0, rejected = 0;
        for (var job : executor.invokeAll(Collections.nCopies(workers, task))) {
            int paid = job.get();
            total += paid;
            if (paid <= perWorker) rejected++;
        }
        check(total == workers * perWorker && rejected > 0, "Workers did not share one search credit");
        check(budget.searchWork() == total + rejected && budget.reservedBytes() == 0,
                "Failed attempts must not grant work or leak memory");
    }

    private static long sum(long[] values, long mask) {
        long result = 0;
        for (int i = 0; i < values.length; i++) if ((mask & (1L << i)) != 0) result += values[i];
        return result;
    }

    private static boolean valid(Model model, BigInteger[] point) {
        for (int i = 0; i < point.length; i++)
            if (point[i].compareTo(model.low[i]) < 0 || point[i].compareTo(model.high[i]) > 0) return false;
        for (var row : model.rows) {
            BigInteger sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static PlanningBudget budget(long work, long memory) {
        return new PlanningBudget(0, work, memory, () -> false, System::nanoTime);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
