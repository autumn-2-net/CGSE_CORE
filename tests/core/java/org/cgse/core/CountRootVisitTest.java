// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Root activation retains the solver across paid visits and preserves exact original coordinates. */
public final class CountRootVisitTest {
    private static final int WIDE = 8192;

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (BigInteger offset : List.of(ZERO, ONE.shiftLeft(511)))
                for (int column : new int[]{0, WIDE - 1}) {
                    direct(offset, column, worker);
                    for (long cap : new long[]{16_384, 4 * WIDE + 2}) view(offset, column, cap, WIDE);
                }
            for (int n : new int[]{2048, 4096}) view(ZERO, n - 1, 2L * n, n);
        } finally {
            worker.shutdownNow();
        }
        proof();
        minimize();
        boundaries();
        physical();
        System.out.println("LCG root visits, full coordinate restoration, domain limits, independent proof and physical join passed");
    }

    private static BigInteger[] box(int n, BigInteger value) {
        BigInteger[] values = new BigInteger[n];
        Arrays.fill(values, value);
        return values;
    }

    private static List<Constraint> demand(BigInteger offset, int i) {
        return List.of(new Constraint(Map.of(i, ONE.negate()), offset.add(ONE).negate()));
    }

    private static void point(BigInteger[] candidate, BigInteger offset, int i, int width) {
        if (candidate == null || candidate.length != width || !candidate[i].equals(offset.add(ONE)))
            throw new AssertionError("Lost the active coordinate");
        for (var count : candidate)
            if (!count.equals(offset) && !count.equals(offset.add(ONE))) throw new AssertionError("Box violation");
    }

    private static void direct(BigInteger offset, int i, ExecutorService worker) throws Exception {
        var budget = new PlanningBudget(0, 16_384, () -> false);
        try (var work = new CountLcg(demand(offset, i), box(WIDE, offset), box(WIDE, offset.add(ONE)), budget, 32_768)) {
            int visits = 0;
            while (true) {
                boolean done = (++visits & 1) == 0 ? work.step() : worker.submit(work::step).get(10, TimeUnit.SECONDS);
                if (visits > 64) throw new AssertionError("Repeated cold starts");
                if (!done) continue;
                if (!work.paused()) break;
                if (work.infeasible() || work.counts() != null) throw new AssertionError("Pause was published");
                work.resume(1);
            }
            point(work.counts(), offset, i, WIDE);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Direct workspace leaked");
    }

    private static void view(BigInteger offset, int i, long cap, int width) {
        var budget = new PlanningBudget(0, cap, () -> false);
        try (var views = CountModelViews.create(demand(offset, i), box(width, offset), box(width, offset.add(ONE)), budget)) {
            if (views == null) throw new AssertionError("Sparse view declined");
            try (var work = new CountViewSearch(views, budget)) {
                work.resume(32_768);
                while (!work.step()) {}
                point(work.counts(), offset, i, width);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("View workspace leaked");
    }

    private static void proof() {
        var budget = new PlanningBudget(0, 1_024, () -> false);
        var journal = new CountProof.Journal(1L << 20);
        budget.proofJournal(journal);
        // The demand x >= 2 is impossible in the original [0,1] domain.
        try (var views = CountModelViews.create(demand(ONE, 1), box(4, ZERO), box(4, ONE), budget);
             var work = new CountViewSearch(views, budget)) {
            work.resume(1_024);
            while (!work.step()) {}
            if (!work.infeasible() || work.counts() != null) throw new AssertionError("Missed root conflict");
        }
        if (journal.entries().isEmpty() || budget.reservedBytes() != 0) throw new AssertionError("Missing proof or leak");
        for (var certificate : journal.entries())
            if (CountProof.verify(certificate, 1_000_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("Unverifiable claim");
    }

    private static void boundaries() {
        var small = new PlanningBudget(0, 16_384, 1L << 20, () -> false, System::nanoTime);
        try (var search = new CountLcg(demand(ZERO, 0), box(WIDE, ZERO), box(WIDE, ONE), small, 32_768)) {
            if (!search.step() || search.counts() != null || search.infeasible())
                throw new AssertionError("Workspace refusal became a conclusion");
        }
        if (small.reservedBytes() != 0) throw new AssertionError("Declined workspace retained");

        var cancel = new AtomicBoolean();
        var b = new PlanningBudget(0, 16_384, cancel::get);
        try (var work = new CountLcg(demand(ZERO, 1), box(WIDE, ZERO), box(WIDE, ONE), b, 32_768)) {
            cancel.set(true);
            while (!work.step() || work.paused()) if (work.paused()) work.resume(32_768);
            throw new AssertionError("Cancellation ignored");
        } catch (CancellationException expected) {}
        if (b.reservedBytes() != 0) throw new AssertionError("Cancelled workspace retained");
    }

    private static void minimize() {
        var offset = ONE.shiftLeft(511);
        var low = box(WIDE, offset);
        var high = box(WIDE, offset.add(ONE));
        var budget = new PlanningBudget(0, 50_000, () -> false);
        try (var solver = new CountLcg(demand(offset, 1), low, high, budget, 32_768)) {
            long first = budget.searchTicks();
            solver.minimizeIntegerConflicts();
            long second = budget.searchTicks();
            solver.minimizeIntegerConflicts();
            if (second <= first || second != budget.searchTicks()) throw new AssertionError("Repeated width work");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Width check workspace retained");
        var cancel = new AtomicBoolean();
        var b = new PlanningBudget(0, 50_000, cancel::get);
        var solver = new CountLcg(demand(offset, 1), low, high, b, 32_768);
        cancel.set(true);
        try {
            solver.minimizeIntegerConflicts();
            throw new AssertionError("Width check ignored cancellation");
        } catch (CancellationException expected) {}
        if (b.reservedBytes() != 0) throw new AssertionError("Interrupted width check leaked");
    }

    private static void physical() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        var stock = Map.of("raw", 8L);
        for (int i = 0; i < 8; i++) {
            recipes.add(new GraphRecipe<>("make" + i, "make" + i, List.of(new GraphRecipe.Slot<>("raw", 1)),
                    Map.of("part" + i, 1L)));
            inputs.add(new GraphRecipe.Slot<>("part" + i, 1));
        }
        recipes.add(new GraphRecipe<>("join", "join", inputs, Map.of("goal", 1L)));
        Collections.shuffle(recipes, new Random(7));
        var budget = new PlanningBudget(0, 2048, () -> false);
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "goal", 1L, stock, Map.of(),
                Set.of(), Set.of(), false, true, budget, 0)) {
            while (true) {
                if (!search.step()) continue;
                if (!search.paused()) break;
                search.resume();
            }
            var plan = search.result();
            if (plan == null || !plan.feasible() || !plan.initial().equals(stock)) throw new AssertionError("Lost the join");
            PlanVerifier.verify(plan);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked physical workspace");
    }
}
