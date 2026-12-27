// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.concurrent.CompletableFuture;

/** A two-way complete split remains complete after its last two certificates arrive. */
public final class CountSplitStopTest {
    private static Field field(String name) throws Exception {
        Field f = IntegerCountSearch.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{
                "splitPortfolio", "normal", "local", "global", "joined", "funded", "memory", "pendingProof", "deferredProof",
                "parallelProof", "failedProof", "partialPending", "partialDeferred", "partialParallel",
                "pendingOpen", "retainedOpen"} : args) {
            if (mode.equals("splitPortfolio")) {
                run(mode, false);
                continue;
            }
            if (mode.endsWith("Proof") || mode.startsWith("partial") || mode.endsWith("Open")) {
                run(mode, false);
                continue;
            }
            run(mode, true);
            if (!mode.equals("funded") && !mode.equals("memory")) run(mode, false);
        }
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode, boolean simple) throws Exception {
        boolean memory = mode.equals("memory"), funded = mode.equals("funded") || memory;
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 2)), Map.of("part", 2L));
        Map<String, Long> stock = Map.of("raw", funded ? 2L : 1L);
        var rules = new ArrayList<GraphRecipe<String>>();
        var required = new LinkedHashMap<String, Long>();
        if (simple) rules.add(make);
        else {
            // Odd ring of equalities x[i]+x[i+1]=1. Both sides need a
            // genuine local assumption. No unguarded single-row conflict.
            stock = new LinkedHashMap<>();
            for (int i = 0; i < 3; i++) {
                int j = (i + 1) % 3;
                stock.put("r" + i, 1L);
                if (i > 0) required.put("p" + i, 1L);
                rules.add(new GraphRecipe<>("make" + i, "make" + i,
                        List.of(new GraphRecipe.Slot<>("r" + i, 1), new GraphRecipe.Slot<>("r" + j, 1)),
                        Map.of(i == 0 ? "part" : "p" + i, 1L, j == 0 ? "part" : "p" + j, 1L)));
            }
        }
        var compiler = new GraphCompiler<>(rules);
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        try (var search = new IntegerCountSearch<>(compiler, "part", 1, stock, required, Set.of(), Set.of(),
                false, true, b, System.nanoTime())) {
            var pending = (Deque<IntegerCountBranch<String>>) field("pending").get(search);
            // Use the real split at a feasible fractional point.
            var root = pending.getFirst();
            var split = IntegerCountBranch.class.getDeclaredMethod("splitPoint", ExactRational[].class, int.class);
            split.setAccessible(true);
            var point = new ExactRational[rules.size()];
            Arrays.fill(point, new ExactRational(BigInteger.ONE, BigInteger.TWO));
            if (mode.equals("splitPortfolio")) {
                // Supply the same root row metadata as a numeric split. The
                // three odd-ring recipe coordinates obey xi + xj = 1.
                var rows = new ArrayList<ExactLinearProgram.Constraint>();
                for (int i = 0; i < rules.size(); i++) for (var sign : List.of(BigInteger.ONE, BigInteger.ONE.negate()))
                    rows.add(new ExactLinearProgram.Constraint(Map.of(i, sign, (i + 1) % rules.size(), sign), sign));
                var low = new BigInteger[rules.size()];
                var high = low.clone();
                Arrays.fill(low, BigInteger.ZERO);
                Arrays.fill(high, BigInteger.ONE);
                root.modelViews = Objects.requireNonNull(CountModelViews.create(rows, low, high, b));
            }
            split.invoke(root, point, 0);
            if (mode.equals("local")) search.scout(1);
            if (search.step() || pending.size() != 2 || search.infeasible())
                throw new AssertionError("Missing complementary integer children");
            if (mode.equals("splitPortfolio")) {
                // An unfunded offer must not consume the split event. Even
                // a serial scout can then try another origin on its own grant.
                var prepare = IntegerCountSearch.class.getDeclaredMethod("prepareDispatch", int.class);
                prepare.setAccessible(true);
                long keep = b.availableBytes() - 256;
                b.reserve(keep);
                try {
                    prepare.invoke(search, 1);
                    if (pending.size() != 2) throw new AssertionError("Unfunded split offer");
                } finally {
                    b.release(keep);
                }
                search.boundResumedTurn(120_000);
                prepare.invoke(search, 1);
                int admitted = pending.size();
                if (admitted <= 2 || pending.stream().filter(x -> x.ownsPartition).count() != 2)
                    throw new AssertionError("Missing split handoff or changed proof scope");
                prepare.invoke(search, 1);
                if (pending.size() != admitted) throw new AssertionError("Repeated split handoff");
                while (!search.step()) {}
                if (search.result() != null || !search.infeasible()) throw new AssertionError("Unclosed odd ring");
                return;
            }
            boolean partial = mode.startsWith("partial");
            boolean open = mode.endsWith("Open");
            if (mode.equals("joined") || mode.endsWith("Proof") || partial || open) {
                // Intercept a completed barrier. No task result or proof is
                // forged. The same workers execute both branch runs directly.
                var wave = new ArrayList<>(pending);
                pending.clear();
                var deferred = (Deque<IntegerCountBranch<String>>) field("deferred").get(search);
                if (partial || open) {
                    var remaining = wave.remove(wave.size() - 1);
                    if (mode.equals("partialDeferred") || mode.equals("retainedOpen")) {
                        remaining.deferredVisit = true;
                        deferred.add(remaining);
                    } else pending.add(remaining);
                    // Marking a parent partitioned does not discharge the exact
                    // vector that it may still be trying to schedule.
                    if (open) remaining.partitioned = true;
                }
                field("dispatched").set(search, wave);
                boolean independent = false;
                for (var child : wave) {
                    child.run(4096, List.of(), List.of(), List.of(), null, () -> false);
                    if (child.state != IntegerCountBranch.State.DEAD || !child.assumptionsClosed)
                        throw new AssertionError("Expected closed half");
                    independent |= child.proofContradiction;
                }
                if (independent != simple) throw new AssertionError("Wrong scope of complementary proofs");
                if (!mode.equals("joined")) {
                    // A second attempt at the whole model. No prior progress
                    // and no assumption about its eventual outcome.
                    var scout = new IntegerCountBranch<>(root.model, root.execution, root.target,
                            root.amount, root.stock, root.seeds, root.external, root.preserve, root.force,
                            b, root.started, List.of());
                    scout.proveRoot(4096);
                    switch (mode) {
                        case "parallelProof", "partialParallel" -> wave.add(scout);
                        case "failedProof" -> {
                            b.charge(b.remainingWork());
                            scout.run(4096, List.of(), List.of(), List.of(), null, () -> false);
                            if (scout.limit == null || scout.assumptionsClosed)
                                throw new AssertionError("Expected exhausted scout");
                            wave.add(scout);
                        }
                        case "deferredProof", "partialPending" -> deferred.add(scout);
                        default -> pending.add(scout);
                    }
                }
                field("running").set(search, CompletableFuture.completedFuture(wave));
                if (!mode.equals("failedProof")) b.charge(b.remainingWork());
            } else {
                if (search.step()) throw new AssertionError("Empty search");
                while (!simple && pending.size() > 1 && mode.equals("local")) {
                    if (search.infeasible() || !search.step() || !search.paused())
                        throw new AssertionError("Pending split must yield");
                    search.resumeBounded(1);
                    if (search.step()) throw new AssertionError("Missing local half");
                }
                // 2*x >= 1 and 2*x <= 1 are inconsistent on their own.
                // On the odd ring neither half alone proves root closure.
                if (pending.size() != 1 || search.infeasible() != (simple && !funded))
                    throw new AssertionError("Wrong scope at first certificate " + b.diagnostics());
                if (!simple && mode.equals("local")) {
                    if (!search.step() || !search.paused()) throw new AssertionError("First grant did not yield");
                    search.resumeBounded(1);
                }
                long keep = memory ? b.availableBytes() - (1L << 20) : 0;
                if (memory) b.reserve(keep);
                try {
                    search.step();
                    if (!mode.equals("global")) {
                        while (true) {
                            while (!search.step()) {}
                            if (simple || !mode.equals("local") || !search.paused()) break;
                            if (search.infeasible() || pending.isEmpty()) throw new AssertionError("Lost final certificate");
                            search.resumeBounded(1);
                        }
                        if (search.paused()) throw new AssertionError("Unexpected open work after split: " + b.diagnostics());
                    } else b.charge(b.remainingWork());
                } finally { if (memory) b.release(keep); }
            }
            var plan = search.result();
            boolean closed = search.infeasible();
            System.out.println(mode + " proof=" + closed + " witness=" + (plan != null) + " " + b.diagnostics());
            if (closed == (funded || partial || open) || (plan != null) != (funded && !memory))
                throw new AssertionError("Lost proof or wrong coverage at partition handoff");
            if (plan != null) PlanVerifier.verify(plan);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Partition leaked " + b.reservedBytes());
        }
    }
}
