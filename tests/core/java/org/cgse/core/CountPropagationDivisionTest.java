// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Original boxes and one-sided integer bounds through propagation and both demand owners. */
public final class CountPropagationDivisionTest {
    private static int checks;
    private static int projected, allocated;

    public static void main(String[] args) {
        var random = new Random(20261027);
        for (int quantityBits : new int[]{0, 65, 511}) for (int coefficientBits : new int[]{0, 17, 127, 500}) {
            for (int sample = 0; sample < 40; sample++) {
                var low = new BigInteger[3]; var high = new BigInteger[3];
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < 3; i++) {
                    low[i] = BigInteger.ONE.shiftLeft(quantityBits).add(BigInteger.valueOf(random.nextInt(4)));
                    high[i] = low[i].add(BigInteger.valueOf(random.nextInt(4)));
                    var coefficient = BigInteger.ONE.shiftLeft(coefficientBits).add(BigInteger.valueOf(random.nextInt(7)));
                    if (random.nextBoolean()) coefficient = coefficient.negate();
                    if ((sample + i) % 11 == 0) coefficient = BigInteger.ZERO;
                    terms.put(i, coefficient);
                }
                BigInteger upper = BigInteger.valueOf(sample % 3 - 1);
                for (int i = 0; i < low.length; i++) {
                    var chosen = sample % 4 == 0 ? low[i] : sample % 4 == 1 ? high[i] :
                            low[i].add(high[i].subtract(low[i]).divide(BigInteger.TWO));
                    upper = upper.add(terms.get(i).multiply(chosen));
                }
                var row = new ExactLinearProgram.Constraint(terms, upper);
                BigInteger[][] oracle = enumerate(row, low, high);
                inspect(row, low, high, oracle);
            }
        }
        infiniteBounds();
        limits();
        check(projected > 0 && allocated > 0, "Missing demand-owner coverage");
        System.out.println("Box arithmetic checks=" + checks + ", projected=" + projected + ", allocated=" + allocated);
    }

    private static BigInteger[][] enumerate(ExactLinearProgram.Constraint row, BigInteger[] low, BigInteger[] high) {
        var result = new BigInteger[][]{new BigInteger[low.length], new BigInteger[low.length]};
        visit(row, low, high, new BigInteger[low.length], 0, result);
        return result[0][0] == null ? null : result;
    }

    private static void visit(ExactLinearProgram.Constraint row, BigInteger[] low, BigInteger[] high,
                              BigInteger[] point, int coordinate, BigInteger[][] result) {
        if (coordinate != point.length) {
            for (var value = low[coordinate]; value.compareTo(high[coordinate]) <= 0; value = value.add(BigInteger.ONE)) {
                point[coordinate] = value;
                visit(row, low, high, point, coordinate + 1, result);
            }
            return;
        }
        var sum = BigInteger.ZERO;
        for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
        if (sum.compareTo(row.upper()) > 0) return;
        for (int i = 0; i < point.length; i++) {
            result[0][i] = result[0][i] == null ? point[i] : result[0][i].min(point[i]);
            result[1][i] = result[1][i] == null ? point[i] : result[1][i].max(point[i]);
        }
    }

    private static void infiniteBounds() {
        for (int bits : new int[]{0, 65, 500}) for (int coefficientBits : new int[]{0, 17, 500}) {
            var low = BigInteger.ONE.shiftLeft(bits).add(BigInteger.valueOf(3));
            var coefficient = BigInteger.ONE.shiftLeft(coefficientBits).add(BigInteger.valueOf(7));
            for (int delta : new int[]{-1, 0, 1, 3}) for (boolean negative : new boolean[]{false, true}) {
                var bound = low.add(BigInteger.valueOf(delta));
                var signed = negative ? coefficient.negate() : coefficient;
                // Offsets cover the last integer on both sides of an exact quotient.
                for (BigInteger offset : List.of(BigInteger.ZERO, BigInteger.ONE, coefficient.subtract(BigInteger.ONE))) {
                    var row = new ExactLinearProgram.Constraint(Map.of(0, signed), signed.multiply(bound).add(offset));
                    var oracle = !negative && bound.compareTo(low) < 0 ? null :
                            new BigInteger[][]{{negative ? low.max(bound) : low}, {negative ? null : bound}};
                    inspect(row, new BigInteger[]{low}, new BigInteger[]{null}, oracle);
                }
            }
        }
    }

    private static void limits() {
        var row = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.valueOf(7), 1, BigInteger.valueOf(-13),
                2, BigInteger.valueOf(3)), BigInteger.valueOf(-4));
        var low = new BigInteger[]{BigInteger.TWO, BigInteger.TWO, BigInteger.TWO};
        var high = new BigInteger[]{BigInteger.valueOf(5), BigInteger.valueOf(5), BigInteger.valueOf(5)};
        for (boolean projection : new boolean[]{false, true}) {
            for (int work : new int[]{0, 1, 2, 5, 10, 20}) {
                try {
                    propose(projection, row, low, high, work, false);
                    check(work > 0, "Work refusal was swallowed");
                } catch (PlanningBudget.Exhausted stopped) {
                    check(stopped.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "Unexpected resource failure");
                }
            }
            try {
                propose(projection, row, low, high, -1, true);
                throw new AssertionError("Cancellation was swallowed");
            } catch (java.util.concurrent.CancellationException expected) { /* required */ }
            // A proposal may decline the wide product but cannot wrap it.
            var huge = BigInteger.ONE.shiftLeft(1023);
            var wide = new ExactLinearProgram.Constraint(Map.of(0, huge, 1, BigInteger.ONE.negate()), BigInteger.ZERO);
            var answer = propose(projection, wide, new BigInteger[]{huge, BigInteger.ZERO},
                    new BigInteger[]{huge, null}, -1, false);
            check(answer == null || answer[1].compareTo(huge.multiply(huge)) >= 0, "Wrapped product");
        }
    }

    private static void inspect(ExactLinearProgram.Constraint row, BigInteger[] low,
                                BigInteger[] high, BigInteger[][] oracle) {
        var budget = new PlanningBudget(0, 8_000_000, 16L << 20, () -> false, System::nanoTime);
        try (var bounds = CountBounds.propagateInto(low.clone(), high.clone(), List.of(row), budget)) {
            while (!bounds.step()) {}
            check(!bounds.declined() && bounds.blocked() == (oracle == null), "Wrong single-row feasibility");
            if (oracle != null) {
                check(Arrays.equals(bounds.lowerBounds(), oracle[0]), "Wrong lower endpoint");
                check(Arrays.equals(bounds.upperBounds(), oracle[1]), "Wrong upper endpoint");
            }
        }
        check(budget.reservedBytes() == 0, "Bound propagation leaked storage");
        for (boolean projection : new boolean[]{false, true}) {
            var value = propose(projection, row, low, high, -1, false);
            // Direct allocation is complete for these single inequalities.
            // A numerical projection may miss a wide, coupled integer box.
            if (oracle != null && (!projection || low.length == 1 ||
                    Arrays.stream(high).allMatch(x -> x != null && x.bitLength() <= 63)))
                check(value != null, "Missed simple supported demand");
            if (value != null) {
                check(oracle != null, "Candidate in empty box");
                HistoricalCountAssertions.verify(List.of(row), low, high, value);
                if (projection) projected++;
                else allocated++;
            }
        }
    }

    private static BigInteger[] propose(boolean projection, ExactLinearProgram.Constraint row, BigInteger[] low,
                                        BigInteger[] high, int workLeft, boolean cancel) {
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 8_000_000, 16L << 20, stop::get, System::nanoTime);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < low.length; i++) {
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE.negate()), low[i].negate()));
            if (high[i] != null) rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), high[i]));
        }
        rows.add(row);
        var suppliers = rows.stream().map(r -> r.terms().entrySet().stream()
                .filter(e -> e.getValue().signum() < 0).mapToInt(Map.Entry::getKey).toArray()).toList();
        try (var lp = projection ? new CountDemandProjection(low.length, rows, budget) : null;
             var allocation = projection ? null : new CountDemandAllocation(low.length, rows, suppliers, budget)) {
            if (workLeft >= 0) budget.charge(budget.remainingWork() - workLeft);
            stop.set(cancel);
            if (projection) {
                while (!lp.step()) {}
                return lp.result();
            }
            while (!allocation.step()) {}
            return allocation.result();
        } finally {
            check(budget.reservedBytes() == 0, "Demand propagation leaked storage");
        }
    }

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }
}
