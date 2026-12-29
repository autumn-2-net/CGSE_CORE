// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** Independent finite boxes, original-coordinate witnesses and interrupted scalar tables. */
public final class CountScalarMatchingTest {
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {}
    private record Result(BigInteger[] counts, boolean infeasible, long work, int pauses, String trace) {}

    public static void main(String[] args) throws Exception {
        int scalar = 0, sat = 0, unsat = 0;
        for (int seed = 0; seed < 192; seed++) {
            Model model = model(10, seed, seed % 3 == 0);
            boolean feasible = false;
            for (int code = 0; code < 1 << model.low.length; code++) {
                BigInteger[] point = model.low.clone();
                for (int i = 0; i < point.length; i++) if ((code & 1 << i) != 0) point[i] = model.high[i];
                feasible |= valid(model, point);
            }
            if (feasible) sat++; else unsat++;
            for (int order = 0; order < 3; order++) {
                var rows = new ArrayList<>(model.rows);
                Collections.shuffle(rows, new Random(8209L * seed + order));
                Model permuted = new Model(rows, model.low, model.high);
                Result result = solve(permuted, 37);
                check((result.counts != null) == feasible && result.infeasible == !feasible,
                        "Wrong scalar conclusion: " + seed + "/" + order + "/" + result.trace);
                if (result.trace.contains("count_match_scalar")) scalar++;
            }
        }
        check(scalar >= 200 && sat >= 50 && unsat >= 30,
                "Insufficient scalar/result coverage: scalar=" + scalar + "; SAT=" + sat + "; UNSAT=" + unsat);
        reflectedMasks();
        continuation();
        limits();
        admission();
        sharedBudget();
        System.out.println("Scalar matching: 576 ordered boxes / 196608 exhaustive assignments; scalar=" + scalar +
                "; SAT=" + sat + "; UNSAT=" + unsat + "; continuations, admission, memory, cancellation and parallel caps passed");
    }

