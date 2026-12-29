// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Migrated from CacheStateSafety-b50be7850de5; immutable original remains under tests/probes.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A sibling may reuse only exact root consequences. Compare every sparse
 * update with the full published box and the original integer problem. */
public class HistoricalCacheStateTest {
    static long assertions, assignments, states, updates;

    private static void expect(boolean ok, String message) {
        assertions++;
        if (!ok) throw new AssertionError(message);
    }

    private static final class Oracle {
        final BigInteger[] min, max;
        Oracle(int n) {
            min = new BigInteger[n];
            max = new BigInteger[n];
        }

        void accept(BigInteger[] point) {
            for (int i = 0; i < min.length; i++) {
                min[i] = min[i] == null ? point[i] : min[i].min(point[i]);
                max[i] = max[i] == null ? point[i] : max[i].max(point[i]);
            }
        }

        boolean feasible() { return min[0] != null; }

        CountModelViews.Domains state(CountLcg search, CountModelViews.Domains previous) {
            var next = search.rootBox();
            expect(next.version() >= previous.version() && next.version() == search.rootVersion(), "stale cursor");
            var changes = new BitSet(next.size());
            for (int event = Math.toIntExact(previous.version()); event < next.version(); event++) {
                int column = search.rootColumn(event);
                expect(column >= 0 && column < next.size(), "invalid event");
                changes.set(column);
                updates++;
            }
            for (int i = 0; i < next.size(); i++) {
                var lo = next.lower(i);
                var hi = next.upper(i);
                expect(lo.compareTo(previous.lower(i)) >= 0, "lost lower bound");
                expect(previous.upper(i) == null || hi != null && hi.compareTo(previous.upper(i)) <= 0, "lost upper bound");
                if (!changes.get(i))
                    expect(lo.equals(previous.lower(i)) && Objects.equals(hi, previous.upper(i)), "undelivered bound");
                if (feasible())
                    expect(lo.compareTo(min[i]) <= 0 && (hi == null || hi.compareTo(max[i]) >= 0),
                            "shared bound removed feasible value " + i);
            }
            states++;
            return next;
        }
    }

    private static boolean satisfies(List<ExactLinearProgram.Constraint> rows, BigInteger[] x) {
        for (var row : rows) {
            var sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet())
                sum = sum.add(term.getValue().multiply(x[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static void enumerate(int at, int[] lo, int[] hi, BigInteger[] values,
                                  List<ExactLinearProgram.Constraint> rows, Oracle oracle) {
        if (at == lo.length) {
            assignments++;
            if (satisfies(rows, values)) oracle.accept(values);
            return;
        }
        for (int value = lo[at]; value <= hi[at]; value++) {
            values[at] = BigInteger.valueOf(value);
            enumerate(at + 1, lo, hi, values, rows, oracle);
        }
    }

    public static void main(String[] args) {
        Random random = new Random(9193011);
        int models = 0, sat = 0, unsat = 0;
        for (int test = 0; test < 4000; test++) {
            int n = 2 + random.nextInt(5);
            int[] lower = new int[n], upper = new int[n], planted = new int[n];
            BigInteger[] lo = new BigInteger[n], hi = new BigInteger[n];
            boolean binary = test % 4 == 0;
            for (int i = 0; i < n; i++) {
                lower[i] = binary ? 0 : random.nextInt(3);
                upper[i] = lower[i] + (binary ? 1 : random.nextInt(4));
                lo[i] = BigInteger.valueOf(lower[i]);
                hi[i] = BigInteger.valueOf(upper[i]);
                planted[i] = lower[i] + random.nextInt(upper[i] - lower[i] + 1);
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            BigInteger scale = test % 17 == 0 ? BigInteger.TEN.pow(70) : BigInteger.ONE;
            for (int r = 0, count = n + random.nextInt(7); r < count; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                long b = 0;
                for (int i = 0; i < n; i++) {
                    int a = random.nextInt(19) - 9;
                    if (a != 0) {
                        terms.put(i, BigInteger.valueOf(a).multiply(scale));
                        b += a * planted[i];
                    }
                }
                b += test % 3 == 0 ? random.nextInt(7) : random.nextInt(11) - 6;
                rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(b).multiply(scale)));
            }
            // Infinite original endpoints become finite through actual row propagation.
            if (test % 7 == 0) for (int i = 0; i < n; i++) {
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), hi[i]));
                hi[i] = null;
            }
            var oracle = new Oracle(n);
            enumerate(0, lower, upper, new BigInteger[n], rows, oracle);
            var budget = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
            try (var search = new CountLcg(rows, lo, hi, budget, true)) {
                if (binary) search.learnedRelaxation();
                var box = new CountModelViews.Domains(lo.clone(), hi.clone(), 0);
                boolean done;
                do {
                    done = search.step();
                    box = oracle.state(search, box);
                } while (!done);
                var point = HistoricalCountAssertions.retained(rows, lo, hi, search);
                expect(oracle.feasible() == (point != null), "oracle mismatch test=" + test);
                if (point != null) sat++;
                else {
                    expect(search.infeasible(), "tiny unknown");
                    expect(HistoricalCountAssertions.replay(rows, lo, hi, search.certificate(), 2_000_000)
                            == CountProof.Verdict.VERIFIED, "proof failure");
                    unsat++;
                }
            }
            expect(budget.reservedBytes() == 0, "leak");
            models++;
        }
        expect(updates > 0, "no bound changes");
        System.out.println("CACHE_STATE models=" + models + " assignments=" + assignments + " states=" + states
                + " updates=" + updates + " assertions=" + assertions + " sat=" + sat + " unsat=" + unsat
                + " proofs=" + unsat + " leaks=0");
    }
}
