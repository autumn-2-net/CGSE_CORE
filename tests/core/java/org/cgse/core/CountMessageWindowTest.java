// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Independent tuples and untruncated dense sums check target-window messages. */
public final class CountMessageWindowTest {
    private static long tupleChecks, messageChecks, laterSweeps, nonuniformCavities, zeroWidthTerms;
    private static int checks;

    private record Factor(int[] ids, int[] coefficients, int rhs) {}

    private static void check(boolean condition, String detail) { checks++; if (!condition) throw new AssertionError(detail); }

    private static void normalize(double[] values) {
        double sum = 0; for (double v : values) sum += v;
        if (sum == 0 || !Double.isFinite(sum)) { Arrays.fill(values, 1.0 / values.length); return; }
        for (int i = 0; i < values.length; i++) values[i] /= sum;
    }

    /** Full polynomial convolution, with no target windows or clipped reads. */
    private static double[][] dense(Factor f, int[] widths, int[] masks, double[][] incoming) {
        int n = f.ids.length; int[] spans = new int[n + 1];
        double[][] prefix = new double[n + 1][];
        prefix[0] = new double[]{1};
        for (int k = 0; k < n; k++) {
            int i = f.ids[k], a = Math.abs(f.coefficients[k]);
            spans[k + 1] = spans[k] + a * widths[i];
            prefix[k + 1] = new double[spans[k + 1] + 1];
            for (int v = 0; v <= widths[i]; v++) if ((masks[i] & (1 << v)) != 0) {
                int shift = a * (f.coefficients[k] > 0 ? v : widths[i] - v);
                for (int s = 0; s < prefix[k].length; s++) prefix[k + 1][s + shift] += prefix[k][s] * incoming[k][v];
            }
        }
        double[][] result = new double[n][]; double[] adjoint = new double[spans[n] + 1]; adjoint[f.rhs] = 1;
        for (int k = n - 1; k >= 0; k--) {
            int i = f.ids[k]; double[] next = new double[spans[k] + 1]; result[k] = new double[widths[i] + 1];
            for (int v = 0; v <= widths[i]; v++) if ((masks[i] & (1 << v)) != 0) {
                int shift = Math.abs(f.coefficients[k]) * (f.coefficients[k] > 0 ? v : widths[i] - v);
                for (int s = 0; s < next.length; s++) {
                    result[k][v] += prefix[k][s] * adjoint[s + shift]; next[s] += incoming[k][v] * adjoint[s + shift];
                }
            }
            normalize(result[k]);
            adjoint = next;
        }
        return result;
    }

    /** Enumerates all currently allowed tuples; unrelated to polynomial DP. */
    private static void tuples(Factor f, int[] widths, int[] masks, double[][] incoming,
                               int at, int sum, int[] values, double[][] counts) {
        if (at == f.ids.length) {
            tupleChecks++;
            if (sum == f.rhs) for (int k = 0; k < values.length; k++) {
                // A factor-to-variable message excludes that variable's own
                // cavity weight. Explicit products also handle zero weights.
                double weight = 1;
                for (int other = 0; other < values.length; other++)
                    if (other != k) weight *= incoming[other][values[other]];
                counts[k][values[k]] += weight;
            }
            return;
        }
        int i = f.ids[at];
        for (int v = 0; v <= widths[i]; v++) if ((masks[i] & (1 << v)) != 0) {
            values[at] = v;
            tuples(f, widths, masks, incoming, at + 1, sum + Math.abs(f.coefficients[at]) *
                    (f.coefficients[at] > 0 ? v : widths[i] - v), values, counts);
        }
    }

