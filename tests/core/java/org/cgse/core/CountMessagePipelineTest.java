// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Scanner;
import java.util.stream.Collectors;

/** Generated neighboring equalities must retain a checked main-pipeline witness. */
public final class CountMessagePipelineTest {
    private static final long WORK = 60_000_000;

    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower,
                         BigInteger[] upper, BigInteger[] planted) {}

    public static void main(String[] args) throws Exception {
        // One case needs a productive LCG frontier to keep its slice.
        // The smaller kernel needs that time for the arithmetic handoff.
        for (var file : List.of("message-sparse-144-arity5-0.txt", "message-sparse-48-2.txt"))
            run(file, read(file), true, 1_000_000);
        if (args.length > 0 && args[0].equals("handoff")) return;
        for (int seed = 0; seed < 2; seed++) {
            String name = "message-sparse-144-" + seed + ".txt";
            run(name, read(name));
        }
        for (int seed : new int[]{0, 2}) {
            String name = "message-sparse-144-arity7-" + seed + ".txt";
            run(name, read(name));
        }
        String name = "message-sparse-257-1";
        Model original = read(name + ".txt");
        run(name, original);
        // Explicit permutations preserve the observed coordinate, inequality
        // and term insertion order without depending on a corpus RNG stream.
        for (int order = 1; order <= 2; order++)
            run(name + "/order=" + order, permute(original, name + "-order" + order + ".txt"));
        // Two of the 257-variable models initially stall in different parts
        // of the search. The holdout needs the undisturbed DFS priors.
        for (String file : List.of("message-sparse-144-arity7-1.txt", "message-sparse-257-arity6-0.txt",
                "message-sparse-257-arity6-2.txt", "message-sparse-144-arity7-holdout.txt"))
            run(file, read(file), true);
        run("mixed/upper", capacities(read("message-sparse-144-arity7-1.txt"), false, 14, 6, 0), true);
        run("mixed/bands", capacities(read("message-sparse-257-arity6-0.txt"), true, 33, 30, 13), true);
        run("wide/combined", combine(read("message-sparse-257-arity6-0.txt"), BigInteger.valueOf(1000)), true);
    }

    // Each pair of independently generated balances becomes one wide
    // equality. The full width of the second sum is smaller than the unit.
    private static Model combine(Model model, BigInteger unit) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int n = 0; n < model.rows.size(); n += 4) {
            for (int sign = 0; sign < 2; sign++) {
                var first = model.rows.get(n + sign);
                var second = model.rows.get(n + sign + 2);
                var terms = new LinkedHashMap<Integer, BigInteger>();
                first.terms().forEach((k, a) -> terms.put(k, a.multiply(unit)));
                BigInteger span = BigInteger.ZERO;
                for (var t : second.terms().entrySet()) {
                    int i = t.getKey();
                    terms.merge(i, t.getValue(), BigInteger::add);
                    span = span.add(t.getValue().abs().multiply(model.upper[i].subtract(model.lower[i])));
                }
                check(span.compareTo(unit) < 0, "Non-unique residual");
                rows.add(new ExactLinearProgram.Constraint(terms, first.upper().multiply(unit).add(second.upper())));
            }
        }
        return new Model(rows, model.lower, model.upper, model.planted);
    }

    // Add three capacities with deliberately different scales and nonintegral
    // endpoints. An upper face permits x <= b, its reverse imposes x >= b-1.
    private static Model capacities(Model original, boolean bands, int... limits) {
        var rows = new ArrayList<>(original.rows);
        for (int k = 1; k <= limits.length; k++) {
            for (int scale : bands ? new int[]{2, -3} : new int[]{2}) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                terms.put(3 * k, BigInteger.valueOf(2L * scale));
                terms.put(11 * k, BigInteger.valueOf(-3L * scale));
                terms.put(17 * k, BigInteger.valueOf(5L * scale));
                long rhs = scale * (limits[k - 1] - (scale < 0 ? 1L : 0L)) + 1;
                rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(rhs)));
            }
        }
        return new Model(rows, original.lower, original.upper, original.planted);
    }

    private static Scanner fixture(String name) throws Exception {
        String input = Files.readAllLines(Path.of("tests/core/data", name)).stream()
                .filter(line -> !line.startsWith("#")).collect(Collectors.joining("\n"));
        return new Scanner(input);
    }

    private static Model read(String name) throws Exception {
        try (var scanner = fixture(name)) {
            int n = scanner.nextInt(), equations = scanner.nextInt();
            var lower = new BigInteger[n];
            var upper = new BigInteger[n];
            var planted = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                lower[i] = scanner.nextBigInteger();
                upper[i] = scanner.nextBigInteger();
                planted[i] = scanner.nextBigInteger();
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int row = 0; row < equations; row++) {
                BigInteger rhs = scanner.nextBigInteger();
                int terms = scanner.nextInt();
                var coefficients = new LinkedHashMap<Integer, BigInteger>();
                var reverse = new LinkedHashMap<Integer, BigInteger>();
                for (int term = 0; term < terms; term++) {
                    int variable = scanner.nextInt();
                    BigInteger coefficient = scanner.nextBigInteger();
                    check(variable >= 0 && variable < n, "Invalid fixture coordinate");
                    check(coefficients.put(variable, coefficient) == null, "Repeated coordinate");
                    reverse.put(variable, coefficient.negate());
                }
                rows.add(new ExactLinearProgram.Constraint(coefficients, rhs));
                rows.add(new ExactLinearProgram.Constraint(reverse, rhs.negate()));
            }
            check(!scanner.hasNext(), "Trailing fixture data");
            return new Model(rows, lower, upper, planted);
        }
    }

    private static Model permute(Model original, String name) throws Exception {
        try (var scanner = fixture(name)) {
            int n = scanner.nextInt(), count = scanner.nextInt();
            check(n == original.lower.length && count == original.rows.size(), "Wrong permutation dimensions");
            var lower = new BigInteger[n];
            var upper = new BigInteger[n];
            var planted = new BigInteger[n];
            int[] oldToNew = new int[n];
            boolean[] seen = new boolean[n];
            for (int i = 0; i < n; i++) {
                int old = scanner.nextInt();
                check(old >= 0 && old < n && !seen[old], "Invalid coordinate permutation");
                seen[old] = true; oldToNew[old] = i;
                lower[i] = original.lower[old]; upper[i] = original.upper[old]; planted[i] = original.planted[old];
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            seen = new boolean[count];
            for (int r = 0; r < count; r++) {
                int old = scanner.nextInt();
                check(old >= 0 && old < count && !seen[old], "Invalid row permutation");
                seen[old] = true;
                var row = original.rows.get(old);
                var coefficients = new LinkedHashMap<Integer, BigInteger>();
                for (int k = 0; k < row.terms().size(); k++) {
                    int coordinate = scanner.nextInt();
                    check(row.terms().containsKey(coordinate), "Invalid term permutation");
                    check(coefficients.put(oldToNew[coordinate], row.terms().get(coordinate)) == null,
                            "Repeated permuted term");
                }
                rows.add(new ExactLinearProgram.Constraint(coefficients, row.upper()));
            }
            check(!scanner.hasNext(), "Trailing permutation data");
            return new Model(rows, lower, upper, planted);
        }
    }

    private static void run(String name, Model model) {
        run(name, model, false);
    }

    private static void run(String name, Model model, boolean next) {
        run(name, model, next, WORK);
    }

    private static void run(String name, Model model, boolean next, long work) {
        // The checked fixture point establishes SAT. It
        // is never passed to the solver or used to choose its branches.
        verify(model.rows, model.lower, model.upper, model.planted);
        var budget = new PlanningBudget(0, work, work, PlanningBudget.CACHE_PREPARATION_WORK,
                256L << 20, () -> false, System::nanoTime, next);
        // The replay additionally checks primitive recipe prefixes and
        // the produced target before restoring original coordinates.
        var result = CountModelReplay.solve("main-counts", model.rows, model.lower, model.upper, budget, work);
        check(!result.infeasible() && result.counts() != null, name + " lost its feasible plan");
        verify(model.rows, model.lower, model.upper, result.counts());
        check(budget.nodes() <= work, name + " exceeded the matched work budget");
        check(budget.reservedBytes() == 0, name + " leaked portfolio ownership");
        System.out.println("Message main pipeline " + name + ": original rows and primitive prefixes passed; work=" + budget.nodes());
    }

    private static void verify(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower,
                               BigInteger[] upper, BigInteger[] point) {
        check(point.length == lower.length, "Witness dimension mismatch");
        for (int i = 0; i < lower.length; i++)
            check(point[i].compareTo(lower[i]) >= 0 && point[i].compareTo(upper[i]) <= 0, "Invalid original bound");
        for (var row : rows) {
            BigInteger sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet())
                sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            check(sum.compareTo(row.upper()) <= 0, "Invalid original equation");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