    private static Model model(int size, int seed, boolean disturb) {
        Random random = new Random(188391L + seed);
        BigInteger[] low = new BigInteger[size], high = new BigInteger[size];
        var terms = new LinkedHashMap<Integer, BigInteger>();
        var opposite = new LinkedHashMap<Integer, BigInteger>();
        BigInteger target = BigInteger.ZERO, maximum = BigInteger.ZERO;
        int bits = new int[] {0, 20, 48, 61}[Math.floorMod(seed, 4)];
        for (int i = 0; i < size; i++) {
            low[i] = BigInteger.valueOf(random.nextInt(9) - 4);
            if (seed % 7 == 0) low[i] = low[i].subtract(BigInteger.ONE.shiftLeft(100));
            high[i] = low[i].add(BigInteger.ONE);
            BigInteger a = BigInteger.valueOf(random.nextInt(15) - 7).shiftLeft(bits)
                    .add(BigInteger.valueOf(random.nextInt(3) - 1));
            if (a.signum() != 0) {
                terms.put(i, a);
                opposite.put(i, a.negate());
            }
            target = target.add(a.multiply(random.nextBoolean() ? low[i] : high[i]));
            maximum = maximum.add(a.multiply(a.signum() < 0 ? low[i] : high[i]));
        }
        if (disturb) target = target.add(BigInteger.valueOf(257));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(terms, target));
        rows.add(new ExactLinearProgram.Constraint(opposite, target.negate()));
        // This redundant inequality must not prevent the specialization; when
        // another independent row survives, the full signature must be kept.
        rows.add(new ExactLinearProgram.Constraint(terms, maximum));
        if (seed % 11 == 0) rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO, 1, BigInteger.valueOf(3)),
                low[0].multiply(BigInteger.TWO).add(low[1].multiply(BigInteger.valueOf(3))).add(BigInteger.TWO)));
        return new Model(rows, low, high);
    }

    private static Result solve(Model model, long quantum) {
        var budget = budget(20_000_000, 64L << 20);
        int pauses = 0;
        Result result;
        try (var matching = new CountMeetInMiddle(model.rows, model.low, model.high, budget)) {
            pauses = CountFrontierChecks.finish(matching, budget, quantum);
            if (matching.counts() != null) check(valid(model, matching.counts()), "Invalid original-coordinate witness");
            result = new Result(matching.counts(), matching.infeasible(), budget.searchWork(), pauses, budget.diagnostics());
        }
        check(budget.reservedBytes() == 0, "Scalar workspace leaked");
        return result;
    }

    private static void reflectedMasks() {
        // The unique solution needs the top bit of BOTH halves. A folded
        // left mask must be restored, and the right half must not be folded
        // unless the target is exactly half of the sum of all weights.
        var low = new BigInteger[32];
        var high = new BigInteger[32];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.ONE);
        var a = new LinkedHashMap<Integer, BigInteger>();
        var b = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < low.length; i++) {
            BigInteger v = BigInteger.ONE.shiftLeft(i);
            a.put(i, v);
            b.put(i, v.negate());
        }
        BigInteger target = BigInteger.valueOf(0xC1234567L);
        Model m = new Model(List.of(new ExactLinearProgram.Constraint(a, target),
                new ExactLinearProgram.Constraint(b, target.negate())), low, high);
        var budget = budget(1_000_000, 16L << 20);
        check(CountMeetInMiddle.supports(m.rows, low, high, budget), "Folded 32-bit table not admitted");
        try (var search = new CountMeetInMiddle(m.rows, low, high, budget)) {
            while (!search.step()) {}
            check(valid(m, search.counts()), "Failed to restore a reflected left mask");
        }
        check(budget.reservedBytes() == 0, "Folded table retained memory");
        // Two unit weights and multiples of four cannot make a target
        // congruent to three modulo four. The total is twice the target.
        a.put(1, BigInteger.ONE);
        b.put(1, BigInteger.ONE.negate());
        target = BigInteger.ONE.shiftLeft(31).subtract(BigInteger.ONE);
        m = new Model(List.of(new ExactLinearProgram.Constraint(a, target),
                new ExactLinearProgram.Constraint(b, target.negate())), low, high);
        var result = solve(m, 211);
        check(result.infeasible && result.counts == null && result.trace.contains("count_match_scalar"),
                "Missed infeasible central target");
    }

    private static void continuation() {
        // Even and odd turns stop in both table construction and complementary
        // lookups. Their result and charged work must equal uninterrupted work.
        for (int seed : new int[] {17, 18, 29, 30}) {
            Model model = model(26, seed, true);
            Result sliced = solve(model, 17), whole = solve(model, 0);
            check(sliced.trace.contains("count_match_scalar"), "Scalar continuation was not exercised");
            check(sliced.pauses > 100, "Too few scalar handoffs");
            check(Arrays.equals(sliced.counts, whole.counts) && sliced.infeasible == whole.infeasible &&
                    sliced.work == whole.work, "Handoff repeated or lost scalar work");
        }
    }

    private static void limits() {
        var random = new Random(929291);
        BigInteger[] low = new BigInteger[36], high = new BigInteger[36];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.ONE);
        var terms = new LinkedHashMap<Integer, BigInteger>();
        var opposite = new LinkedHashMap<Integer, BigInteger>();
        BigInteger target = BigInteger.ZERO;
        for (int i = 0; i < low.length; i++) {
            BigInteger weight = BigInteger.valueOf(1 + (random.nextLong() & ((1L << 45) - 1)));
            terms.put(i, weight);
            opposite.put(i, weight.negate());
            if (i % 2 == 0) target = target.add(weight);
        }
        Model model = new Model(List.of(new ExactLinearProgram.Constraint(terms, target),
                new ExactLinearProgram.Constraint(opposite, target.negate())), low, high);
        for (int mode = 0; mode < 4; mode++) {
            var budget = budget(mode == 0 ? 30_000 : mode == 3 ? 2048 : 20_000_000, mode == 1 ? 2L << 20 : 64L << 20);
            boolean interrupted = false;
            try (var matching = new CountMeetInMiddle(model.rows, model.low, model.high, budget)) {
                if (mode == 2) {
                    while (budget.searchWork() < 30000) check(!matching.step(), "Expected live scalar search");
                    budget.cancel();
                }
                CountFrontierChecks.finish(matching, budget, 4096);
                check(!matching.infeasible() && (matching.counts() == null || valid(model, matching.counts())),
                        "Cutoff exposed an invalid conclusion");
            } catch (PlanningBudget.Exhausted expected) {
                check((mode == 0 || mode == 3) && expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "Unexpected request limit");
                interrupted = true;
            } catch (CancellationException expected) {
                check(mode == 2, "Unexpected cancellation");
                interrupted = true;
            }
            check(mode == 1 || interrupted, "Global work cap/cancellation was ignored");
            check(budget.reservedBytes() == 0, "Interrupted scalar workspace leaked");
            if (mode == 1) check(budget.peakBytes() <= 2L << 20, "Scalar table exceeded memory cap");
        }
    }

    private static void admission() {
        Model model = model(40, 18, false);
        var budget = budget(20_000_000, 256L << 20);
        check(CountMeetInMiddle.supports(model.rows, model.low, model.high, budget), "Finite weighted row excluded");
        check(budget.reservedBytes() == 0, "Admission workspace leaked");
        limitedScout(model, 20_000, 256L << 20);
        limitedScout(model, 20_000_000, 8L << 20);
        var empty = budget(20_000_000, 128);
        try (var search = new CountMeetInMiddle(model.rows, model.low, model.high, empty)) {
            check(search.step() && !search.infeasible() && search.counts() == null &&
                    empty.reservedBytes() == 0, "Insufficient setup memory produced a conclusion");
        }
        Model unsafe = model(40, 19, false);
        try (var search = new CountMeetInMiddle(unsafe.rows, unsafe.low, unsafe.high, budget)) {
            for (int i = 0; i <= unsafe.rows.size(); i++) search.step();
            check(!budget.diagnostics().contains("count_match_scalar"), "Unsafe primitive scalar conversion");
        }
        check(budget.reservedBytes() == 0, "Precision check leaked");
        limitedScout(model(40, 20, false), 20_000, 64L << 20);
    }

    private static void limitedScout(Model model, long work, long memory) {
        var budget = budget(work, memory);
        try (var matching = new CountMeetInMiddle(model.rows, model.low, model.high, budget)) {
            try { while (!matching.step()) {} }
            catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
            check(!matching.infeasible(), "Scout rejected a planted witness");
            if (matching.counts() != null) check(valid(model, matching.counts()), "Invalid scout witness");
        }
        // Work includes the rejected atomic operation. A closest-vector row update
        // charges at most three coordinates per column before it can mutate state.
        long attempted = budget.workRejected() ? 3L * model.low.length : 0;
        check(budget.searchWork() <= work + attempted && budget.peakBytes() <= memory, "Scout exceeded the request");
        check(budget.reservedBytes() == 0, "Scout leaked its workspace");
    }

    private static PlanningBudget budget(long work, long memory) {
        return new PlanningBudget(0, work, memory, () -> false, System::nanoTime);
    }

    private static void sharedBudget() throws Exception {
        Model model = model(26, 18, false);
        for (long limit : new long[] {20_000, 2_000_000}) {
            var budget = budget(limit, 64L << 20);
            var executor = Executors.newFixedThreadPool(4);
            try {
                var tasks = new ArrayList<Callable<Boolean>>();
                for (int worker = 0; worker < 4; worker++) tasks.add(() -> {
                    try (var matching = new CountMeetInMiddle(model.rows, model.low, model.high, budget)) {
                        CountFrontierChecks.finish(matching, budget, 257);
                        check(!matching.infeasible(), "Concurrent table contradicted a planted witness");
                        if (matching.counts() != null) check(valid(model, matching.counts()), "Invalid concurrent witness");
                        return matching.counts() != null;
                    } catch (PlanningBudget.Exhausted exhausted) {
                        check(exhausted.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "Wrong concurrent limit");
                        return false;
                    }
                });
                int solved = 0;
                for (var result : executor.invokeAll(tasks)) if (result.get()) solved++;
                check(limit == 20_000 ? solved < 4 : solved == 4, "Independent budgets or stalled scalar workers");
            } finally {
                executor.shutdownNow();
                check(executor.awaitTermination(10, TimeUnit.SECONDS), "Scalar workers remained live");
            }
            check(budget.searchWork() <= limit + 4, "Concurrent scalar work escaped the shared cap");
            check(budget.reservedBytes() == 0, "Concurrent scalar workspace leaked");
        }
    }

    private static boolean valid(Model model, BigInteger[] point) {
        if (point == null) return false;
        for (int i = 0; i < point.length; i++)
            if (point[i].compareTo(model.low[i]) < 0 || point[i].compareTo(model.high[i]) > 0) return false;
        for (var row : model.rows) {
            BigInteger sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
