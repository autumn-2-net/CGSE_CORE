// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Original weighted rows, exact positive rescalings and independently enumerated Boolean boxes. */
public final class CountCdclFiniteTest {
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {}
    private static int models, resumes;
    private static long conflicts, cuts;

    public static void main(String[] args) {
        sharedClock();
        sparseWorkspace();
        var random = new Random(2026101102L);
        for (int sample = 0; sample < 150; sample++) {
            Model model = model(random, sample);
            boolean expected = enumerable(model);
            for (var branching : CountCdcl.Branching.values()) run(model, expected, branching);
        }
        require(resumes > 0 && conflicts > 0 && cuts > 0, "missing conflict, cut or continuation coverage");
        System.out.println("Finite PB: " + models + " models with rescaled rows and independently replayed proofs, " +
                resumes + " handoffs, " + conflicts + " clauses and " + cuts + " cuts");
    }

    private static void sharedClock() {
        BigInteger[] low = {BigInteger.ZERO}, high = {BigInteger.ONE};
        var force = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate()), BigInteger.ONE.negate());
        var forbid = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ZERO);
        for (boolean impossible : List.of(false, true)) {
            var rows = impossible ? List.of(force, forbid) : List.of(force);
            long expected = -1;
            for (boolean handoff : List.of(false, true)) {
                var budget = new PlanningBudget(0, 128, 1L << 20, () -> false, System::nanoTime);
                budget.start();
                try (var search = new CountCdcl(rows, low, high, budget)) {
                    if (handoff) CountFrontierChecks.finish(budget, 1, search::step);
                    else while (!search.step()) {}
                    require(search.infeasible() == impossible && (impossible ? search.counts() == null :
                            Arrays.equals(search.counts(), high)), "small shared budget lost a Boolean result");
                }
                require(budget.reservedBytes() == 0 && budget.searchWork() > 0, "missing Boolean accounting");
                if (handoff) require(expected == budget.searchWork(), "yield charged extra search work");
                else expected = budget.searchWork();
            }
        }
    }

    private static Model model(Random random, int sample) {
        int n = 12;
        BigInteger origin = switch (sample % 4) {
            case 1 -> BigInteger.valueOf(Long.MIN_VALUE);
            case 2 -> BigInteger.ONE.shiftLeft(100);
            case 3 -> BigInteger.valueOf(-4);
            default -> BigInteger.ZERO;
        };
        BigInteger[] low = new BigInteger[n], high = new BigInteger[n], planted = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            low[i] = origin;
            high[i] = i < 10 ? origin.add(BigInteger.ONE) : origin;
            planted[i] = origin.add(i < 10 && random.nextBoolean() ? BigInteger.ONE : BigInteger.ZERO);
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        BigInteger[] magnitudes = {BigInteger.ONE, BigInteger.TWO, BigInteger.valueOf(7),
                BigInteger.valueOf(Long.MAX_VALUE), BigInteger.ONE.shiftLeft(63), BigInteger.ONE.shiftLeft(90)};
        for (int r = 0; r < 16; r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            BigInteger rhs = BigInteger.ZERO;
            for (int i = 0; i < n; i++) {
                if (random.nextInt(3) == 0) continue;
                BigInteger a = sample % 3 == 0 ? magnitudes[random.nextInt(magnitudes.length)] :
                        BigInteger.valueOf(1 + random.nextInt(19));
                if (random.nextBoolean()) a = a.negate();
                terms.put(i, a);
                rhs = rhs.add(a.multiply(planted[i]));
            }
            rhs = rhs.add(BigInteger.valueOf(sample % 2 == 0 ? random.nextInt(4) : random.nextInt(19) - 14));
            rows.add(new ExactLinearProgram.Constraint(terms, rhs));
        }
        Collections.shuffle(rows, random);
        return new Model(rows, low, high);
    }

    private static void sparseWorkspace() {
        int n = 4097;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.ONE);
        for (int i = 0; i < n; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE.negate()), BigInteger.ONE.negate()));
        long required = CountCdcl.workspace(n, rows.size(), n);
        require(required < 4L << 20, "quadratic sparse workspace");
        require(!CountCdcl.supportsShape(Integer.MAX_VALUE, 0, 0) &&
                !CountCdcl.supportsShape(0, 1, Long.MAX_VALUE), "overflow accepted");
        for (long bytes : new long[]{required - 1, required}) {
            var budget = new PlanningBudget(0, 100_000, bytes, () -> false, System::nanoTime);
            try (var search = new CountCdcl(rows, low, high, budget)) {
                CountFrontierChecks.finish(budget, 1024, search::step);
                require(!search.infeasible(), "workspace refusal became a contradiction");
                require(bytes == required ? Arrays.equals(high, search.counts()) : search.counts() == null,
                        "unexpected workspace result");
            }
            require(budget.reservedBytes() == 0, "sparse reservation leaked");
        }
    }

    private static void run(Model model, boolean expected, CountCdcl.Branching branching) {
        // Positive rescaling keeps every integer solution and forces
        // nonzero row weights beyond signed long arithmetic.
        var scaled = new ArrayList<ExactLinearProgram.Constraint>();
        for (var row : model.rows) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            row.terms().forEach((id, value) -> terms.put(id, value.shiftLeft(70)));
            scaled.add(new ExactLinearProgram.Constraint(terms, row.upper().shiftLeft(70)));
        }
        for (var rows : List.of(model.rows, scaled)) {
            long paid = -1;
            BigInteger[] result = null;
            for (boolean sliced : List.of(false, true)) {
                var budget = budget();
                var journal = new CountProof.Journal(8L << 20);
                budget.proofJournal(journal);
                try (var search = new CountCdcl(rows, model.low, model.high, budget, branching)) {
                    if (sliced) resumes += CountFrontierChecks.finish(budget, 37, search::step);
                    else while (!search.step()) {}
                    var point = search.counts();
                    require((point != null) == expected && search.infeasible() != expected, "finite oracle mismatch");
                    if (point != null) {
                        for (int i = 0; i < model.low.length; i++)
                            require(point[i].compareTo(model.low[i]) >= 0 && point[i].compareTo(model.high[i]) <= 0,
                                    "outside original domain");
                        require(valid(model.rows, point), "original witness invalid");
                    }
                    if (sliced) require(Arrays.equals(result, point) && paid == budget.searchWork(),
                            "handoff changed work or result");
                    result = point;
                    paid = budget.searchWork();
                }
                require(budget.reservedBytes() == 0, "unreleased reservation");
                require(!journal.entries().isEmpty(), "missing proof");
                for (var entry : journal.entries()) {
                    conflicts += entry.forbidden().size();
                    cuts += entry.derived().size();
                    require(CountProof.verify(entry, 2_000_000) == CountProof.Verdict.VERIFIED, "proof replay");
                }
            }
        }
        models++;
    }

    private static boolean enumerable(Model model) {
        for (int mask = 0; mask < 1024; mask++) {
            BigInteger[] point = model.low.clone();
            for (int i = 0; i < 10; i++) if ((mask & (1 << i)) != 0) point[i] = point[i].add(BigInteger.ONE);
            if (valid(model.rows, point)) return true;
        }
        return false;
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
