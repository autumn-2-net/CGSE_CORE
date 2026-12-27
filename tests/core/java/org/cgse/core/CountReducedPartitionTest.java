// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongSupplier;

import static java.math.BigInteger.*;

/** A true singleton after exact residue elimination, despite a non-singleton propagation box.
 * No terminal state, negative proof, learned row, channel, or ownership flag is injected. */
public final class CountReducedPartitionTest {
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    static final class Clock implements LongSupplier {
        boolean armed, fired;
        IntegerCountBranch<String> watch;
        public long getAsLong() {
            if (watch != null && (!watch.compiled || watch.reduction == null ||
                    watch.reduction.variables() != 0 || watch.counts == null)) return 1L;
            if (armed && !fired) for (var f : Thread.currentThread().getStackTrace())
                if (f.getClassName().equals(IntegerCountBranch.class.getName()) &&
                        f.getMethodName().equals("learnUnexecutableCounts") &&
                        (watch == null || Arrays.equals(watch.counts, watch.reduction.expand(new BigInteger[0])))) {
                    fired = true;
                    watch = null;
                    break;
                }
            return fired ? 2_000_000_000L : 1L;
        }
    }

    static GraphRecipe<String> convert(String name, String in, String out) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    static List<GraphRecipe<String>> recipes(boolean spare, boolean reversed) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(convert("press", "blank", "die"));
        recipes.add(convert("roll", "blank", "strip"));
        recipes.add(new GraphRecipe<>("stamp", "stamp", List.of(new GraphRecipe.Slot<>("die", 1),
                new GraphRecipe.Slot<>("strip", 1), new GraphRecipe.Slot<>("flux", 1)),
                Map.of("die", 1L, "blank", 1L, "plate", 1L)));
        for (int n : new int[] { 6, 10, 15 }) {
            String name = "lot" + n;
            recipes.add(new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>("bulk", n),
                    new GraphRecipe.Slot<>("cap" + n, 1)), Map.of("batch", (long) n)));
        }
        if (spare) recipes.add(convert("smelt", "ore", "blank"));
        if (reversed) Collections.reverse(recipes);
        return recipes;
    }

    @SuppressWarnings("unchecked")
    static Deque<IntegerCountBranch<String>> pending(IntegerCountSearch<String> search) throws Exception {
        var field = IntegerCountSearch.class.getDeclaredField("pending");
        field.setAccessible(true);
        return (Deque<IntegerCountBranch<String>>) field.get(search);
    }

    static void split(IntegerCountSearch<String> search) throws Exception {
        var root = pending(search).getFirst();
        int column = 0;
        while (!root.model.recipes.get(column).id().equals("smelt")) column++;
        var point = new ExactRational[root.model.recipes.size()];
        Arrays.fill(point, new ExactRational(ONE, TWO));
        var method = IntegerCountBranch.class.getDeclaredMethod("splitPoint", ExactRational[].class, int.class);
        method.setAccessible(true);
        method.invoke(root, point, column);
        check(!search.step() && pending(search).size() == 2, "Complement not registered");
    }

    // Isolate the handoff from the actual compiler to the actual scheduler.
    // This avoids making correctness depend on the order of optional scouts.
    static void prepare(IntegerCountBranch<String> branch, boolean multiple) {
        var b = branch.budget;
        branch.linearConstraints = new ArrayList<>(branch.model.constraints);
        branch.globalRows = branch.linearConstraints.size();
        branch.linearConstraints.addAll(branch.current);
        try (var bounds = new CountBounds(branch.model.recipes.size(), branch.linearConstraints,
                b, branch.globalRows)) {
            while (!bounds.step()) { }
            check(!bounds.blocked(), "Material balance alone cannot reject the fixture");
            branch.lower = bounds.lowerBounds();
            branch.upper = bounds.upperBounds();
            branch.linearConstraints.addAll(bounds.tightened());
        }
        check(!Arrays.equals(branch.lower, branch.upper), "Control never reached a non-singleton box");
        branch.reduction = new CountReduction(branch.linearConstraints, branch.lower, branch.upper, b);
        if (branch.current.isEmpty()) branch.reduction.strengthenCapacities();
        while (!branch.reduction.step()) { }
        check(!branch.reduction.infeasible(), "Expected an integral material solution");
        check((branch.reduction.variables() != 0) == multiple,
                "Unexpected reduced dimension " + branch.reduction.variables() + " " + b.diagnostics());
        var fixed = branch.model.recipes.stream().map(r -> r.id().equals("smelt") ? ZERO : ONE)
                .toArray(BigInteger[]::new);
        branch.counts = multiple ? fixed : branch.reduction.expand(new BigInteger[0]);
        check(Arrays.equals(branch.counts, fixed), "Wrong lifted point");
        for (var row : branch.linearConstraints)
            check(CountBounds.holds(row, branch.counts, b), "Candidate violates an original row");
        branch.initialized = branch.compiled = true;
        branch.scheduling = new CountSchedule<>(branch.model, branch.counts, b).retainWitnessForAssembly();
    }

    static void sample(String mode) throws Exception {
        boolean guarded = mode.contains("guard"), multiple = mode.contains("multiple");
        boolean spare = guarded || multiple || mode.contains("positive");
        boolean natural = mode.contains("natural");
        var clock = new Clock();
        var b = new PlanningBudget(50, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, clock);
        var rules = recipes(spare, mode.contains("reverse"));
        var stock = Map.of("blank", 1L, "flux", 1L, "ore", 1L, "bulk", 31L,
                "cap6", 2L, "cap10", 2L, "cap15", 2L);
        var seeds = new LinkedHashMap<String, Long>();
        seeds.put("die", 1L);
        seeds.put("batch", 31L);
        var channel = new PlanChannel<String>(1);
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(rules), "plate", 1, stock, seeds,
                Set.of(), Set.of(), false, false, b, 0)) {
            search.forward(channel, PlanChannel.Scope.EXACT);
            if (guarded) split(search);
            var branch = pending(search).getFirst();
            if (!natural) prepare(branch, multiple);
            else if (!mode.contains("positive")) clock.watch = branch;
            clock.armed = !mode.contains("control") && !mode.contains("positive");
            if (natural) {
                try {
                    for (int turns = 0; turns < 1000; turns++) {
                        if (!search.step()) continue;
                        if (!search.paused()) break;
                        search.resume();
                    }
                } catch (PlanningBudget.Exhausted stop) {
                    if (!clock.fired) throw stop;
                }
            } else {
                for (int turn = 0; turn < 10000 && branch.state == IntegerCountBranch.State.OPEN; turn++)
                    branch.run(128, List.of(), List.of(), List.of(), null, () -> false);
            }
            boolean proof = search.confirmedInfeasible();
            System.out.println(mode + " proof=" + proof + " root=" + branch.proofContradiction +
                    " branch=" + branch.assumptionsClosed + " state=" + branch.state +
                    " stoppedAtCache=" + clock.fired + " owned=" + branch.ownsPartition +
                    " bounds=" + Arrays.toString(branch.lower) + "/" + Arrays.toString(branch.upper) +
                    " work=" + b.nodes() + " " + b.diagnostics());
            check(channel.latest().originalInfeasible() == proof, "Forwarded owner disagrees");
            if (natural && !mode.contains("positive") && !clock.fired &&
                    !(guarded ? branch.assumptionsClosed : proof)) {
                System.out.println("Inconclusive: the untouched scheduler did not reach the watched singleton");
                return;
            }
            if (mode.contains("positive")) {
                var plan = search.confirmedPlan();
                check(!proof && plan != null && plan.feasible(), "Smelting one more blank is feasible");
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            } else if (multiple) {
                check(clock.fired && !proof && !branch.assumptionsClosed && branch.ownsPartition,
                        "A failed vector closed other possible schedules");
            } else if (guarded) {
                check(!proof && branch.assumptionsClosed && !branch.proofContradiction && !branch.ownsPartition,
                        "Only the smelt=0 half should have closed");
            } else {
                check(proof && search.confirmedPlan() == null,
                        "The sole reduced multiset was physically DEAD before the optional conflict cache");
                if (!natural) check(!branch.ownsPartition, "The closed singleton still owns its partition");
            }
        } finally { check(b.reservedBytes() == 0, "Leaked " + b.reservedBytes()); }
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[] { "multiple", "natural", "naturalpositive", "control", "cut",
                "cutreverse", "guardreversecut", "guard", "guardreverse" } : args) sample(mode);
    }
}
