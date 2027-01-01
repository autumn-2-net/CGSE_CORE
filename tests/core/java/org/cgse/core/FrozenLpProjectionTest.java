// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Production owners freeze a projection, including its column map, until completion. */
public final class FrozenLpProjectionTest {
    private static final int N = 8;
    private record Input(List<Constraint> rows, BigInteger[] costs, int[] map) {}
    private record Run(long paid, long access, long reused, long restored, long rebuilt) {}

    private static Input box(boolean extended, boolean changed) {
        var rows = new ArrayList<Constraint>();
        var costs = new BigInteger[extended ? 2 * N : N];
        var map = extended ? new int[N] : null;
        for (int i = 0; i < N; i++) {
            int x = extended ? i * 2 : i;
            costs[x] = ONE;
            var terms = new LinkedHashMap<Integer, BigInteger>();
            terms.put(x, ONE);
            if (extended) {
                map[i] = x;
                terms.put(x + 1, TWO);
                costs[x + 1] = valueOf(4);
            }
            if (changed && i == N - 1) terms.put(0, ONE);
            rows.add(new Constraint(terms, TWO));
        }
        return new Input(List.copyOf(rows), costs, map);
    }

    private static CountNumericRelaxation.Result visit(Input p, CountNumericRelaxation.Session session,
                                                        PlanningBudget b) {
        long start = b.serviceTicks(), paid = b.threadTicks();
        var answer = LpTurns.visit(b, () -> session.pending() ? session.resume() :
                session.begin(p.rows(), p.costs(), b, p.map()));
        long read = b.serviceTicks() - start - (b.threadTicks() - paid);
        if (read > PlanningBudget.WORK_SCALE) throw new AssertionError("unbounded cache read " + read);
        return answer;
    }

    private static Run run(List<Input> inputs, ExecutorService worker) throws Exception {
        var b = new PlanningBudget(0, 100_000, 100_000, 0, 4L << 20, () -> false, System::nanoTime);
        try (var session = new CountNumericRelaxation.Session()) {
            for (var input : inputs) {
                var control = new PlanningBudget(0, 100_000, () -> false);
                var expected = CountNumericRelaxation.solve(input.costs().length, input.rows(), input.costs(), control);
                CountNumericRelaxation.Result result;
                if (worker == null) result = session.begin(input.rows(), input.costs(), b, input.map());
                else {
                    int turns = 0;
                    do {
                        result = (turns & 1) == 0 ? visit(input, session, b) :
                                worker.submit(() -> visit(input, session, b)).get(30, TimeUnit.SECONDS);
                        if (++turns > 2048) throw new AssertionError("restarted matching");
                    } while (session.pending());
                }
                if (expected == null || result == null || result.phaseOneInfeasible() ||
                        !Arrays.equals(expected.point(), result.point()))
                    throw new AssertionError("stale projection");
            }
            if (b.cachePreparationWork() != 0) throw new AssertionError("unexpected writes");
            return new Run(b.searchWork(), b.cacheAccessWork(), session.reused(), session.restored(), session.rebuilt());
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("projection leak");
        }
    }

    // All lifted IDs are sorted, distinct, in range, and have the expected
    // price. Only the row coefficients distinguish them from the old basis.
    private static void wrongColumns(ExecutorService worker) throws Exception {
        var expanded = box(true, false);
        for (int i = 0; i < N; i++) {
            expanded.map()[i]++;
            expanded.costs()[expanded.map()[i]] = ONE;
        }
        var inputs = List.of(box(false, false), expanded);
        var whole = run(inputs, null);
        if (!whole.equals(run(inputs, worker)) || whole.reused() != 0 || whole.rebuilt() != 2)
            throw new AssertionError("wrong-column lift " + whole);
    }

    private static void cancellation() {
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 100_000, 4L << 20, stop::get, System::nanoTime);
        try (var session = new CountNumericRelaxation.Session()) {
            var first = box(false, false);
            if (session.begin(first.rows(), first.costs(), b, null) == null) throw new AssertionError("parent");
            var next = box(true, false);
            if (visit(next, session, b) != null || !session.pending() || !session.borrowing())
                throw new AssertionError("borrowed projection released during lookup");
            stop.set(true);
            try {
                session.resume();
                throw new AssertionError("missed cancellation");
            } catch (CancellationException expected) {
                if (b.reservedBytes() != 0 || session.pending()) throw new AssertionError("cancelled state retained");
            }
        }
    }

    private record Proof(long paid, long access, Map<String, BigInteger> weights) {}

    private static Proof potential(boolean sliced, long work) {
        // At most eight cheap routes can run once each. The remaining
        // target units need two A each, so 1000 A can produce at most 504 T.
        var recipes = new ArrayList<GraphRecipe<String>>();
        var inventory = new LinkedHashMap<String, Long>();
        inventory.put("A", 1000L);
        recipes.add(new GraphRecipe<>("base", "base", List.of(new GraphRecipe.Slot<>("A", 2)), Map.of("T", 1L)));
        for (int i = 0; i < N; i++) {
            inventory.put("B" + i, 1L);
            recipes.add(new GraphRecipe<>("alt" + i, "alt" + i, List.of(new GraphRecipe.Slot<>("A", 1),
                    new GraphRecipe.Slot<>("B" + i, 1)), Map.of("T", 1L)));
        }
        var b = new PlanningBudget(0, work, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        try (var model = RecipeCountModel.forBounds(new GraphCompiler<>(recipes), "T", 900, inventory,
                Map.of(), Set.of(), Set.of(), b);
             var proof = new QuantityPotential<>(model, "T", recipes, b)) {
            long before = b.cacheAccessWork();
            if (sliced) CountFrontierChecks.finish(b, 1, proof::step);
            else while (!proof.step()) {}
            if (proof.certificate().size() != N + 2 || b.cacheAccessWork() <= before)
                throw new AssertionError("missing projected capacity certificate");
            return new Proof(b.searchWork(), b.cacheAccessWork() - before, proof.certificate());
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("capacity projection leak");
        }
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            wrongColumns(worker);
            var first = box(false, false);
            var mismatch = box(false, true);
            var alternating = List.of(first, mismatch, box(false, false));
            var lifted = List.of(first, box(true, false));
            var rejected = List.of(first, box(true, true));
            for (var inputs : List.of(alternating, lifted, rejected)) {
                var whole = run(inputs, null);
                var sliced = run(inputs, worker);
                if (!whole.equals(sliced) || sliced.access() <= 0 || sliced.reused() != (inputs == rejected ? 0 : 1) ||
                        sliced.restored() != (inputs == alternating ? 1 : 0) || sliced.rebuilt() != (inputs == lifted ? 1 : 2))
                    throw new AssertionError("changed basis trajectory " + whole + " / " + sliced);
            }
        } finally {
            worker.shutdownNow();
        }
        cancellation();
        var proof = potential(false, 100_000);
        if (!proof.equals(potential(true, proof.paid()))) throw new AssertionError("projection handoff changed proof or work");
    }
}
