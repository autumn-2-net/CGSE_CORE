// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;
import org.cgse.core.ExactLinearProgram.Constraint;

/** Original assignment streams from CoreLearningOracle, CoreScopeOracle and SoftLearningCompare. */
public final class HistoricalCoreConstraintsTest {
    private static final int WORK = 20_000_000;
    private static final long ROOM = 256L << 20;
    private static int proofs, assignments, interruptions;

    private static BitSet bits(int... ids) {
        var edge = new BitSet();
        for (int id : ids) edge.set(id);
        return edge;
    }

    private static void observe(CountHittingSet search, List<BitSet> edges, BigInteger[] weights, BigInteger optimum) {
        if (optimum != null && (search.infeasible() || search.lowerBound().compareTo(optimum) > 0))
            throw new AssertionError("invalid lower bound");
        var point = search.counts();
        if (search.optimal() && (point == null || !search.cost().equals(optimum)))
            throw new AssertionError("false optimum");
        if (point == null) return;
        var paid = new BitSet();
        BigInteger price = ZERO;
        for (int i = 0; i < weights.length; i++) {
            if (ONE.equals(point[i])) {
                paid.set(i);
                price = price.add(weights[i]);
            } else if (!ZERO.equals(point[i])) throw new AssertionError("non-binary selector");
        }
        for (var edge : edges) if (!edge.intersects(paid)) throw new AssertionError("unpaid constraint");
        if (optimum == null || price.compareTo(optimum) < 0 || !price.equals(search.cost()))
            throw new AssertionError("incorrect witness price");
    }

