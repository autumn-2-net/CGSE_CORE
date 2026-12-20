// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Independent cuts on tiny graphs, and physical receipts in unscaled units. */
public final class CountStockFlowTest {
    private static int solved, cases, single, separate;
    private record Edge(int from, int to) {}

    public static void main(String[] args) {
        var rng = new Random(509341);
        for (int orientation = 0; orientation < 16; orientation++) {
            var edges = new ArrayList<Edge>();
            for (int i = 0; i < 4; i++) {
                int j = (i + 1) % 4;
                edges.add((orientation & 1 << i) == 0 ? new Edge(i, j) : new Edge(j, i));
            }
            for (int value = 0; value < 625; value++) {
                int[] rhs = new int[4];
                for (int i = 0, v = value; i < 4; i++, v /= 5) rhs[i] = v % 5 - 2;
                Collections.shuffle(edges, rng);
                checkFlow(rhs, edges, true, rng);
            }
        }
        for (int attempt = 0; attempt < 4000; attempt++) {
            int n = 2 + rng.nextInt(6);
            var edges = new ArrayList<Edge>();
            int[] rhs = new int[n];
            for (int i = 0; i < n; i++) {
                rhs[i] = rng.nextInt(9) - 4;
                if (i > 0) {
                    int j = rng.nextInt(i);
                    edges.add(rng.nextBoolean() ? new Edge(i, j) : new Edge(j, i));
                }
            }
            for (int j = rng.nextInt(2 * n); j > 0; j--) {
                int from = rng.nextInt(n), to = rng.nextInt(n + 1);
                if (from != to) edges.add(new Edge(from, to));
            }
            checkFlow(rhs, edges, false, rng);
        }
        // An idle stock at row 2 cannot cross into the first closed set.
        // A single purchase at row 0 covers both shortages, despite the
        // smaller deficit of the entire graph.
        checkFlow(new int[]{0, -1, 1, -3}, List.of(new Edge(1, 0), new Edge(2, 1), new Edge(3, 0)), false, rng);
        checkFlow(new int[]{-4, -4, 2, 2, 2}, List.of(new Edge(0, 1), new Edge(1, 2),
                new Edge(0, 3), new Edge(4, 3)), false, rng);
        // The opposite demands in this cycle have no common supplier.
        var split = List.of(new Edge(0, 1), new Edge(2, 1), new Edge(2, 3), new Edge(4, 3),
                new Edge(4, 5), new Edge(6, 5), new Edge(6, 7), new Edge(0, 7));
        checkFlow(new int[]{-1, 0, 0, 0, -1, 0, 0, 0}, split, true, rng);
        for (int i = 0; i < 256; i++) {
            int[] b = new int[8];
            for (int j = 0; j < b.length; j++) b[j] = (i >>> j & 1) * ((j & 1) == 0 ? -1 : 1);
            checkFlow(b, split, true, rng);
        }
        converter();
        check(single > 0 && separate > 0, "No positive purchase instances");
        System.out.println("CountStockFlowTest models=" + cases + " witnesses=" + solved +
                " single=" + single + " split=" + separate);
    }

    private static void checkFlow(int[] rhs, List<Edge> edges, boolean circuit, Random rng) {
        cases++;
        int n = rhs.length;
        boolean[] terminal = new boolean[n];
        Arrays.fill(terminal, true);
        for (var e : edges) terminal[e.from()] = false;
        var model = new CountStockFlow(n, edges.size());
        var unit = new BigInteger[n];
        var slack = new BigInteger[n];
        var order = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) order.add(i);
        Collections.shuffle(order, rng);
        for (int i : order) {
            unit[i] = ONE.shiftLeft(rng.nextInt(110)).add(valueOf(rng.nextInt(9)));
            var rem = new BigInteger(unit[i].bitLength(), rng).mod(unit[i]);
            slack[i] = valueOf(rhs[i]).multiply(unit[i]).add(rem);
            model.include(i, slack[i]);
            if (terminal[i] && rhs[i] >= 0) model.terminal(i, i, ONE, slack[i].negate());
        }
        for (int i = 0; i < edges.size(); i++) {
            var e = edges.get(i);
            check(model.link(e.from(), unit[e.from()], i, e.to(), e.to() == n ? null : unit[e.to()]),
                    "Refused unit flow");
        }
        int work = 0;
        while (!model.step()) check(++work < 10000, "Did not finish");

