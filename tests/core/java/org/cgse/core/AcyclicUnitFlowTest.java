// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** Independently replay every proposed delivery against the original inventory. */
public final class AcyclicUnitFlowTest {
    private static final long WORK = 6_000_000;
    private static final String TARGET = "P";

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, 128L << 20, () -> false, System::nanoTime)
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

    private static void collect(PlanStep word, BigInteger factor, Map<String, BigInteger> counts) {
        if (word instanceof PlanStep.Batch batch) {
            counts.merge(batch.recipe(), factor.multiply(BigInteger.valueOf(batch.runs())), BigInteger::add);
        } else if (word instanceof PlanStep.Repeat repeat) {
            collect(repeat.body(), factor.multiply(BigInteger.valueOf(repeat.times())), counts);
        } else for (var part : ((PlanStep.Sequence) word).children()) collect(part, factor, counts);
    }

    private static Map<String, BigInteger> counts(AcyclicUnitFlow.Hint<String> hint) {
        var counts = new LinkedHashMap<String, BigInteger>();
        collect(hint.witness(), ONE, counts);
        return counts;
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
        for (var step : counts(hint).entrySet()) {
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
        check(hint.witness().children().equals(steps) && hint.bindings().keySet().equals(counts(hint).keySet()),
                "witness handoff");
        hint.bindings().forEach((id, recipe) -> check(catalog.get(id) == recipe, "unselected binding"));
        var need = PlanVerifier.initialExact(hint.witness(), catalog, TARGET, amount, Map.of());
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
                            check(ids.containsAll(counts(hint).keySet()), "excluded allocation");
                        }
                    }
                    nanos[trial * 2 + orientation] = System.nanoTime() - start;
                    if (hint == null) throw new AssertionError("ring=" + ring + " trial=" + trial + " " + b.diagnostics());
                    replay(input, stock, hint, gap, 1);
                    check(b.reservedBytes() == 0 && b.searchWork() < WORK / 8, "budget");
                    work += b.searchWork();
                    peak = Math.max(peak, b.peakBytes());
                }
            }
            Arrays.sort(nanos);
            System.out.printf("PASS ring=%s group=%d replays=400 work=%d maxBytes=%d domain_p95_ns=%d%n",
                    ring, group, work, peak, nanos[379]);
        }
    }

    private static AcyclicUnitFlow.Hint<String> propose(List<GraphRecipe<String>> recipes, Map<String, Long> stock,
            Set<String> external, Map<String, BigInteger> seeds, String target, long amount, boolean force, PlanningBudget b) {
        try (var flow = AcyclicUnitFlow.open(recipes, stock, external, seeds.keySet(), target, amount, force, b)) {
            if (flow == null) return null;
            while (!flow.step()) {}
            return flow.result();
        }
    }

    private static void exhaustive() {
        var terminal = recipes(null, new int[]{1, 1, 1}, true, false).get(3);
        int accepted = 0;
        for (int mask = 0; mask < 64; mask++) {
            var input = new ArrayList<GraphRecipe<String>>();
            int bit = 1;
            int[] reachable = {1, 2, 4};
            for (int u = 0; u < 3; u++) for (int v = 0; v < 3; v++) if (u != v) {
                if ((mask & bit) != 0) {
                    input.add(edge(u, v));
                    reachable[u] |= 1 << v;
                }
                bit <<= 1;
            }
            input.add(terminal);
            for (int v = 0; v < 3; v++) for (int u = 0; u < 3; u++)
                if ((reachable[u] & (1 << v)) != 0) reachable[u] |= reachable[v];
            boolean connected = reachable[0] == 7 && reachable[1] == 7 && reachable[2] == 7;
            for (int x = 0; x < 4; x++) for (int y = 0; y < 4; y++) for (int z = 0; z < 4; z++) {
                var stock = Map.of("k0", (long) x, "k1", (long) y, "k2", (long) z);
                var b = budget();
                Collections.reverse(input);
                var hint = propose(input, stock, Set.of(), Map.of(), TARGET, 1, true, b);
                check(b.reservedBytes() == 0 && connected == (hint != null), "closed block");
                if (!connected) continue;
                // Arbitrary transfers between all pairs are possible.
                // Total inventory is an independent lower bound on cost.
                replay(input, stock, hint, Math.max(0, 3 - x - y - z), 1);
                accepted++;
            }
        }
        System.out.println("PASS exhaustive 3-key orientations and stock vectors, accepted=" + accepted);
    }

    private static void large() {
        final int n = 8192;
        int[] demand = new int[n];
        Arrays.fill(demand, 1);
        var input = recipes(null, demand, true, false);
        var stock = Map.of("k0", (long) n);
        for (boolean cancel : new boolean[]{true, false}) {
            var b = budget();
            try (var domain = new GraphCompiler<>(input).beginDomain(TARGET, 1, stock, Set.of(), Map.of(), true, GraphMode.ACYCLIC, b)) {
                while (true) {
                    long before = b.searchWork();
                    if (domain.step()) break;
                    check(b.searchWork() - before <= 1, "uninterruptible proposal");
                    if (cancel && b.searchWork() > 4L * n) b.cancel();
                }
                var hint = domain.unitFlowHint();
                check(!cancel && hint != null && hint.missing().isEmpty() && counts(hint).size() == n, "ring delivery");
                var transfers = counts(hint);
                check(transfers.get("finish").equals(ONE), "missing terminal");
                for (int i = 0; i < n - 1; i++) {
                    check(hint.order().get(i).equals("k" + i), "ordering");
                    check(BigInteger.valueOf(n - i - 1).equals(transfers.get("e" + i + "_" + (i + 1))), "balance");
                }
                check(b.searchWork() < 32L * n, "superlinear ring proposal");
                System.out.println("PASS ring keys=" + n + " work=" + b.searchWork() + " peak=" + b.peakBytes());
            } catch (java.util.concurrent.CancellationException expected) {
                check(cancel, "unexpected cancellation");
            }
            check(b.reservedBytes() == 0, "large proposal leak");
        }
    }

    private static void boundaries() {
        for (int n : new int[] {16, 64, 128}) {
            var d = new int[n];
            Arrays.fill(d, 1);
            var rs = recipes(null, d, true, false);
            var b = budget();
            var stock = Map.of("k0", (long) n);
            var hint = propose(rs, stock, Set.of(), Map.of(), TARGET, 1, true, b);
            if (n == 64) {
                var limited = new PlanningBudget(0, 65_536, WORK, 8192, 128L << 20, () -> false, System::nanoTime)
                        .acyclicUnitFlow(true);
                var paid = propose(rs, stock, Set.of(), Map.of(), TARGET, 1, true, limited);
                replay(rs, stock, paid, 0, 1);
                check(limited.searchWork() > 0 && limited.searchWork() <= 65_536 && limited.reservedBytes() == 0,
                        "accounted transfer");
            }
            replay(rs, stock, hint, 0, 1);
            check(b.reservedBytes() == 0, "leak");
            System.out.println("PASS size=" + n + " accepted=" + (hint != null) + " work=" + b.searchWork());
        }
        var rs = recipes(null, new int[]{1, 1}, true, false);
        var stock = Map.of("k0", 2L);
        var low = new PlanningBudget(0, 10, () -> false).acyclicUnitFlow(true);
        try {
            propose(rs, stock, Set.of(), Map.of(), TARGET, 1, true, low);
            throw new AssertionError("work limit ignored");
        } catch (PlanningBudget.Exhausted expected) {
            check(expected.limit() == PlanningStatus.Stop.SEARCH_LIMIT && low.reservedBytes() == 0, "work cleanup");
        }
        var pressure = new PlanningBudget(0, WORK, 4096, () -> false, System::nanoTime).acyclicUnitFlow(true);
        pressure.reserve(2048);
        try {
            check(propose(rs, stock, Set.of(), Map.of(), TARGET, 1, true, pressure) == null, "overcommit");
            check(pressure.reservedBytes() == 2048, "partial proposal leak");
        } finally {
            pressure.release(2048);
        }
        for (var b : List.of(budget().acyclicUnitFlow(false), budget().disableAlgorithms(Set.of("graph.unit_flow")),
                budget().unitCompatibility((left, right) -> false))) {
            check(propose(rs, stock, Set.of(), Map.of(), TARGET, 1, true, b) == null, "guard");
            check(b.reservedBytes() == 0, "guard leak");
        }
        check(propose(rs, stock, Set.of("k0"), Map.of(), TARGET, 1, true, budget()) == null, "emission");
        check(propose(rs, stock, Set.of(), Map.of("k0", ONE), TARGET, 1, true, budget()) == null, "seed");
        var small = new PlanningBudget(0, 60_000, WORK, 8192, 128L << 20, () -> false, System::nanoTime)
                .acyclicUnitFlow(false);
        var ordinary = new GraphPlanningWork<>(new GraphCompiler<>(rs), TARGET, 1, stock,
                Set.of(), Map.of(), false, true, small, GraphMode.ACYCLIC);
        try {
            while (!ordinary.step()) {}
            var plan = ordinary.result();
            PlanVerifier.verify(plan);
            check(plan.status().executable(), "ordinary fallback");
        } finally {
            ordinary.close();
        }
        check(small.reservedBytes() == 0, "fallback leak");
        var structural = budget().disableAlgorithms(Set.of("graph.unit_flow", "graph.orientation"));
        structural.enableAlgorithmMetrics();
        try (var restricted = new GraphCompiler<>(rs).beginDomain(TARGET, 1, stock,
                Set.of(), Map.of(), true, GraphMode.ACYCLIC, structural)) {
            while (!restricted.step()) {}
            check(restricted.result().mode() == GraphMode.ACYCLIC && restricted.unitFlowHint() == null,
                    "Structural ordering admitted an unchecked transfer");
            var services = structural.algorithmMetrics().algorithms();
            check(!services.containsKey("graph.unit_flow") && !services.containsKey("graph.orientation"),
                    "Disabled ordering consumed service");
        }
        check(structural.reservedBytes() == 0, "Structural ordering leak");
        var b = budget();
        b.cancel();
        try {
            propose(rs, stock, Set.of(), Map.of(), TARGET, 1, true, b);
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
            check(propose(unsafe, stock, Set.of(), Map.of(), TARGET, 1, true, budget()) == null, "unsafe recipe");
        }
        var wide = PlanningInventory.exactSnapshot(Map.of("k0", BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.valueOf(3)),
                TARGET, BigInteger.TEN));
        var wideInput = recipes(null, new int[]{1, 2}, true, false);
        var hint = propose(wideInput, wide, Set.of(), Map.of(), TARGET, Long.MAX_VALUE, true, budget());
        replay(wideInput, wide, hint, 0, Long.MAX_VALUE);
        check(counts(hint).get("e0_1").equals(BigInteger.valueOf(Long.MAX_VALUE).shiftLeft(1)), "wide transfer");
        var work = new GraphPlanningWork<>(new GraphCompiler<>(wideInput), TARGET, Long.MAX_VALUE, wide,
                Set.of(), Map.of(), false, true, budget(), GraphMode.ACYCLIC);
        try {
            while (!work.step()) {}
            var plan = work.result();
            PlanVerifier.verify(plan);
            check(plan.status().executable() && plan.patternTimesExact().equals(counts(hint)), "wide recovery");
        } finally {
            work.close();
        }
        System.out.println("PASS disabled, mixed units, low work/memory, emission, seed, cancellation, unsafe recipes, wide stock");
    }

    public static void main(String[] args) {
        exhaustive();
        large();
        sample(false);
        sample(true);
        boundaries();
    }
}
