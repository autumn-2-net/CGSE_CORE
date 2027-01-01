// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** Independently enumerate both orientations and compare every payable point to the price bounds. */
public final class CountResourceFlowTest {
    private record Instance(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                            int price) {}

    private static Instance generate(Random random, int sample) {
        int groups = 2 + random.nextInt(4), n = groups + 1 + random.nextInt(3);
        var low = new BigInteger[n + 1];
        var high = new BigInteger[n + 1];
        var x = new BigInteger[n + 1];
        BigInteger unit = sample % 5 == 0 ? ONE.shiftLeft(78) : ONE;
        x[n] = low[n] = high[n] = unit;
        var cost = new LinkedHashMap<Integer, BigInteger>();
        var weights = new int[groups][n];
        int[] orientation = new int[groups];
        for (int i = 0; i < groups; i++) orientation[i] = random.nextBoolean() ? 1 : -1;
        for (int j = 0; j < n; j++) {
            low[j] = valueOf(random.nextInt(5) - 2);
            int width = sample % 3 == 0 ? 1 : 1 + random.nextInt(2);
            high[j] = low[j].add(valueOf(width));
            x[j] = low[j].add(valueOf(random.nextInt(width + 1)));
            cost.put(j, unit.multiply(valueOf(random.nextInt(6))).add(valueOf(random.nextInt(3))));
            int a = j < groups ? j : random.nextInt(groups);
            int b = j < groups ? (j + 1) % groups : random.nextInt(groups);
            int direction = random.nextBoolean() ? 1 : -1;
            weights[a][j] = orientation[a] * direction;
            if (a != b) weights[b][j] = -orientation[b] * direction;
        }
        cost.put(n, valueOf(random.nextInt(7) - 3));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < groups; i++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < n; j++) if (weights[i][j] != 0) terms.put(j, valueOf(weights[i][j]));
            terms.put(n, valueOf(random.nextInt(5) - 2));
            var rhs = amount(terms, x);
            if (sample % 11 == 0 && i == 0) rhs = rhs.subtract(valueOf(4));
            rows.add(new ExactLinearProgram.Constraint(terms, rhs));
            if (random.nextBoolean()) {
                var opposite = new LinkedHashMap<Integer, BigInteger>();
                terms.forEach((id, c) -> opposite.put(id, c.negate()));
                rows.add(new ExactLinearProgram.Constraint(opposite, rhs.negate()));
            }
        }
        if ((sample & 1) != 0) {
            var terms = Map.of(0, valueOf(-3), 1, valueOf(4), n - 1, valueOf(-5));
            rows.add(new ExactLinearProgram.Constraint(terms, amount(terms, x).subtract(valueOf(random.nextInt(3)))));
        }
        int index = random.nextInt(rows.size() + 1);
        rows.add(index, new ExactLinearProgram.Constraint(cost, amount(cost, x)
                .add(unit.multiply(valueOf(random.nextInt(9) - 5)))));
        return new Instance(rows, low, high, index);
    }

    private static BigInteger amount(Map<Integer, BigInteger> terms, BigInteger[] point) {
        BigInteger result = ZERO;
        for (var term : terms.entrySet()) result = result.add(term.getValue().multiply(point[term.getKey()]));
        return result;
    }

    private static boolean valid(Instance data, BigInteger[] point) {
        for (int i = 0; i < point.length; i++)
            if (point[i].compareTo(data.low[i]) < 0 || point[i].compareTo(data.high[i]) > 0) return false;
        for (var row : data.rows)
            if (amount(row.terms(), point).compareTo(row.upper()) > 0) return false;
        return true;
    }

    private static List<BigInteger[]> enumerate(Instance data) {
        BigInteger[] x = data.low.clone();
        var feasible = new ArrayList<BigInteger[]>();
        while (true) {
            if (valid(data, x)) feasible.add(x.clone());
            int i = 0;
            while (i < x.length && x[i].equals(data.high[i])) {
                x[i] = data.low[i];
                i++;
            }
            if (i == x.length) return feasible;
            x[i] = x[i].add(ONE);
        }
    }

    private static PlanningBudget budget(AtomicBoolean cancelled, long memory) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, memory,
                cancelled::get, System::nanoTime);
    }

    private static boolean check(Instance data, List<BigInteger[]> answers, long quantum, boolean complete) {
        var budget = budget(new AtomicBoolean(), 32L << 20);
        boolean result;
        try (var views = CountModelViews.create(data.rows, data.low, data.high, budget);
             var flow = new CountNetwork(views.original().rows(), data.low, data.high, budget, data.price)) {
            CountFrontierChecks.finish(budget, quantum, flow::step);
            var counts = flow.counts();
            if (counts != null && (!valid(data, counts) || flow.infeasible()))
                throw new AssertionError("invalid shipment");
            if (flow.infeasible() && !answers.isEmpty()) throw new AssertionError("false resource cut");
            result = counts != null || flow.infeasible();
            if (complete && !result) throw new AssertionError("unresolved pure transportation " + data);
            flow.publishBounds(views, views.original());
            var domains = views.domains(views.original());
            for (var x : answers) for (int i = 0; i < x.length; i++)
                if (x[i].compareTo(domains.lower()[i]) < 0 ||
                        domains.upper()[i] != null && x[i].compareTo(domains.upper()[i]) > 0)
                    throw new AssertionError("published price bound removed a payable point");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("retained workspace");
        return result;
    }

    /** Compare ordinary costed flow to every assignment before the
     * resource row is applied. Fixed offsets can have arbitrary sign. */
    private static void minimum(Instance data) {
        var rows = new ArrayList<>(data.rows());
        var cost = new TreeMap<>(rows.remove(data.price()).terms());
        cost.remove(data.low().length - 1);
        var objective = new BigInteger[data.low().length];
        Arrays.fill(objective, ZERO);
        cost.forEach((id, value) -> objective[id] = value);
        var network = new Instance(rows, data.low(), data.high(), -1);
        var optimum = enumerate(network).stream().map(p -> amount(cost, p)).min(BigInteger::compareTo);
        var b = budget(new AtomicBoolean(), 32L << 20);
        try (var flow = new CountNetwork(rows, data.low(), data.high(), b).minimize(objective)) {
            CountFrontierChecks.finish(b, 1, flow::step);
            var point = flow.counts();
            if (optimum.isPresent()) {
                if (flow.infeasible() || point == null || !valid(network, point) ||
                        !amount(cost, point).equals(optimum.orElseThrow()))
                    throw new AssertionError("Missed minimum transport cost " + b.diagnostics());
            } else if (point != null) throw new AssertionError("Unexpected feasible flow");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Cost graph retained");
    }

    private static void moreExpensiveFace() {
        // Both paths meet demand. The cheapest one violates another row.
        // An unsatisfied repair on its face cannot close the full problem.
        var mustBuy = new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), ONE.negate());
        var limited = new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, ONE), ONE);
        var price = new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, valueOf(7)), valueOf(7));
        var data = new Instance(List.of(mustBuy, limited, price), new BigInteger[] {ZERO, ZERO},
                new BigInteger[] {ONE, ONE}, 2);
        var answers = enumerate(data);
        if (answers.size() != 1 || !ONE.equals(answers.get(0)[1])) throw new AssertionError("test setup");
        check(data, answers, 32_768, false);
    }

    private static void wideAndUnbounded() {
        var size = ONE.shiftLeft(128);
        var supply = new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), size.negate());
        var capacity = new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE), size);
        var price = new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, ONE), size);
        var data = new Instance(List.of(supply, price, capacity), new BigInteger[] {ZERO, ZERO},
                new BigInteger[] {null, null}, 1);
        var cancelled = new AtomicBoolean();
        var budget = budget(cancelled, 32L << 20);
        try (var flow = new CountNetwork(data.rows, data.low, data.high, budget, data.price)) {
            while (!flow.step()) {}
            if (!Arrays.equals(flow.counts(), new BigInteger[] {ZERO, size}) || flow.progress() != 1)
                throw new AssertionError("expanded the flow one token at a time");
        }
        try (var flow = new CountNetwork(data.rows, data.low, data.high, budget, data.price)) {
            if (CountFrontierChecks.visit(budget, 1, flow::step)) throw new AssertionError("did not yield");
            cancelled.set(true);
            try {
                while (!flow.step()) {}
                throw new AssertionError("ignored cancellation");
            } catch (CancellationException expected) {}
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("cancelled flow leaked");
        var tiny = budget(new AtomicBoolean(), 100);
        try (var flow = new CountNetwork(data.rows, data.low, data.high, tiny, data.price)) {
            if (!flow.step() || flow.infeasible() || flow.counts() != null)
                throw new AssertionError("refused workspace is inconclusive");
        }
        if (tiny.reservedBytes() != 0) throw new AssertionError("refused flow leaked");
    }

    private static void overlappingCuts(Random random) {
        for (int i = 0; i < 384; i++) {
            var data = generate(random, i);
            int n = data.low.length - 1;
            for (int k = 0; k < n; k++) {
                Map<Integer, BigInteger> terms = new LinkedHashMap<>();
                for (int j = 0; j < n; j++)
                    if (random.nextBoolean()) terms.put(j, random.nextBoolean() ? ONE : ONE.negate());
                data.rows.add(new ExactLinearProgram.Constraint(terms, valueOf(random.nextInt(8))));
            }
            check(data, enumerate(data), 32_768, false);
        }
    }

    private static void portfolio() {
        // Every machine must be assigned once. Every position has capacity
        // one. The cost is a sum of positive row and column prices, plus a
        // nonnegative surcharge. The diagonal attains the lower bound.
        int n = 48, width = 5;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        Map<Integer, BigInteger> cost = new TreeMap<>();
        for (int i = 0; i < n; i++) {
            Map<Integer, BigInteger> demand = new TreeMap<>(), capacity = new TreeMap<>();
            for (int k = 0; k < width; k++) {
                int j = (i + k) % n;
                demand.put(i * width + k, ONE.negate());
                capacity.put(((i + n - k) % n) * width + k, ONE);
                cost.put(i * width + k, valueOf(i + j + 2L + k));
            }
            rows.add(new ExactLinearProgram.Constraint(demand, ONE.negate()));
            rows.add(new ExactLinearProgram.Constraint(capacity, ONE));
        }
        var low = new BigInteger[n * width];
        var high = low.clone();
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ONE);
        for (int shortage : new int[] {0, 1}) {
            var instance = new ArrayList<>(rows);
            instance.add(new ExactLinearProgram.Constraint(cost, valueOf(n * (n + 1L) - shortage)));
            var budget = budget(new AtomicBoolean(), 16L << 20);
            try (var models = CountModelViews.create(instance, low, high, budget);
                 var search = new CountViewSearch(models, budget)) {
                if (!search.startResourceFlow()) throw new AssertionError("missed incidence model");
                while (!search.step()) {}
                if (search.infeasible() != (shortage > 0) || (search.counts() == null) != (shortage > 0))
                    throw new AssertionError("resource decision");
                if (shortage == 0 && !valid(new Instance(instance, low, high, rows.size()), search.counts()))
                    throw new AssertionError("assignment witness");
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("retained price arm");
        }
    }

    private static void deniedWorkspace() {
        long bytes = 1L << 20;
        var budget = new PlanningBudget(0, 10000, bytes, () -> false, System::nanoTime);
        // x + y >= 1, with both counts in [0, 1].
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), ONE.negate()));
        var low = new BigInteger[] {ZERO, ZERO};
        var high = new BigInteger[] {ONE, ONE};
        var objective = new BigInteger[] {ONE, BigInteger.TWO};
        if (!budget.tryReserve(bytes)) throw new AssertionError("Unable to apply memory pressure");
        try (var declined = new CountNetwork(rows, low, high, budget)) {
            declined.minimize(objective);
            wrongDimension(declined);
            if (!declined.step() || declined.counts() != null || declined.infeasible()) {
                throw new AssertionError("A denied workspace must not decide the model");
            }
        }
        if (budget.reservedBytes() != bytes) throw new AssertionError("Decline disturbed another owner's reservation");
        budget.release(bytes);
        try (var fresh = new CountNetwork(rows, low, high, budget)) {
            wrongDimension(fresh);
            fresh.minimize(objective);
            while (!fresh.step()) budget.charge(1);
            var v = fresh.counts();
            if (v == null || fresh.infeasible() || v.length != 2 || v[0].signum() < 0 || v[0].compareTo(ONE) > 0 ||
                    v[1].signum() < 0 || v[1].compareTo(ONE) > 0 || v[0].add(v[1]).compareTo(ONE) < 0) {
                throw new AssertionError("Missing or invalid result after releasing the competing reservation");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked network workspace");
    }

    private static void wrongDimension(CountNetwork network) {
        for (int n : new int[] {0, 1, 3}) {
            try {
                network.minimize(new BigInteger[n]);
                throw new AssertionError("Accepted a " + n + "-column objective for two variables");
            } catch (IllegalArgumentException expected) {
                // The original dimension is still available even if the workspace is not.
            }
        }
    }

    public static void main(String[] args) {
        deniedWorkspace();
        var random = new Random(4816101);
        int conclusive = 0, payable = 0;
        for (int trial = 0; trial < 1024; trial++) {
            var data = generate(random, trial);
            if ((trial & 1) == 0) minimum(data);
            var answers = enumerate(data);
            payable += answers.size();
            for (int quantum : new int[] {1, 32_768})
                if (check(data, answers, quantum, (trial & 1) == 0)) conclusive++;
        }
        moreExpensiveFace();
        wideAndUnbounded();
        overlappingCuts(random);
        portfolio();
        System.out.println("Price bounds verified over " + payable + " points. Conclusive with two slice sizes " +
                conclusive + "/2048 including additional non-network constraints.");
    }
}
