// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Independent arithmetic on signed root domains, with complete finite witness and proof controls. */
public final class CountLcgFiniteTest {
    private static final BigInteger MIN = BigInteger.valueOf(Long.MIN_VALUE), MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static int boundaries, models, resumptions;

    public static void main(String[] args) {
        boundaries();
        openEndpoints();
        trajectories();
        sparseAlternatives();
        require(resumptions > 0, "No live turn handoff");
        System.out.println("Finite LCG: " + boundaries + " exact row boundaries, " + models +
                " independently enumerated trajectories, " + resumptions + " resumptions");
    }

    private static void boundaries() {
        BigInteger[][] boxes = {
                {BigInteger.valueOf(-7), BigInteger.valueOf(9)}, {MIN, MIN.add(BigInteger.valueOf(5))},
                {MAX.subtract(BigInteger.valueOf(5)), MAX}, {MIN, BigInteger.ONE.negate()},
                {BigInteger.ONE.negate(), MAX.subtract(BigInteger.ONE)}, {MIN, BigInteger.ZERO},
                {MAX, MAX.add(BigInteger.TWO)}, {BigInteger.ONE.shiftLeft(130).negate(), BigInteger.ZERO},
                {BigInteger.TWO, BigInteger.TWO}, {MIN, MAX},
                {MIN, MIN.add(BigInteger.valueOf(64))}, {BigInteger.ZERO, BigInteger.ONE}
        };
        BigInteger[] coefficients = {BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE.negate(), BigInteger.TWO,
                BigInteger.TWO.negate(), MAX, MAX.negate(), MIN, MAX.add(BigInteger.ONE), BigInteger.ONE.shiftLeft(129),
                BigInteger.ONE.shiftLeft(129).negate()};
        BigInteger[] residuals = {BigInteger.ZERO, BigInteger.ONE, BigInteger.TWO, MAX.subtract(BigInteger.ONE),
                MAX, MAX.add(BigInteger.ONE), BigInteger.ONE.shiftLeft(131),
                // For |a| = 2^129 and width 64, one unit below the
                // boundary still tightens. MIN..MAX uses an unsigned width.
                BigInteger.ONE.shiftLeft(135).subtract(BigInteger.ONE), BigInteger.ONE.shiftLeft(135),
                BigInteger.ONE.shiftLeft(193)};
        for (int box = 0; box < boxes.length; box++) for (BigInteger a : coefficients) for (BigInteger residual : residuals) {
            var low = new BigInteger[3];
            var high = new BigInteger[3];
            var terms = new LinkedHashMap<Integer, BigInteger>();
            BigInteger minimum = BigInteger.ZERO;
            for (int i = 0; i < 3; i++) {
                low[i] = boxes[(box + i) % boxes.length][0];
                high[i] = boxes[(box + i) % boxes.length][1];
                BigInteger coefficient = i == 0 ? a : i == 1 ? a.negate() : BigInteger.valueOf(3);
                terms.put(i, coefficient);
                minimum = minimum.add(coefficient.multiply(coefficient.signum() >= 0 ? low[i] : high[i]));
            }
            var row = new ExactLinearProgram.Constraint(terms, minimum.add(residual));
            BigInteger[] expectedLow = low.clone(), expectedHigh = high.clone();
            for (var term : terms.entrySet()) {
                int i = term.getKey();
                if (term.getValue().signum() > 0)
                    expectedHigh[i] = expectedHigh[i].min(low[i].add(residual.divide(term.getValue())));
                else if (term.getValue().signum() < 0)
                    expectedLow[i] = expectedLow[i].max(high[i].subtract(residual.divide(term.getValue().negate())));
            }
            checkBox(List.of(row), low, high, expectedLow, expectedHigh);
            boundaries++;
        }
    }