    private static void cover(List<BitSet> edges, BigInteger[] weights, BigInteger optimum,
                              PlanningBudget b, boolean requireClosure) {
        try (var search = new CountHittingSet(edges, weights, b)) {
            try {
                while (!search.step()) observe(search, edges, weights, optimum);
                if (requireClosure && (optimum == null ? !search.infeasible() : !search.optimal()))
                    throw new AssertionError("unsettled small cover");
            } finally {
                observe(search, edges, weights, optimum);
            }
        } catch (PlanningBudget.Exhausted stopped) {
            if (requireClosure || stopped.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stopped;
            interruptions++;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("cover memory");
        }
    }

    private static void hitting(Random random) {
        for (int t = 0; t < 3000; t++) {
            int n = 1 + random.nextInt(11);
            var weights = new BigInteger[n];
            for (int i = 0; i < n; i++) weights[i] = valueOf(1 + random.nextInt(29)).shiftLeft(t % 11 == 0 ? 150 : 0);
            var edges = new ArrayList<BitSet>();
            for (int j = 0; j < 1 + random.nextInt(20); j++) {
                var edge = new BitSet();
                for (int i = 0; i < n; i++) if (random.nextInt(3) == 0) edge.set(i);
                if (t % 7 != 0 && edge.isEmpty()) edge.set(random.nextInt(n));
                edges.add(edge);
            }
            BigInteger best = null;
            masks: for (int mask = 0; mask < 1 << n; mask++) {
                assignments++;
                for (var edge : edges) {
                    int i = edge.nextSetBit(0);
                    while (i >= 0 && (mask & 1 << i) == 0) i = edge.nextSetBit(i + 1);
                    if (i < 0) continue masks;
                }
                BigInteger price = ZERO;
                for (int i = 0; i < n; i++) if ((mask & 1 << i) != 0) price = price.add(weights[i]);
                if (best == null || best.compareTo(price) > 0) best = price;
            }
            cover(edges, weights, best, new PlanningBudget(0, 500_000, ROOM, () -> false, System::nanoTime), true);
            cover(edges, weights, best, new PlanningBudget(0, 256 + random.nextInt(1200), ROOM,
                    () -> false, System::nanoTime), false);
        }
    }

    private static BigInteger[] fill(int n, BigInteger value) {
        var a = new BigInteger[n];
        Arrays.fill(a, value);
        return a;
    }

    private static CountProof.Certificate check(List<Constraint> rows, BigInteger[] low, BigInteger[] high,
                                                 boolean satisfiable, PlanningBudget b) {
        try (var search = new CountLcg(rows, low, high, b, true)) {
            while (!search.step()) {}
            var point = HistoricalCountAssertions.retained(rows, low, high, search);
            if (satisfiable != (point != null) || satisfiable == search.infeasible())
                throw new AssertionError("wrong integer scope");
            if (satisfiable) return null;
            var proof = search.certificate();
            if (HistoricalCountAssertions.replay(rows, low, high, proof, 1_000_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("unreplayable closed scope");
            proofs++;
            return proof;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("clause memory");
        }
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, ROOM, () -> false, System::nanoTime);
    }

    private static Constraint floor(int id, BigInteger bound) {
        return new Constraint(Map.of(id, ONE.negate()), bound.negate());
    }

    private static void redundant(Random random) {
        var hard = new Constraint(Map.of(0, ONE, 1, ONE), ONE);
        for (int t = 0; t < 300; t++) {
            int n = 2 + random.nextInt(5);
            var low = fill(n, ZERO);
            var high = fill(n, TWO);
            var extra = new ArrayList<Constraint>();
            for (int i = 0; i < 12; i++) {
                int id = i < 2 ? i : random.nextInt(n);
                extra.add(i < 2 ? floor(id, ONE) : new Constraint(Map.of(id, ONE), valueOf(2 + random.nextInt(5))));
            }
            Collections.shuffle(extra, random);
            extra.add(0, hard);
            check(extra, low, high, false, budget());
            // Independent minimal contradiction: x+y <= 1, x >= 1, y >= 1.
            var necessary = List.of(hard, floor(0, ONE), floor(1, ONE));
            var proof = check(necessary, low, high, false, budget());
            var altered = new ArrayList<>(proof.axioms());
            if (!altered.remove(new CountProof.Row(hard.terms(), hard.upper())))
                throw new AssertionError("missing hard axiom");
            var tampered = new CountProof.Certificate(proof.scope(), n, altered, proof.forbidden(),
                    proof.farkas(), true, proof.derived());
            if (CountProof.verify(tampered, 200_000) == CountProof.Verdict.VERIFIED)
                throw new AssertionError("tampered proof accepted");
            for (var row : necessary) {
                var without = new ArrayList<>(necessary);
                without.remove(row);
                check(without, low, high, true, budget());
                if (HistoricalCountAssertions.replay(without, low, high, proof, 200_000) == CountProof.Verdict.VERIFIED)
                    throw new AssertionError("missing premise accepted");
            }
        }
    }

    private static void shiftedScopes() {
        var random = new Random(928194);
        for (int t = 0; t < 800; t++) {
            int n = 2 + random.nextInt(3);
            var offset = t % 5 == 0 ? ONE.shiftLeft(100) : ZERO;
            var low = fill(n, offset);
            var high = fill(n, offset.add(TWO));
            var rows = new ArrayList<Constraint>();
            for (int r = 0; r < 9; r++) {
                var terms = new TreeMap<Integer, BigInteger>();
                var rhs = valueOf(random.nextInt(9) - 4);
                for (int i = 0; i < n; i++) {
                    var c = valueOf(random.nextInt(11) - 5);
                    if (c.signum() != 0) terms.put(i, c);
                    rhs = rhs.add(c.multiply(low[i]));
                }
                rows.add(new Constraint(terms, rhs));
            }
            // The first two rows are hard. Enumerate the exact sensitivity
            // of every remaining premise without relying on proof order.
            boolean[] exists = new boolean[rows.size()];
            int size = 1;
            for (int i = 0; i < n; i++) size *= 3;
            for (int mask = 0; mask < size; mask++) {
                int code = mask;
                BigInteger[] point = low.clone();
                for (int i = 0; i < n; i++, code /= 3) point[i] = point[i].add(valueOf(code % 3));
                if (CountSoftOptimumTest.valid(rows, point)) Arrays.fill(exists, true);
                else for (int i = 2; i < rows.size(); i++)
                    if (!exists[i] && CountSoftOptimumTest.valid(rows.subList(0, i), point) &&
                            CountSoftOptimumTest.valid(rows.subList(i + 1, rows.size()), point)) exists[i] = true;
            }
            var full = check(rows, low, high, exists[0], budget());
            if (full == null) continue;
            for (int i = 2; i < rows.size(); i++) {
                var without = new ArrayList<>(rows);
                without.remove(i);
                check(without, low, high, exists[i], budget());
                if (exists[i] && HistoricalCountAssertions.replay(without, low, high, full, 1_000_000) ==
                        CountProof.Verdict.VERIFIED) throw new AssertionError("out-of-scope contradiction");
            }
        }
        var q = ONE.shiftLeft(120);
        var open = List.of(floor(0, q.add(ONE)), new Constraint(Map.of(0, ONE), q), floor(0, q));
        for (int omit : new int[] {-1, 0, 1, 2}) {
            var trial = new ArrayList<>(open);
            if (omit >= 0) trial.remove(omit);
            check(trial, new BigInteger[]{q}, new BigInteger[]{null}, omit == 0 || omit == 1, budget());
        }
    }

    private static void pairs() {
        // Each hard row x+y <= 1 creates one disjoint conflict between
        // the two unit requirements. The eight extra upper bounds are free.
        for (int count : new int[]{1, 4, 8, 12, 16, 24}) for (int extra : new int[]{0, 8}) {
            var costs = fill(2 * count + extra, ONE);
            var edges = new ArrayList<BitSet>();
            for (int i = 0; i < count; i++) {
                edges.add(bits(i * 2, i * 2 + 1));
                costs[i * 2] = costs[i * 2 + 1] = ONE.shiftLeft(100);
            }
            cover(edges, costs, valueOf(count).shiftLeft(100), budget(), true);
        }
    }

    private static void boundaries() {
        var costs = fill(64, ONE.shiftLeft(140));
        var edges = List.of(bits(63), bits(0, 62), bits(1, 2), bits(0, 62, 63));
        var optimum = valueOf(3).shiftLeft(140);
        cover(edges, costs, optimum, budget(), true);
        for (long bytes : new long[] {1, 4096, 16384, 65536, 131072})
            cover(edges, costs, optimum, new PlanningBudget(0, WORK, bytes, () -> false, System::nanoTime), false);
        var rows = new ArrayList<Constraint>();
        rows.add(new Constraint(Map.of(0, ONE, 1, ONE), ONE));
        rows.add(floor(0, ONE));
        rows.add(floor(1, ONE));
        for (int i = 0; i < 8; i++) rows.add(new Constraint(Map.of(0, ONE), TWO));
        for (int i = 1; i < 1200; i++) for (boolean cover : List.of(false, true)) {
            int[] remaining = {i};
            var b = new PlanningBudget(0, WORK, ROOM, () -> --remaining[0] <= 0, System::nanoTime);
            try {
                if (cover) cover(edges, costs, optimum, b, true);
                else check(rows, fill(2, ZERO), fill(2, ONE), false, b);
            } catch (CancellationException cancelled) {
                if (remaining[0] > 0) throw cancelled;
            }
        }
    }

    public static void main(String[] args) {
        var random = new Random(928614);
        hitting(random);
        redundant(random);
        shiftedScopes();
        pairs();
        boundaries();
        System.out.println("Weighted covers=3000 assignments=" + assignments + " limited=" + interruptions +
                " replayed contradictions=" + proofs + " disjoint pairs=12");
    }
}
