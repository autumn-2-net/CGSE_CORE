// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.*;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;

/** Standalone exact count-model corpus; all returned witnesses checked independently. */
public final class CountModelRegression {
    // Measure only solve(), including the exceptional exits. The independent
    // oracle and the log writer must not change the reported search cost.
    private static final boolean PROFILE = Boolean.getBoolean("cgse.test.reportClocks");
    private static final java.lang.management.ThreadMXBean THREADS =
            PROFILE ? java.lang.management.ManagementFactory.getThreadMXBean() : null;

    private static long allocated() {
        return THREADS instanceof com.sun.management.ThreadMXBean t && t.isThreadAllocatedMemorySupported()
                && t.isThreadAllocatedMemoryEnabled() ? t.getCurrentThreadAllocatedBytes() : -1;
    }

    private static CountModelReplay.Result measured(String id, String engine, List<ExactLinearProgram.Constraint> rows,
                                                    BigInteger[] low, BigInteger[] high, PlanningBudget budget, long cap) {
        boolean measureCpu = THREADS.isCurrentThreadCpuTimeSupported() && THREADS.isThreadCpuTimeEnabled();
        long heap = allocated(), cpu = measureCpu ? THREADS.getCurrentThreadCpuTime() : -1;
        long before = System.nanoTime();
        try {
            return CountModelReplay.solve(engine, rows, low, high, budget, cap);
        } finally {
            long elapsed = System.nanoTime() - before;
            long consumed = cpu < 0 ? -1 : THREADS.getCurrentThreadCpuTime() - cpu;
            long bytes = heap < 0 ? -1 : allocated() - heap;
            System.out.println("COST " + id + " " + budget.nodes() + " " + budget.searchWork() + " " +
                    budget.compilationWork() + " " + budget.peakBytes() + " " + budget.reservedBytes() + " " +
                    elapsed + " " + consumed + " " + bytes);
        }
    }

    static BigInteger integer(DataInputStream input) throws IOException {
        String value = PrimitivePlanOracle.string(input);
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
        Map<String, String> references = new HashMap<>();
        for (int i = 5; i < args.length; i++) {
            int split = args[i].lastIndexOf('=');
            String label = args[i].substring(split + 1);
            if (split < 1 || !Set.of("SAT", "UNSAT").contains(label)
                    || references.put(args[i].substring(0, split), label) != null)
                throw new IllegalArgumentException("Invalid boundary assertion " + args[i]);
        }
        long memory = Long.getLong("cgse.test.memoryBytes", 256L << 20);
        if (memory <= 0) throw new IllegalArgumentException("Non-positive memory cap");
        System.out.println("ENGINE " + engine + " milliseconds=" + args[1] + " work=" + args[2] + " memory_bytes=" + memory);
        int solved = 0, unresolved = 0, unsupported = 0, failed = 0;
        try (var input = new DataInputStream(new BufferedInputStream(Files.newInputStream(Path.of(args[0]))))) {
            for (int left = input.readInt(); left > 0; left--) {
                String id = PrimitivePlanOracle.string(input), expected = PrimitivePlanOracle.string(input);
                String reference = references.remove(id);
                if (reference != null) {
                    if (!expected.equals("UNKNOWN")) throw new IOException("Cannot replace source label of " + id);
                    System.out.println("REFERENCE " + id + " source=" + expected + " required=" + reference);
                }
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
                var budget = new PlanningBudget(Long.parseLong(args[1]), Long.parseLong(args[2]), memory, () -> false, System::nanoTime);
                try {
                    var request = new ArrayList<>(rows);
                    var low = lower.clone();
                    var high = upper.clone();
                    long cap = Long.parseLong(args[2]);
                    var result = PROFILE ? measured(id, engine, request, low, high, budget, cap)
                            : CountModelReplay.solve(engine, request, low, high, budget, cap);
                    if (budget.reservedBytes() != 0) throw new AssertionError("Unreleased solver memory: " + budget.reservedBytes());
                    String negative = check(expected, rows, lower, upper, result);
                    if (reference != null) {
                        if (reference.equals("SAT") && result.infeasible()
                                || reference.equals("UNSAT") && result.counts() != null)
                            throw new AssertionError("Contradicted independent boundary " + reference);
                        if (negative.equals("pending")) negative = "independent_reference";
                    }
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
            if (!references.isEmpty()) throw new IOException("Unused boundary assertions " + references.keySet());
            if (input.read() != -1) throw new AssertionError("Trailing count-model bytes");
        }
        System.out.println("SUMMARY solved=" + solved + " unresolved=" + unresolved + " unsupported=" + unsupported + " failed=" + failed);
        if (failed != 0) System.exit(1);
        if (unresolved != 0 || unsupported != 0) System.exit(2);
    }
}
