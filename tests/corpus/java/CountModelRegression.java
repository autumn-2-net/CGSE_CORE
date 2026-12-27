// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.*;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;

/** Standalone exact count-model corpus; all returned witnesses checked independently. */
public final class CountModelRegression {
    static BigInteger integer(DataInputStream input) throws IOException {
        String value = GraphFixtureRegression.string(input);
        return value.isEmpty() ? null : new BigInteger(value);
    }

    private static boolean satisfies(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            BigInteger sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    // A solver status alone cannot validate a new negative corpus label.
    static String check(String expected, List<ExactLinearProgram.Constraint> rows, BigInteger[] lower,
                        BigInteger[] upper, CountModelReplay.Result result) {
        if (!Set.of("SAT", "UNSAT", "UNKNOWN").contains(expected)) throw new AssertionError("Invalid oracle " + expected);
        var witness = result.counts();
        if (witness != null) {
            if (result.infeasible()) throw new AssertionError("Conflicting count results");
            if (witness.length != lower.length) throw new AssertionError("Wrong witness dimension");
            for (int i = 0; i < lower.length; i++)
                if (witness[i] == null || witness[i].compareTo(lower[i]) < 0 ||
                        upper[i] != null && witness[i].compareTo(upper[i]) > 0)
                    throw new AssertionError("Variable bound violated: " + i);
            if (!satisfies(rows, witness)) throw new AssertionError("Constraint violated");
        }
        if (expected.equals("SAT") && result.infeasible() || expected.equals("UNSAT") && witness != null)
            throw new AssertionError("Contradicted external oracle " + expected);
        if (!result.infeasible() || !expected.equals("UNKNOWN")) return "";

        // The minimum of a row over the original box is an independent lower
        // bound. A negative coefficient needs a known upper endpoint.
        for (int i = 0; i < lower.length; i++)
            if (upper[i] != null && upper[i].compareTo(lower[i]) < 0) return "empty_domain";
        nextRow: for (var row : rows) {
            var min = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) {
                int i = term.getKey();
                var endpoint = term.getValue().signum() < 0 ? upper[i] : lower[i];
                if (endpoint == null) continue nextRow;
                min = min.add(term.getValue().multiply(endpoint));
            }
            if (min.compareTo(row.upper()) > 0) return "box_conflict";
        }
        if (satisfies(rows, lower)) throw new AssertionError("Negative claim contradicted by the lower corner");
        return "pending";
    }

    public static void main(String[] args) throws Exception {
        String engine = args.length > 3 ? args[3] : "lcg-first";
        if (!Set.of("lcg-first", "lcg-retained", "lp-retained", "integer-lp-retained", "pb-retained", "affine-retained", "mitm-retained", "views", "main-counts").contains(engine))
            throw new IllegalArgumentException("Unknown model engine: " + engine);
        System.out.println("ENGINE " + engine + " milliseconds=" + args[1] + " work=" + args[2] + " memory_bytes=" + (256L << 20));
        int solved = 0, unresolved = 0, unsupported = 0, failed = 0;
        try (var input = new DataInputStream(new BufferedInputStream(Files.newInputStream(Path.of(args[0]))))) {
            for (int left = input.readInt(); left > 0; left--) {
                String id = GraphFixtureRegression.string(input), expected = GraphFixtureRegression.string(input);
                int size = input.readInt();
                BigInteger[] lower = new BigInteger[size], upper = new BigInteger[size];
                for (int i = 0; i < size; i++) { lower[i] = integer(input); upper[i] = integer(input); }
                var rows = new ArrayList<ExactLinearProgram.Constraint>();
                for (int remaining = input.readInt(); remaining > 0; remaining--) {
                    BigInteger bound = integer(input);
                    var terms = new LinkedHashMap<Integer, BigInteger>();
                    for (int term = input.readInt(); term > 0; term--) {
                        int column = input.readInt();
                        if (column < 0 || column >= size || terms.put(column, Objects.requireNonNull(integer(input))) != null)
                            throw new IOException("Invalid or duplicate term in " + id);
                    }
                    rows.add(new ExactLinearProgram.Constraint(terms, bound));
                }
                var budget = new PlanningBudget(Long.parseLong(args[1]), Long.parseLong(args[2]), 256L << 20, () -> false, System::nanoTime);
                try {
                    var result = CountModelReplay.solve(engine, new ArrayList<>(rows), lower.clone(), upper.clone(),
                            budget, Long.parseLong(args[2]));
                    if (budget.reservedBytes() != 0) throw new AssertionError("Unreleased solver memory: " + budget.reservedBytes());
                    String negative = check(expected, rows, lower, upper, result);
                    if (result.counts() == null && (!result.infeasible() || negative.equals("pending"))) {
                        unresolved++;
                        System.out.println(id + "\tUNRESOLVED\twork=" + budget.nodes() +
                                (result.infeasible() ? "\tnegative=pending" : ""));
                    } else {
                        solved++;
                        System.out.println(id + "\tPASS\t" + (result.counts() != null ? "SAT" : "UNSAT") +
                                "\twork=" + budget.nodes() + (negative.isEmpty() ? "" : "\tnegative=" + negative));
                    }
                } catch (PlanningBudget.Exhausted limit) {
                    unresolved++; System.out.println(id + "\tUNRESOLVED\twork=" + budget.nodes() + "\t" + limit);
                } catch (CountModelReplay.Unsupported limitation) {
                    unsupported++; System.out.println(id + "\tUNSUPPORTED\t" + limitation.getMessage());
                } catch (Throwable failure) {
                    failed++; System.out.println(id + "\tFAIL\t" + failure); failure.printStackTrace(System.err);
                } finally {
                    if (args.length > 4 && Boolean.parseBoolean(args[4])) System.out.println("DIAGNOSTICS " + id + " " + budget.diagnostics());
                    if (budget.reservedBytes() != 0) throw new AssertionError("Unreleased solver memory after exit: " + budget.reservedBytes());
                }
            }
            if (input.read() != -1) throw new AssertionError("Trailing count-model bytes");
        }
        System.out.println("SUMMARY solved=" + solved + " unresolved=" + unresolved + " unsupported=" + unsupported + " failed=" + failed);
        if (failed != 0) System.exit(1);
        if (unresolved != 0 || unsupported != 0) System.exit(2);
    }
}