        // Every requested unit can move along a directed path. Check all
        // subsets without an exit, independently of the residual algorithm.
        boolean funded = feasible(rhs, edges);
        int need = deficit(rhs, edges);
        check(need >= 0 && (funded == (need == 0)), "Inconsistent subset enumeration");
        if (edges.stream().noneMatch(e -> e.to() == n))
            check(need >= -Arrays.stream(rhs).sum(), "Overlooked aggregate shortfall");
        boolean one = false, any = false;
        if (!funded && need > 0) {
            for (int i = 0; i < n; i++) if (terminal[i] && rhs[i] >= 0) {
                rhs[i] += need;
                one |= feasible(rhs, edges);
                rhs[i] -= need;
            }
            int[] relaxed = rhs.clone();
            for (int i = 0; i < n; i++) if (terminal[i] && rhs[i] >= 0) relaxed[i] += need;
            any = feasible(relaxed, edges);
            if (circuit) check(any == enumerate(0, need, rhs, terminal, edges), "Cut vs explicit placement");
        }
        if (model.failed()) {
            if (funded || one || any) throw new AssertionError("Lost route " + Arrays.toString(rhs) + " " + edges);
            return;
        }
        check(funded || any, "Paid a closed set without any reachable supplier");
        solved++;
        int bills = 0, bought = 0;
        for (int i = 0; i < n; i++) {
            var price = model.purchased(i);
            if (price.signum() == 0) continue;
            check(!funded && price.signum() > 0 && terminal[i], "Spurious shortage");
            slack[i] = slack[i].add(price);
            check(slack[i].remainder(unit[i]).signum() == 0, "Wasted a lot remainder");
            bought += slack[i].divide(unit[i]).intValueExact() - rhs[i];
            bills++;
        }
        if (one) { single++; check(bills == 1, "Fragmented a sufficient single purchase"); }
        if (bills > 1) separate++;
        check(funded || bought == need && need > 0, "Overbought");
        check(bills == model.tightPurchases(), "Uncertified invoice");
        for (int i = 0; i < edges.size(); i++) {
            int u = edges.get(i).from(), v = edges.get(i).to();
            var x = model.assigned(i);
            check(x.signum() >= 0, "Negative assignment");
            slack[u] = slack[u].add(x.multiply(unit[u]));
            if (v < n) slack[v] = slack[v].subtract(x.multiply(unit[v]));
        }
        for (var s : slack) check(s.signum() >= 0, "Unpaid row");
    }

    private static boolean feasible(int[] rhs, List<Edge> edges) {
        subsets: for (int mask = 1; mask < 1 << rhs.length; mask++) {
            int total = 0;
            for (int i = 0; i < rhs.length; i++) if ((mask & 1 << i) != 0) total += rhs[i];
            if (total >= 0) continue;
            for (var e : edges) if ((mask & 1 << e.from()) != 0 && (mask & 1 << e.to()) == 0)
                continue subsets;
            return false;
        }
        return true;
    }

    // Maximum deficit of any closed material set. Enumerate every
    // subset from the input graph without consulting the chosen arcs.
    private static int deficit(int[] rhs, List<Edge> edges) {
        int shortage = 0;
        subsets: for (int mask = 1; mask < 1 << rhs.length; mask++) {
            int total = 0;
            for (int i = 0; i < rhs.length; i++) if ((mask & 1 << i) != 0) total += rhs[i];
            if (-total <= shortage) continue;
            for (var e : edges) if ((mask & 1 << e.from()) != 0 && (mask & 1 << e.to()) == 0)
                continue subsets;
            shortage = -total;
        }
        return shortage;
    }

    private static boolean enumerate(int at, int left, int[] rhs, boolean[] terminals, List<Edge> edges) {
        if (left == 0) return feasible(rhs, edges);
        if (at == rhs.length) return false;
        for (int i = 0; i <= (terminals[at] && rhs[at] >= 0 ? left : 0); i++) {
            rhs[at] += i;
            boolean ok = enumerate(at + 1, left - i, rhs, terminals, edges);
            rhs[at] -= i;
            if (ok) return true;
        }
        return false;
    }

    private static void converter() {
        for (int output = 1; output < 6; output++) for (int batch = 1; batch < 5; batch++)
            for (int held = 0; held <= 20; held++) for (int n = 1; n < 20; n++) {
                var model = new CountStockFlow(3, 2);
                model.include(0, valueOf(-n));
                model.include(1, valueOf(2));
                model.deposit(1, 1, valueOf(output), valueOf(held / 3));
                model.terminal(1, 2, valueOf(3), valueOf(-held));
                model.link(0, ONE, 0, 1, valueOf(batch));
                while (!model.step()) {}
                check(!model.failed() && model.assigned(0).equals(valueOf(n)), "Dropped a conversion");
                int runs = Math.max(0, (n * batch - 2 + output - 1) / output);
                check(model.assigned(1).equals(valueOf(runs)), "Consumed surplus");
                check(model.purchased(2).equals(valueOf(Math.max(0, 3 * runs - held))), "Incorrect conversion credit");
            }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