    private static void run(int seed, boolean logarithmic) {
        Random random = new Random(135790L + seed); int n = 2 + seed % 9;
        BigInteger[] low = new BigInteger[n], high = new BigInteger[n], planted = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            low[i] = BigInteger.valueOf(random.nextInt(7) - 3);
            if (seed % 11 == 0) low[i] = low[i].add(BigInteger.ONE.shiftLeft(180).multiply(BigInteger.valueOf(i % 2 == 0 ? 1 : -1)));
            int width = i == seed % n ? 15 : seed % 3 == 0 && i == (seed + 1) % n ? 0 : 1;
            high[i] = low[i].add(BigInteger.valueOf(width));
            int value = seed % 5 == 0 ? 0 : seed % 5 == 1 ? width : random.nextInt(width + 1);
            planted[i] = low[i].add(BigInteger.valueOf(value));
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        BigInteger scale = seed % 7 == 0 ? BigInteger.ONE.shiftLeft(160).add(BigInteger.ONE) : BigInteger.ONE;
        for (int r = 0; r < 1 + seed % 2; r++) {
            var coefficients = new LinkedHashMap<Integer, BigInteger>(); BigInteger rhs = BigInteger.ZERO;
            for (int i = 0; i < n; i++) {
                BigInteger a = scale.multiply(BigInteger.valueOf((2 + random.nextInt(12)) * (random.nextBoolean() ? 1 : -1)));
                coefficients.put(i, a); rhs = rhs.add(a.multiply(planted[i]));
            }
            rows.add(new ExactLinearProgram.Constraint(coefficients, rhs));
            var reverse = new LinkedHashMap<Integer, BigInteger>(); coefficients.forEach((i, a) -> reverse.put(i, a.negate()));
            rows.add(new ExactLinearProgram.Constraint(reverse, rhs.negate()));
        }
        long tables = logarithmic ? 0 : CountMessageSearchTest.firstFit(rows, low, high);
        var budget = new PlanningBudget(0, 60_000_000, logarithmic ? 64L << 20 : tables, () -> false, System::nanoTime);
        try (var search = CountMessageSearch.create(rows, low, high, budget)) {
            check(search != null, "Missing finite equality candidate");
            CountFrontierChecks.finish(budget, 128, search::step);
            var candidate = search.counts();
            if (candidate == null) {
                // The minimum account fits the tables and no DFS frame.
                check(!logarithmic && search.progress() >= 3 && budget.peakBytes() == tables,
                        "Missing original candidate without table pressure: " + seed);
            } else {
                for (int i = 0; i < n; i++) check(candidate[i].compareTo(low[i]) >= 0 &&
                        candidate[i].compareTo(high[i]) <= 0, "Count outside original box");
                for (var row : rows) {
                    BigInteger sum = BigInteger.ZERO;
                    for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(candidate[term.getKey()]));
                    check(sum.compareTo(row.upper()) <= 0, "Message witness failed original rows");
                }
            }
        }
        check(budget.reservedBytes() == 0, "Message search workspace leaked");

