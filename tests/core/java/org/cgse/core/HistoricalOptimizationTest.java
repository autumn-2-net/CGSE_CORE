// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CountSoftOptimumTest.score;
import static org.cgse.core.CountSoftOptimumTest.valid;
import org.cgse.core.CountSoftOptimumTest.Penalty;
import org.cgse.core.ExactLinearProgram.Constraint;

/** Replay the MechanismsOracle and OptimizationOracle streams in their original draw order. */
public final class HistoricalOptimizationTest {
    private static int hermite, priceCuts, hall, hardFailures, optima, reconstructed;

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 20_000_000, 256L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static void verifyJournal(CountProof.Journal journal) {
        for (var p : journal.entries())
            check(CountProof.verify(p, 2_000_000) == CountProof.Verdict.VERIFIED, "certificate");
        for (var p : journal.derivations())
            check(CountProof.verify(p, 2_000_000) == CountProof.Verdict.VERIFIED, "derivation");
        for (var p : journal.rounding())
            check(CountProof.verify(p, 2_000_000) == CountProof.Verdict.VERIFIED, "rounding");
        for (var p : journal.divisibility())
            check(CountProof.verify(p, 2_000_000) == CountProof.Verdict.VERIFIED, "divisibility");
        for (var p : journal.cliques())
            check(CountProof.verify(p, 2_000_000) == CountProof.Verdict.VERIFIED, "clique");
    }

    private static BigInteger[] fill(int n, BigInteger value) {
        var x = new BigInteger[n];
        Arrays.fill(x, value);
        return x;
    }

    private static BigInteger[] decode(int n, int width, int code) {
        var x = new BigInteger[n];
        for (int j = 0; j < n; j++, code /= width) x[j] = valueOf(code % width);
        return x;
    }

    private static List<BigInteger[]> solutions(int n, int width, List<Constraint> rows) {
        int size = 1;
        for (int i = 0; i < n; i++) size = Math.multiplyExact(size, width);
        var points = new ArrayList<BigInteger[]>();
        for (int i = 0; i < size; i++) {
            var x = decode(n, width, i);
            if (valid(rows, x)) points.add(x);
        }
        return points;
    }

