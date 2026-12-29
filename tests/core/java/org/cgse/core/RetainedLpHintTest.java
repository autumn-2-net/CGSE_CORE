// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** A direction-only LP may outlive its first branch, but never becomes a proof. */
public final class RetainedLpHintTest {
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {}

    public static void main(String[] args) throws Exception {
        long resumptions = 0;
        var workers = new ExecutorService[] {Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor()};
        try {
            for (int seed = 0; seed < 12; seed++) {
                var model = model(seed);
                var referenceBudget = budget(4_000_000, 64L << 20);
                double[] expected;
                try (var reference = new CountLpHint.Session();
                     var result = reference.start(model.rows, model.low, model.high, referenceBudget)) {
                    check(result != null, "No continuous reference for " + seed);
                    expected = result.point.clone();
                }
                var b = budget(4_000_000, 64L << 20);
                var rows = new ArrayList<>(model.rows);
                var low = model.low.clone();
                var high = model.high.clone();
                try (var session = new CountLpHint.Session()) {
                    var service = new AnytimeQueue(b);
                    service.add(session);
                    try (var turn = service.select().begin();
                         var first = session.start(rows, low, high, b)) {
                        check(first == null && session.pending(), "Fixture did not retain cold progress");
                    }
                    // The caller can branch, backtrack or release its old lists.
                    // This session explicitly proposes a point for its frozen LP.
                    rows.clear();
                    Arrays.fill(low, BigInteger.TEN);
                    Arrays.fill(high, null);
                    double[] actual = null;
                    int visits = 0;
                    while (actual == null) {
                        int worker = visits++ % workers.length;
                        try (var result = workers[worker].submit(() -> {
                            try (var turn = service.select().begin()) { return session.resume(); }
                        }).get(30, TimeUnit.SECONDS)) {
                            if (result != null) actual = result.point.clone();
                            else check(session.pending(), "Lost unfinished projection");
                        }
                    }
                    resumptions += visits;
                    check(visits >= workers.length, "Did not migrate between workers");
                    check(Arrays.equals(expected, actual), "Sliced hint changed the frozen LP point");
                    check(b.searchWork() == referenceBudget.searchWork(), "Resumed hint repeated numerical work: " +
                            b.searchWork() + "/" + referenceBudget.searchWork());
                    check(!session.pending(), "Completed hint retained its projection");
                }
                check(referenceBudget.reservedBytes() == 0 && b.reservedBytes() == 0, "Hint ownership leaked");
            }
        } finally { for (var worker : workers) worker.shutdownNow(); }
        owner();
        limits();
        exactOracles();
        System.out.println("Retained LP hints: 12 frozen trajectories; " + resumptions +
                " resumptions; worker migration, owner progress, bounds, cancellation and memory passed");
    }

    private static void owner() {
        for (var model : List.of(model(3, 48), model(3))) {
            // The planted integer point remains feasible even if a fractional
            // direction becomes stale after another search decision.
            var b = budget(200_000, 64L << 20);
            try (var search = new CountLcg(model.rows, model.low, model.high, b, true)) {
                var queue = new AnytimeQueue(b);
                queue.add(search);
                boolean done = false;
                try {
                    while (!done) {
                        try (var turn = queue.select().begin()) {
                            done = search.step();
                        }
                    }
                } catch (PlanningBudget.Exhausted limit) {
                    check(limit.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "Wrong shared limit");
                }
                check(!search.infeasible(), "Continuous hint excluded a planted witness");
                if (search.counts() != null)
                    check(valid(model.rows, search.counts()), "Rounded direction violated a row");
            }
            check(b.reservedBytes() == 0, "LCG retained hint memory after close");
        }
    }