    // x starts without a ceiling. Its coefficient makes the minimum
    // finite anyway. Tighten x, then reuse both endpoints in the reverse
    // direction. Check the unsigned width MAX - MIN and the promotion of
    // MAX + 1 without using the solver's primitive arithmetic.
    private static void openEndpoints() {
        for (BigInteger start : List.of(MIN, MAX, BigInteger.ZERO, MAX.add(BigInteger.ONE)))
            for (BigInteger cost : List.of(BigInteger.ONE, BigInteger.TWO, MAX, MAX.add(BigInteger.ONE)))
                for (BigInteger slack : List.of(BigInteger.ZERO, BigInteger.ONE, MAX, MAX.add(BigInteger.ONE))) {
                    var low = new BigInteger[] {start, MIN, MIN};
                    var high = new BigInteger[] {null, MAX, MAX};
                    var price = new ExactLinearProgram.Constraint(
                            Map.of(0, cost, 1, BigInteger.ONE.negate(), 2, BigInteger.TWO),
                            start.multiply(cost).subtract(MAX).add(MIN.shiftLeft(1)).add(slack));
                    var reverse = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate()), start.negate());
                    var expectedLow = new BigInteger[] {start, MAX.subtract(slack), MIN};
            var expectedHigh = new BigInteger[] {start.add(slack.divide(cost)), MAX, MIN.add(slack.divide(BigInteger.TWO))};
            checkBox(List.of(price, reverse), low, high, expectedLow, expectedHigh);
            checkBox(List.of(reverse, price), low, high, expectedLow, expectedHigh);
        }
    }

    private static void checkBox(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                                 BigInteger[] expectedLow, BigInteger[] expectedHigh) {
        var budget = budget();
        try (var search = new CountLcg(rows, low, high, budget)) {
            while (!search.step()) {}
            var box = search.rootBox();
            require(Arrays.equals(box.lower(), expectedLow), "wrong root lower at " + boundaries);
            require(Arrays.equals(box.upper(), expectedHigh), "wrong root upper at " + boundaries);
            require(search.counts() != null && !search.infeasible(), "missing signed witness");
            HistoricalCountAssertions.verify(rows, low, high, search.counts());
        }
        require(budget.reservedBytes() == 0, "row reservation");
    }

    /** Independent pairs, with a satisfied prefix spanning many words.
     * An increase can invalidate the prefix. An unrelated offered point
     * must always be checked independently of the active search trail. */
    private static void sparseAlternatives() {
        for (int n : new int[]{63, 64, 65, 256}) {
            var low = new BigInteger[2 * n];
            var high = new BigInteger[2 * n];
            Arrays.fill(low, BigInteger.ZERO);
            Arrays.fill(high, BigInteger.ONE);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (var sign : List.of(BigInteger.ONE, BigInteger.ONE.negate())) {
                for (int i = 0; i < n; i++)
                    rows.add(new ExactLinearProgram.Constraint(Map.of(i, sign, i + n, sign), sign));
            }
            var budget = new PlanningBudget(0, 60_000, 64L << 20, () -> false, System::nanoTime);
            try (var search = new CountLcg(rows, low, high, budget)) {
                boolean offered = false;
                while (!search.step()) {
                    if (!offered && budget.searchWork() > n * 4L) {
                        require(!search.offerCandidate(high), "accepted two alternatives");
                        offered = true;
                    }
                }
                require(offered && search.counts() != null, "no pair assignment or proposal check");
                HistoricalCountAssertions.verify(rows, low, high, search.counts());
            }
            require(budget.reservedBytes() == 0, "pair reservation");
        }
    }

    private static void trajectories() {
        Random random = new Random(20261010);
        for (int test = 0; test < 256; test++) {
            int n = 8, width = 3;
            BigInteger offset = switch (test % 4) {
                case 1 -> MIN;
                case 2 -> MAX.subtract(BigInteger.TWO);
                case 3 -> BigInteger.valueOf(-5);
                default -> BigInteger.ZERO;
            };
            BigInteger[] low = new BigInteger[n], high = new BigInteger[n], planted = new BigInteger[n];
            Arrays.fill(low, offset);
            Arrays.fill(high, offset.add(BigInteger.TWO));
            for (int i = 0; i < n; i++) planted[i] = offset.add(BigInteger.valueOf(random.nextInt(width)));
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < 8; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                BigInteger rhs = BigInteger.ZERO;
                for (int i = 0; i < n; i++) {
                    BigInteger a = BigInteger.valueOf(random.nextInt(15) - 7);
                    if (a.signum() == 0) continue;
                    terms.put(i, a);
                    rhs = rhs.add(a.multiply(planted[i]));
                }
                rows.add(new ExactLinearProgram.Constraint(terms, rhs.add(BigInteger.valueOf(test % 2 == 0 ? 0 : random.nextInt(11) - 8))));
            }
            boolean possible = false;
            for (int code = 0; code < 6561; code++) {
                var point = low.clone();
                for (int i = 0, k = code; i < n; i++, k /= width) point[i] = point[i].add(BigInteger.valueOf(k % width));
                if (valid(rows, point)) possible = true;
            }
            for (boolean locks : new boolean[]{true, false}) {
                PlanningBudget left = budget(), right = budget();
                try (var exact = new CountLcg(rows, low, high, left, true);
                     var reference = new CountLcg(rows, low, high, right, true)) {
                    if (locks) {
                        exact.lockBranching();
                        reference.lockBranching();
                    }
                    resumptions += CountFrontierChecks.finish(left, 17, exact::step);
                    while (!reference.step()) {}
                    // A numerical hint can arrive in different branches after
                    // a yield. Either exact conclusion must replay on its own.
                    for (var solver : List.of(exact, reference)) {
                        var point = HistoricalCountAssertions.retained(rows, low, high, solver);
                        require((point != null) == possible && solver.infeasible() != possible, "finite oracle");
                        require(HistoricalCountAssertions.replay(rows, low, high, solver.certificate(), 2_000_000)
                                == CountProof.Verdict.VERIFIED, "proof replay");
                    }
                    if (locks) {
                        require(left.searchWork() == right.searchWork(), "resumption changed charged work");
                        require(Arrays.equals(exact.counts(), reference.counts()), "resumption changed witness");
                    }
                }
                require(left.reservedBytes() == 0 && right.reservedBytes() == 0, "trajectory reservation");
            }
            models++;
        }
    }

    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            BigInteger sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 20000000, 64L << 20, () -> false, System::nanoTime); }
    private static void require(boolean condition, String detail) { if (!condition) throw new AssertionError(detail); }
}