        // Build the same equalities independently in nonnegative sum
        // coordinates. Exercise all three sweeps even if the owner already
        // found a candidate before the first sweep ended.
        var local = new PlanningBudget(0, 60_000_000, 64L << 20, () -> false, System::nanoTime);
        int[] widths = new int[n], masks = new int[n];
        double[][] logs = new double[n][];
        int maxValues = 0, maxTarget = 0;
        for (int i = 0; i < n; i++) {
            widths[i] = high[i].subtract(low[i]).intValueExact();
            logs[i] = new double[widths[i] + 1];
            masks[i] = (1 << logs[i].length) - 1;
            maxValues = Math.max(maxValues, logs[i].length);
        }
        var factors = new CountMessageSearch.Factor[rows.size() / 2];
        for (int r = 0; r < factors.length; r++) {
            var row = rows.get(2 * r);
            var residual = row.upper();
            int[] ids = new int[n], coefficients = new int[n];
            int span = 0;
            for (int i = 0; i < n; i++) {
                ids[i] = i;
                var coefficient = row.terms().get(i);
                coefficients[i] = coefficient.divide(scale).intValueExact();
                span += Math.abs(coefficients[i]) * widths[i];
                residual = residual.subtract(coefficient.multiply(coefficient.signum() > 0 ? low[i] : high[i]));
            }
            int rhs = residual.divide(scale).intValueExact();
            factors[r] = new CountMessageSearch.Factor(rhs, rhs, span, ids, coefficients, widths, local);
            maxTarget = Math.max(maxTarget, rhs);
        }
        int[] spans = new int[n + 1];
        Arrays.fill(spans, maxTarget + 1);
        int[] sizes = new int[n];
        for (var factor : factors) for (int i = 0; i < factor.ids.length; i++)
            sizes[i] = Math.max(sizes[i], widths[factor.ids[i]] + 1);
        var pass = new CountMessagePass(widths, spans, sizes, maxValues, local);
        var damping = logarithmic ? CountMessagePass.Damping.LOGARITHMIC : CountMessagePass.Damping.PROBABILITY;
        var scratch = new long[1 + (maxTarget >>> 6)];
        try {
            boolean changed;
            do {
                changed = false;
                for (var f : factors) {
                    int result = f.paths.filter(masks, scratch, local);
                    check(result >= 0, "Planted support removed");
                    changed |= result > 0;
                }
            } while (changed);
            if (logarithmic) for (var f : factors) f.paths.cache(local);
            for (int sweep = 0; sweep < 3; sweep++) {
                if (sweep > 0) laterSweeps++;
                for (var log : logs) Arrays.fill(log, 0);
                for (var f : factors) pass.collect(f, logs, logarithmic);
                for (int r = 0; r < factors.length; r++) {
                    var f = factors[r];
                    var factor = new Factor(f.ids, f.coefficient, f.rhs);
                    double[][] actual = logarithmic ? f.logMessages : f.messages;
                    double[][] previous = Arrays.stream(actual).map(double[]::clone).toArray(double[][]::new);
                    double[][] cavities = new double[n][], normalized = new double[n][];
                    do {
                        int k = pass.step(f, masks, logs, 0, damping);
                        if (k < 0) continue;
                        int length = widths[f.ids[k]] + 1;
                        cavities[k] = Arrays.copyOf(pass.incoming[k], length);
                        normalized[k] = Arrays.copyOf(pass.message, length);
                    } while (!pass.idle());
                    for (int k = 0; k < factor.ids.length; k++) {
                        double[] cavity = cavities[k]; check(cavity != null, "Missing captured cavity input");
                        int i = factor.ids[k]; if (widths[i] == 0) zeroWidthTerms++;
                        double first = -1;
                        for (int v = 0; v < cavity.length; v++) if ((masks[i] & (1 << v)) != 0) {
                            if (first < 0) first = cavity[v];
                            else if (Math.abs(first - cavity[v]) > 1e-12) { nonuniformCavities++; break; }
                        }
                    }
                    double[][] expected = dense(factor, widths, masks, cavities);
                    double[][] counts = new double[factor.ids.length][];
                    for (int k = 0; k < counts.length; k++) counts[k] = new double[widths[factor.ids[k]] + 1];
                    tuples(factor, widths, masks, cavities, 0, 0, new int[counts.length], counts);
                    for (int k = 0; k < actual.length; k++) {
                        double count = Arrays.stream(counts[k]).sum(); check(count > 0, "No local tuple for constructive equations");
                        double[] measured = normalized[k];
                        check(measured != null, "Missing normalized output");
                        for (int v = 0; v < actual[k].length; v++) {
                            messageChecks++;
                            double probability = expected[k][v];
                            check(Double.doubleToLongBits(measured[v]) == Double.doubleToLongBits(probability),
                                    "Clipping changed dense floating result: seed=" + seed + "; sweep=" + sweep + "; row=" + r + "; term=" + k + "; value=" + v);
                            check(Math.abs(measured[v] - counts[k][v] / count) < 1e-13, "Message disagrees with independent weighted tuples");
                            double fresh = logarithmic ? StrictMath.log(Math.max(1e-100, probability)) : probability;
                            double damped = .35 * previous[k][v] + .65 * fresh;
                            check(Double.doubleToLongBits(actual[k][v]) == Double.doubleToLongBits(damped),
                                    "Incorrect damping in " + (logarithmic ? "logs" : "probabilities") + " at seed " + seed);
                        }
                    }
                }
            }
        } finally {
            for (var factor : factors) factor.paths.release(local);
        }
        check(local.reservedBytes() == 0, "Convolution cache leaked");
    }

    public static void main(String[] args) {
        for (boolean logarithmic : new boolean[]{false, true}) {
            long tuplesBefore = tupleChecks, messagesBefore = messageChecks;
            for (int seed = 0; seed < 192; seed++) run(seed, logarithmic);
            check(tupleChecks - tuplesBefore > 1000 && messageChecks - messagesBefore > 1000,
                    "Insufficient complete tuple coverage for logarithmic=" + logarithmic);
        }
        check(zeroWidthTerms > 0 && laterSweeps > 0 && nonuniformCavities > 0,
                "Missing zero-width or later nonuniform-message coverage");
        System.out.println("Message target windows: " + checks + " checks, " + tupleChecks + " complete tuples, " + messageChecks +
                " bitwise dense-message comparisons, " + zeroWidthTerms + " zero-width terms, " + laterSweeps +
                " later sweeps, " + nonuniformCavities + " nonuniform cavities; weighted tuple oracle passed");
    }
}