    private static void limits() {
        var model = model(2);
        for (long bytes : new long[] {1, 100_000, 1_000_000}) {
            var b = budget(4_000_000, bytes);
            try (var session = new CountLpHint.Session();
                 var result = session.start(model.rows, model.low, model.high, b)) {
                check(bytes != 1 || result == null, "Unfunded projection");
            }
            check(b.reservedBytes() == 0, "Optional memory refusal leaked");
        }
        var cancelled = new AtomicBoolean();
        var b = new PlanningBudget(0, 4_000_000, 64L << 20, cancelled::get, System::nanoTime);
        var session = new CountLpHint.Session();
        try {
            try (var first = LpTurns.visit(b, () -> session.start(model.rows, model.low, model.high, b))) {
                check(first == null && session.pending(), "No cancellation fixture");
            }
            cancelled.set(true);
            boolean stopped = false;
            try (var ignored = session.resume()) { }
            catch (CancellationException expected) { stopped = true; }
            check(stopped && !session.pending() && b.reservedBytes() == 0, "Cancellation retained a tableau");
        } finally { session.close(); }
        check(b.reservedBytes() == 0, "Repeated close leaked");

        // A continuous contradiction is absence of a hint, not a negative fact.
        var impossible = new ArrayList<>(model.rows);
        impossible.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.valueOf(-1)));
        var negativeBudget = budget(4_000_000, 64L << 20);
        try (var negative = new CountLpHint.Session()) {
            var point = negative.start(impossible, model.low, model.high, negativeBudget);
            while (point == null && negative.pending()) point = negative.resume();
            try (var result = point) {
                check(result == null, "Contradictory LP generated a hint");
            }
        }
        check(negativeBudget.reservedBytes() == 0, "Negative proposal leaked");

        var shortBudget = budget(2_000_000, 64L << 20);
        var shortSession = new CountLpHint.Session();
        try {
            try (var first = LpTurns.visit(shortBudget, () -> shortSession.start(model.rows, model.low, model.high, shortBudget))) {
                check(first == null && shortSession.pending(), "No global-cap fixture");
            }
            boolean stopped = false;
            shortBudget.charge(shortBudget.remainingWork());
            try (var ignored = shortSession.resume()) { }
            catch (PlanningBudget.Exhausted expected) { stopped = expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT; }
            check(stopped && !shortSession.pending(), "Global cap left a partially written tableau");
        } finally { shortSession.close(); }
        check(shortBudget.reservedBytes() == 0, "Global cap leaked");
    }

    private static void exactOracles() {
        var random = new Random(2026101117L);
        int sat = 0, unsat = 0;
        for (int seed = 0; seed < 80; seed++) {
            var low = new BigInteger[144]; Arrays.fill(low, BigInteger.ONE);
            var high = low.clone();
            for (int i = 0; i < 4; i++) { low[i] = BigInteger.ZERO; high[i] = BigInteger.valueOf(3); }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < 12; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < 4; i++) terms.put(i, BigInteger.valueOf(random.nextInt(13) - 6));
                terms.put(10 + r, BigInteger.valueOf(3)); // Fixed offsets must be substituted exactly.
                rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(seed % 3 == 0 ? random.nextInt(25) - 9 : 8)));
            }
            boolean possible = false;
            for (int packed = 0; packed < 256; packed++) {
                var point = low.clone();
                for (int i = 0; i < 4; i++) point[i] = BigInteger.valueOf(packed >>> (2 * i) & 3);
                if (valid(rows, point)) { possible = true; break; }
            }
            var b = budget(2_000_000, 64L << 20);
            try (var search = new CountLcg(rows, low, high, b, true)) {
                while (!LpTurns.visit(b, search::step)) {}
                check((search.counts() != null) == possible && search.infeasible() != possible, "Finite oracle contradiction");
                check(search.counts() == null || valid(rows, search.counts()), "Unverified rounded hint");
                check(CountProof.verify(search.certificate(), 2_000_000) == CountProof.Verdict.VERIFIED, "Invalid hint-arm proof");
                if (possible) sat++; else unsat++;
            }
            check(b.reservedBytes() == 0, "Finite oracle memory leaked");
        }
        check(sat > 20 && unsat > 10, "Missing positive/negative oracle coverage");
        System.out.println("Retained hint exact oracles: SAT=" + sat + "; UNSAT=" + unsat);
    }

    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            var sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static Model model(int seed) {
        return model(seed, 72);
    }

    private static Model model(int seed, int equations) {
        int n = 144;
        var random = new Random(318913L + seed);
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var planted = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            low[i] = BigInteger.valueOf(seed % 3 == 0 ? 0 : i % 4);
            high[i] = low[i].add(BigInteger.valueOf(seed % 3 == 0 || i % 13 != 0 ? 7 : 0));
            planted[i] = low[i].add(BigInteger.valueOf(low[i].equals(high[i]) ? 0 : random.nextInt(8)));
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int r = 0; r < equations; r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            while (terms.size() < 9) terms.put(random.nextInt(n), BigInteger.valueOf(random.nextInt(9) + 1));
            var rhs = BigInteger.ZERO;
            for (var term : terms.entrySet()) rhs = rhs.add(term.getValue().multiply(planted[term.getKey()]));
            rows.add(new ExactLinearProgram.Constraint(terms, rhs));
            var opposite = new LinkedHashMap<Integer, BigInteger>();
            terms.forEach((id, value) -> opposite.put(id, value.negate()));
            rows.add(new ExactLinearProgram.Constraint(opposite, rhs.negate()));
        }
        for (int i = 0; i < n; i++) rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), high[i]));
        return new Model(List.copyOf(rows), low, high);
    }

    private static PlanningBudget budget(long work, long memory) {
        return new PlanningBudget(0, work, memory, () -> false, System::nanoTime);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
