// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** Reproducible experiment B, with explicit serial inventory replay independent of the network. */
public final class AcyclicUnitFlowTest {
    private static final long WORK = 6_000_000;
    private static final String TARGET = "P";

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, 128L << 20, () -> false, System::nanoTime, true)
                .acyclicUnitFlow(true);
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static GraphRecipe<String> edge(int a, int b) {
        String id = "e" + a + "_" + b;
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("k" + a, 1)), Map.of("k" + b, 1L));
    }

    private static List<GraphRecipe<String>> recipes(int[] parent, int[] demand, boolean ring, boolean reverse) {
        var list = new ArrayList<GraphRecipe<String>>();
        int n = demand.length;
        if (ring) {
            for (int i = 0; i < n; i++) list.add(edge(i, (i + 1) % n));
        } else {
            for (int i = n - 1; i > 0; i--) {
                list.add(edge(i, parent[i]));
                list.add(edge(parent[i], i));
            }
        }
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        for (int i = 0; i < n; i++) {
            int k = reverse ? n - 1 - i : i;
            inputs.add(new GraphRecipe.Slot<>("k" + k, demand[k], i));
        }
        list.add(new GraphRecipe<>("finish", "finish", inputs, Map.of(TARGET, 1L)));
        return list;
    }

    private static void replay(List<GraphRecipe<String>> recipes, Map<String, Long> stock,
                               AcyclicUnitFlow.Hint<String> hint, int gap, long amount) {
        check(hint != null, "missing allocation");
        var order = hint.order();
        check(new HashSet<>(order).size() == order.size() && order.get(order.size() - 1).equals(TARGET), "rank");
        var catalog = new LinkedHashMap<String, GraphRecipe<String>>();
        for (var recipe : recipes) catalog.put(recipe.id(), recipe);
        var inventory = new HashMap<>(PlanningInventory.exactAmounts(stock));
        var missing = hint.missing();
        check(!missing.containsKey(TARGET) && missing.values().stream().reduce(ZERO, BigInteger::add)
                .equals(BigInteger.valueOf(gap)), "wrong refill " + missing);
        missing.forEach((k, v) -> inventory.merge(k, v, BigInteger::add));
        var steps = new ArrayList<PlanStep>();
        for (var step : hint.counts().entrySet()) {
            var recipe = catalog.get(step.getKey());
            var runs = step.getValue();
            check(recipe != null && runs.signum() > 0, "unknown recipe");
            for (var input : recipe.slots()) {
                for (var out : recipe.executionOutputs().keySet())
                    check(order.indexOf(input.key()) >= 0 && order.indexOf(input.key()) < order.indexOf(out), "back edge");
                var cost = runs.multiply(BigInteger.valueOf(input.amount()));
                check(inventory.merge(input.key(), cost.negate(), BigInteger::add).signum() >= 0, "unfunded prefix");
            }
            recipe.executionOutputs().forEach((k, v) -> inventory.merge(k, runs.multiply(BigInteger.valueOf(v)), BigInteger::add));
            steps.add(PlanStep.batch(recipe.id(), runs));
        }
        check(inventory.get(TARGET).subtract(PlanningInventory.exactAmount(stock, TARGET)).equals(BigInteger.valueOf(amount)),
                "forced net production");
        var need = PlanVerifier.initialExact(new PlanStep.Sequence(steps), catalog, TARGET, amount, Map.of());
        var diff = new HashMap<String, BigInteger>();
        need.forEach((k, v) -> {
            var extra = v.subtract(PlanningInventory.exactAmount(stock, k));
            if (extra.signum() > 0) diff.put(k, extra);
        });
        check(missing.equals(diff), "PlanVerifier disagreement");
    }

    private static void sample(boolean ring) {
        Random random = new Random(20261212L);
        for (int group = 0; group < 3; group++) {
            int cancelled = 0;
            long work = 0, peak = 0;
            long[] nanos = new long[400];
            for (int trial = 0; trial < 200; trial++) {
                int n = 2 + random.nextInt(5);
                int[] parent = new int[n], demand = new int[n];
                int total = 0;
                for (int i = 0; i < n; i++) {
                    if (i > 0) parent[i] = random.nextInt(i);
                    total += demand[i] = 1 + random.nextInt(4);
                }
                var stock = new LinkedHashMap<String, Long>();
                int gap = group == 2 ? 1 : 0;
                if (group == 0) stock.put("k" + random.nextInt(n), (long) total);
                else for (int i = 0; i < total - gap; i++) stock.merge("k" + random.nextInt(n), 1L, Long::sum);
                for (int orientation = 0; orientation < 2; orientation++) {
                    var input = recipes(parent, demand, ring, orientation == 1);
                    var b = budget();
                    long start = System.nanoTime();
                    AcyclicUnitFlow.Hint<String> hint;
                    try (var domain = new GraphCompiler<>(input).beginDomain(TARGET, 1, stock, Set.of(), Map.of(), true, GraphMode.ACYCLIC, b)) {
                        while (!domain.step()) {}
                        hint = domain.unitFlowHint();
                        if (hint != null) {
                            var ids = new HashSet<String>();
                            for (var recipe : domain.result().catalog()) {
                                ids.add(recipe.id());
                                for (var in : recipe.inputs().keySet())
                                    for (var out : recipe.executionOutputs().keySet())
                                        check(hint.order().indexOf(in) < hint.order().indexOf(out), "non-DAG projection");
                            }
                            check(ids.containsAll(hint.counts().keySet()), "excluded allocation");
                        }
                    }
                    nanos[trial * 2 + orientation] = System.nanoTime() - start;
                    if (hint == null) throw new AssertionError("ring=" + ring + " trial=" + trial + " " + b.diagnostics());
                    replay(input, stock, hint, gap, 1);
                    if (!b.diagnostics().contains("removed=0;")) cancelled++;
                    check(b.reservedBytes() == 0 && b.searchWork() < WORK / 8, "budget");
                    work += b.searchWork();
                    peak = Math.max(peak, b.peakBytes());
                }
            }
            Arrays.sort(nanos);
            System.out.printf("PASS ring=%s group=%d replays=400 cancellations=%d work=%d maxBytes=%d domain_p95_ns=%d%n",
                    ring, group, cancelled, work, peak, nanos[379]);
        }
    }

    private static void circulation() throws ReflectiveOperationException {
        var ctor = Class.forName("org.cgse.core.AcyclicUnitFlow$Edge").getDeclaredConstructor(String.class, int.class, int.class);
        ctor.setAccessible(true);
        var edges = List.of(ctor.newInstance("ab", 0, 1), ctor.newInstance("ba", 1, 0),
                ctor.newInstance("bc", 1, 2), ctor.newInstance("ca", 2, 0));
        var outgoing = List.of(List.of(0), List.of(1, 2), List.of(3));
        var flow = new BigInteger[]{BigInteger.valueOf(8), BigInteger.valueOf(4), BigInteger.valueOf(3), BigInteger.valueOf(3)};
        var cancel = AcyclicUnitFlow.class.getDeclaredMethod("cancelCirculations", List.class, BigInteger[].class, List.class, PlanningBudget.class);
        cancel.setAccessible(true);
        check((int)cancel.invoke(null, edges, flow, outgoing, budget()) == 2, "circulation cancellation");
        check(Arrays.equals(flow, new BigInteger[]{ONE, ZERO, ZERO, ZERO}), "net transfer changed");
        System.out.println("PASS explicit antiparallel + three-way circulation removal, net A->B=1");
    }

    private static void boundaries() {
        for (int n : new int[] {16, 64, 128}) {
            var d = new int[n];
            Arrays.fill(d, 1);
            var rs = recipes(null, d, true, false);
            var b = budget();
            var stock = Map.of("k0", (long) n);
            var hint = AcyclicUnitFlow.propose(rs, stock, Set.of(), Map.of(), TARGET, 1, true, b);
            if (n == 64) {
                var limited = new PlanningBudget(0, 65_536, WORK, 8192, 128L << 20, () -> false, System::nanoTime, true)
                        .acyclicUnitFlow(true);
                check(AcyclicUnitFlow.propose(rs, stock, Set.of(), Map.of(), TARGET, 1, true, limited) == null,
                        "projected network should fall back");
                check(limited.diagnostics().contains("work_limit"), "network limit");
                check(limited.searchWork() > 0 && limited.searchWork() < 8192 && limited.reservedBytes() == 0, "reserve fallback");
            }
            if (n < 128) replay(rs, stock, hint, 0, 1);
            else check(hint == null, "large block");
            check(b.reservedBytes() == 0, "leak");
            System.out.println("PASS size=" + n + " accepted=" + (hint != null) + " work=" + b.searchWork());
        }
        var rs = recipes(null, new int[]{1, 1}, true, false);
        var stock = Map.of("k0", 2L);
        for (var b : List.of(budget().acyclicUnitFlow(false), budget().unitCompatibility((left, right) -> false),
                new PlanningBudget(0, 10, () -> false).acyclicUnitFlow(true),
                new PlanningBudget(0, WORK, 4096, () -> false, System::nanoTime).acyclicUnitFlow(true))) {
            check(AcyclicUnitFlow.propose(rs, stock, Set.of(), Map.of(), TARGET, 1, true, b) == null, "guard");
            check(b.reservedBytes() == 0, "guard leak");
        }
        check(AcyclicUnitFlow.propose(rs, stock, Set.of("k0"), Map.of(), TARGET, 1, true, budget()) == null, "emission");
        check(AcyclicUnitFlow.propose(rs, stock, Set.of(), Map.of("k0", ONE), TARGET, 1, true, budget()) == null, "seed");
        var small = new PlanningBudget(0, 60_000, WORK, 8192, 128L << 20, () -> false, System::nanoTime, true)
                .acyclicUnitFlow(true);
        var ordinary = new GraphPlanningWork<>(new GraphCompiler<>(rs), TARGET, 1, stock,
                Set.of(), Map.of(), false, true, small, GraphMode.ACYCLIC);
        try {
            while (!ordinary.step()) {}
            var plan = ordinary.result();
            PlanVerifier.verify(plan);
            check(plan.feasible() && !small.diagnostics().contains("acyclic_unit_flow"), "ordinary fallback");
        } finally {
            ordinary.close();
        }
        check(small.reservedBytes() == 0, "fallback leak");
        var b = budget();
        b.cancel();
        try {
            AcyclicUnitFlow.propose(rs, stock, Set.of(), Map.of(), TARGET, 1, true, b);
            throw new AssertionError("cancellation swallowed");
        } catch (java.util.concurrent.CancellationException expected) {
            check(b.reservedBytes() == 0, "cancel leak");
        }
        for (var invalid : List.of(
                new GraphRecipe<>("growth", "growth", List.of(new GraphRecipe.Slot<>("k0", 1)), Map.of("k1", 2L)),
                new GraphRecipe<>("extra", "extra", List.of(new GraphRecipe.Slot<>("k0", 1)), Map.of("k1", 1L, "k0", 1L)),
                new GraphRecipe<>("state", "state", List.of(new GraphRecipe.Slot<>("k0", 1, 0, true, true)), Map.of("k1", 1L, "k0", 1L)),
                new GraphRecipe<>("self", "self", List.of(new GraphRecipe.Slot<>("k0", 1)), Map.of("k0", 1L)),
                new GraphRecipe<>("config", "config", List.of(new GraphRecipe.Slot<>("k0", 1, 0, true)), Map.of("k1", 1L)))) {
            var unsafe = new ArrayList<>(rs);
            unsafe.add(invalid);
            check(AcyclicUnitFlow.propose(unsafe, stock, Set.of(), Map.of(), TARGET, 1, true, budget()) == null, "unsafe recipe");
        }
        var wide = PlanningInventory.exactSnapshot(Map.of("k0", BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.valueOf(3)),
                TARGET, BigInteger.TEN));
        var wideInput = recipes(null, new int[]{1, 2}, true, false);
        var hint = AcyclicUnitFlow.propose(wideInput, wide, Set.of(), Map.of(), TARGET, Long.MAX_VALUE, true, budget());
        replay(wideInput, wide, hint, 0, Long.MAX_VALUE);
        check(hint.counts().get("e0_1").equals(BigInteger.valueOf(Long.MAX_VALUE).shiftLeft(1)), "wide transfer");
        var work = new GraphPlanningWork<>(new GraphCompiler<>(wideInput), TARGET, Long.MAX_VALUE, wide,
                Set.of(), Map.of(), false, true, budget(), GraphMode.ACYCLIC);
        try {
            while (!work.step()) {}
            var plan = work.result();
            PlanVerifier.verify(plan);
            check(plan.feasible() && plan.patternTimesExact().equals(hint.counts()), "wide recovery");
        } finally {
            work.close();
        }
        System.out.println("PASS disabled, mixed units, low work/memory, emission, seed, cancellation, unsafe recipes, wide stock");
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        circulation();
        sample(false);
        sample(true);
        boundaries();
    }
}