    private static Constraint row(Random random, int n, int radius, int width, int shift) {
        var terms = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) {
            int c = random.nextInt(2 * radius + 1) - radius;
            if (c != 0) terms.put(i, valueOf(c));
        }
        return new Constraint(terms, valueOf(random.nextInt(width) - shift));
    }

    private static void cuts(List<Constraint> cuts, List<BigInteger[]> points) {
        for (var x : points) check(valid(cuts, x), "excluded an enumerated solution");
    }

    private static void equations(Random random) {
        for (int t = 0; t < 1000; t++) {
            int n = 2 + random.nextInt(4);
            var rows = new ArrayList<Constraint>();
            var point = decode(n, 3, random.nextInt((int) Math.pow(3, n)));
            for (int r = 0; r < 2 + random.nextInt(4); r++) {
                var terms = new TreeMap<Integer, BigInteger>();
                var reverse = new TreeMap<Integer, BigInteger>();
                BigInteger rhs = t % 3 == 0 ? ONE : ZERO;
                for (int j = 0; j < n; j++) {
                    var c = valueOf(random.nextInt(9) - 4);
                    if (c.signum() == 0) continue;
                    terms.put(j, c);
                    reverse.put(j, c.negate());
                    rhs = rhs.add(c.multiply(point[j]));
                }
                rows.add(new Constraint(terms, rhs));
                rows.add(new Constraint(reverse, rhs.negate()));
            }
            var b = budget();
            var journal = new CountProof.Journal(32L << 20);
            b.proofJournal(journal);
            try (var search = new CountHermite(rows, n, b)) {
                while (!search.step()) {}
                hermite += search.cuts().size();
                cuts(search.cuts(), solutions(n, 4, rows));
            }
            verifyJournal(journal);
            check(b.reservedBytes() == 0, "equation workspace");
        }
    }

    private static void prices(Random random) {
        for (int t = 0; t < 1000; t++) {
            int n = 2 + random.nextInt(4);
            int shift = t % 19 == 0 ? 100 : 0;
            var cost = new TreeMap<Integer, BigInteger>();
            for (int j = 0; j < n; j++) cost.put(j, valueOf(random.nextInt(13) - 3).shiftLeft(shift));
            var rows = new ArrayList<Constraint>();
            for (int i = 0; i < 3; i++) rows.add(row(random, n, 4, 13, 4));
            // The price ceiling is an assumption. Cuts need only hold with
            // this ceiling and must never be transferred to the wider box.
            rows.add(new Constraint(cost, valueOf(random.nextInt(20) - 5).shiftLeft(shift)));
            var viable = solutions(n, 4, rows);
            var b = budget();
            var journal = new CountProof.Journal(32L << 20);
            b.proofJournal(journal);
            try (var search = new CountObbt(rows, fill(n, ZERO), fill(n, valueOf(3)), null, b)) {
                while (!search.step()) {}
                priceCuts += search.cuts().size();
                check(!search.infeasible() || viable.isEmpty(), "incorrect price rejection");
                cuts(search.cuts(), viable);
            }
            verifyJournal(journal);
            check(b.reservedBytes() == 0, "price workspace");
        }
    }

    private static void binary(Random random) {
        for (int t = 0; t < 1500; t++) {
            int n = 2 + random.nextInt(7);
            var rows = new ArrayList<Constraint>();
            for (int r = 0; r < 4 + random.nextInt(12); r++) rows.add(row(random, n, 15, 21, 5));
            boolean sat = !solutions(n, 2, rows).isEmpty();
            var b = budget();
            var journal = new CountProof.Journal(32L << 20);
            b.proofJournal(journal);
            var low = fill(n, ZERO);
            var high = fill(n, ONE);
            try (var search = new CountCdcl(rows, low, high, b, CountCdcl.Branching.LEARNING_RATE)) {
                while (!search.step()) {}
                var point = HistoricalCountAssertions.result(rows, low, high, search.counts(), search.infeasible());
                check((point != null) == sat && sat != search.infeasible(), "binary verdict");
            }
            verifyJournal(journal);
            check(b.reservedBytes() == 0, "binary workspace");
        }
    }

    private static void weighted(Random random, boolean mechanisms) {
        int cases = mechanisms ? 500 : 2000;
        for (int t = 0; t < cases; t++) {
            int n = 2 + random.nextInt(mechanisms ? 3 : 4);
            var hard = new ArrayList<Constraint>();
            var soft = new ArrayList<Penalty>();
            // The source stream draws a fresh stopping condition per row.
            for (int r = 0; r < (mechanisms ? 8 + random.nextInt(4) : 3 + random.nextInt(7)); r++) {
                var c = row(random, n, 3, 7, 2);
                if (r < 2) hard.add(c);
                else {
                    var weight = valueOf(1 + random.nextInt(mechanisms ? 9 : 7));
                    soft.add(new Penalty(c, weight.shiftLeft(t % (mechanisms ? 17 : 19) == 0 ? 90 : 0)));
                }
            }
            BigInteger best = null;
            for (var x : solutions(n, 3, hard)) {
                var cost = score(soft, x);
                if (best == null || cost.compareTo(best) < 0) best = cost;
            }
            CountSoftOptimumTest.verify(hard, soft, fill(n, ZERO), fill(n, TWO), best);
            if (best == null) hardFailures++;
            else optima++;
        }
    }

    private static void assignments(Random random) {
        for (int t = 0; t < 600; t++) {
            int groups = 2 + random.nextInt(3), resources = 2 + random.nextInt(4);
            var rows = new ArrayList<Constraint>();
            var capacities = new ArrayList<Map<Integer, BigInteger>>();
            for (int i = 0; i < resources; i++) capacities.add(new TreeMap<>());
            int n = 0;
            for (int j = 0; j < groups; j++) {
                var pos = new TreeMap<Integer, BigInteger>();
                var neg = new TreeMap<Integer, BigInteger>();
                for (var resource : capacities) if (random.nextBoolean()) {
                    pos.put(n, ONE);
                    neg.put(n, ONE.negate());
                    resource.put(n++, ONE);
                }
                rows.add(new Constraint(pos, ONE));
                rows.add(new Constraint(neg, ONE.negate()));
            }
            if (n > 15) {
                t--;
                continue;
            }
            for (var resource : capacities) rows.add(new Constraint(resource, ONE));
            var b = budget();
            var journal = new CountProof.Journal(32L << 20);
            b.proofJournal(journal);
            try (var search = new CountHall(rows, fill(n, ZERO), fill(n, ONE), b)) {
                while (!search.step()) {}
                hall += search.cuts().size();
                cuts(search.cuts(), solutions(n, 2, rows));
            }
            verifyJournal(journal);
            check(b.reservedBytes() == 0, "assignment workspace");
        }
    }

    private static BigInteger scaled(ExactRational q, BigInteger denominator) {
        check(q.signum() >= 0, "negative LP multiplier or point");
        return q.numerator().multiply(denominator.divide(q.denominator()));
    }

    // Use ordinary integer cross-products to check both sides of the LP.
    private static void verifyOptimum(List<Constraint> rows, BigInteger[] costs, ExactRevisedProgram result,
                                      ExactLinearProgram reference) {
        var point = result.point();
        var prices = result.optimumDual();
        var scale = ONE;
        for (var x : point) scale = scale.multiply(x.denominator());
        for (var y : prices) scale = scale.multiply(y.denominator());
        for (var x : reference.point()) scale = scale.multiply(x.denominator());
        var cover = fill(costs.length, ZERO);
        BigInteger bound = ZERO, value = ZERO, expected = ZERO;
        for (int j = 0; j < rows.size(); j++) {
            var row = rows.get(j);
            var y = scaled(prices[j], scale);
            BigInteger sum = ZERO;
            for (var term : row.terms().entrySet()) {
                int i = term.getKey();
                sum = sum.add(term.getValue().multiply(scaled(point[i], scale)));
                cover[i] = cover[i].add(term.getValue().multiply(y));
            }
            check(sum.compareTo(scale.multiply(row.upper())) <= 0, "primal row");
            bound = bound.add(y.multiply(row.upper()));
        }
        for (int i = 0; i < costs.length; i++) {
            check(cover[i].compareTo(scale.multiply(costs[i])) >= 0, "dual row");
            value = value.add(costs[i].multiply(scaled(point[i], scale)));
            expected = expected.add(costs[i].multiply(scaled(reference.point()[i], scale)));
        }
        check(value.equals(bound) && value.equals(expected), "exact objective");
    }

    private static void proposals(Random random) {
        for (int t = 0; t < 2000; t++) {
            int n = 2 + random.nextInt(5);
            var rows = new ArrayList<Constraint>();
            var costs = new BigInteger[n];
            for (int j = 0; j < n; j++) {
                rows.add(new Constraint(Map.of(j, ONE), valueOf(6)));
                costs[j] = valueOf(random.nextInt(9) - 4);
            }
            for (int i = 0; i < 4; i++) rows.add(row(random, n, 4, 15, 5));
            var b = budget();
            try (var proposal = new CountNumericRelaxation.Projection(b, false)) {
                var hint = proposal.solveDense(rows, costs);
                var basis = hint == null || hint.phaseOneInfeasible() ? null : proposal.basis();
                if (basis == null) continue;
                try (var exact = new ExactRevisedProgram(n, rows, costs, b);
                     var reference = new ExactLinearProgram(n, rows, costs, b)) {
                    if (!exact.reconstruct(basis)) continue;
                    while (!exact.step()) {}
                    while (!reference.step()) {}
                    check(exact.result() == reference.result(), "proposal verdict");
                    if (exact.result() == ExactLinearProgram.Result.OPTIMAL) {
                        verifyOptimum(rows, costs, exact, reference);
                        reconstructed++;
                    }
                }
            } finally {
                check(b.reservedBytes() == 0, "proposal workspace");
            }
        }
    }

    public static void main(String[] args) {
        var mechanisms = new Random(192819);
        equations(mechanisms);
        prices(mechanisms);
        binary(mechanisms);
        weighted(mechanisms, true);
        assignments(mechanisms);
        var optimization = new Random(928155);
        weighted(optimization, false);
        proposals(optimization);
        check(hermite > 0 && priceCuts > 0 && hall > 0 && optima > 0 && hardFailures > 0 && reconstructed > 0,
                "missing coverage");
        System.out.println("Cuts: Hermite=" + hermite + " price=" + priceCuts + " Hall=" + hall +
                " weighted optima=" + optima + " infeasible=" + hardFailures + " exact reconstructions=" + reconstructed);
    }
}
