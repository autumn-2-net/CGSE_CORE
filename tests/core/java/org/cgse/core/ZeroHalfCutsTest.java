// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Original-premise proof replay and exhaustive assignments, independent of the separator. */
public final class ZeroHalfCutsTest {
    record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high, ExactRational[] point) {}

    public static void main(String[] args) throws Exception {
        for (int n : new int[]{5, 7, 9, 13, 25, 41, 65, 97}) for (int order = 0; order < 3; order++) {
            Model model = cycle(n, order, false);
            var cuts = separate(model, false, 64L << 20, true);
            check(!cuts.isEmpty(), "Missed full odd-cycle combination: " + n + "/" + order);
            check(!fits(cuts, model.point), "Cut did not separate the fractional point");
            check(separate(cycle(n, order, true), false, 64L << 20, true).isEmpty(), "Open chain was closed into a cycle");
        }
        exhaustive();
        boundsAndClosure(9, 3, 0, 0, 0);
        boundsAndClosure(5, 9, 0, 0, 0);
        boundsAndClosure(5, 2, 2, 36, 0);
        boundsAndClosure(5, 2, 0, 0, 1100);
        boundsAndClosure(17, 17, 130, 1030, 0);
        check(separate(cycle(257, 0, false), true, 1 << 20, true).size() == 1, "Wide sparse cycle");
        check(separate(cycle(257, 0, true), true, 1 << 20, true).isEmpty(), "Wide open path");
        singletonCancellation();
        boundaries();
        System.out.println("Zero-half: 25 odd cycles, 25 open neighbors, 240 exhaustive signed/large-offset models; bound premises, sparse closure, certificate replay and resource boundaries passed");
    }

    static Model cycle(int n, int order, boolean missing) {
        var random = new Random(9137 + order);
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var point = new ExactRational[n];
        var signs = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            low[i] = order % 3 == 0 ? BigInteger.ZERO : BigInteger.valueOf(random.nextInt(9) - 4);
            if (order % 3 == 2) low[i] = low[i].add(BigInteger.ONE.shiftLeft(90).multiply(BigInteger.valueOf(i % 2 == 0 ? 1 : -1)));
            high[i] = low[i].add(BigInteger.ONE);
            point[i] = ExactRational.of(low[i]).add(new ExactRational(BigInteger.ONE, BigInteger.TWO));
            signs[i] = order == 0 || random.nextBoolean() ? BigInteger.ONE : BigInteger.ONE.negate();
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < n - (missing ? 1 : 0); i++) {
            int j = (i + 1) % n;
            BigInteger rhs = BigInteger.ONE;
            for (int id : new int[]{i, j}) rhs = rhs.add(signs[id].signum() > 0 ? low[id] : high[id].negate());
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, signs[i], j, signs[j]), rhs));
        }
        Collections.shuffle(rows, random);
        return new Model(rows, low, high, point);
    }

    private static void exhaustive() throws Exception {
        var random = new Random(94751);
        for (int sample = 0; sample < 240; sample++) {
            Model source = cycle(9, sample, sample % 7 == 0);
            var rows = new ArrayList<>(source.rows);
            for (int r = 0; r < 4; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                BigInteger rhs = BigInteger.valueOf(random.nextInt(7) - 2);
                for (int i = 0; i < 9; i++) if (random.nextBoolean()) {
                    BigInteger a = BigInteger.valueOf(random.nextInt(5) - 2);
                    if (a.signum() != 0) { terms.put(i, a); rhs = rhs.add(a.multiply(source.low[i])); }
                }
                rows.add(new ExactLinearProgram.Constraint(terms, rhs));
            }
            Collections.shuffle(rows, random);
            Model model = new Model(rows, source.low, source.high, source.point);
            var cuts = separate(model, false, sample % 11 == 0 ? 16384 : 64L << 20, sample % 9 == 0);
            for (int mask = 0; mask < 512; mask++) {
                var point = new ExactRational[9];
                for (int i = 0; i < 9; i++) point[i] = ExactRational.of(model.low[i].add(BigInteger.valueOf((mask >>> i) & 1)));
                if (fits(rows, point)) check(fits(cuts, point), "Removed original integer assignment: " + sample);
            }
        }
    }

    private static void boundsAndClosure(int length, int groups, int tails, int padding, int bits) throws Exception {
        for (boolean missing : new boolean[]{false, true}) {
            int n = groups * length;
            var low = new BigInteger[n + 1 + tails];
            var high = new BigInteger[low.length];
            Arrays.fill(low, BigInteger.ZERO);
            Arrays.fill(high, 0, n, BigInteger.ONE);
            low[n] = BigInteger.ONE;
            high[n] = BigInteger.TWO;
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int i = 0; i < padding; i++) rows.add(new ExactLinearProgram.Constraint(Map.of(
                    n + 1, BigInteger.ONE.negate(), n + 2, BigInteger.ONE.negate()), BigInteger.valueOf(i)));
            for (int g = 0; g < groups; g++) for (int i = 0; i < length; i++) {
                if (missing && g == 0 && i == length - 1) continue;
                var pair = new LinkedHashMap<Integer, BigInteger>();
                pair.put(g * length + i, BigInteger.ONE);
                pair.put(g * length + (i + 1) % length, BigInteger.ONE);
                pair.put(n, BigInteger.ONE);
                // The extra terms telescope on a complete cycle.
                for (int j = 1; j <= tails; j++) pair.put(n + j, BigInteger.valueOf(i == 0 ? length - 1 : -1));
                rows.add(new ExactLinearProgram.Constraint(pair, BigInteger.TWO));
            }
            var demand = new LinkedHashMap<Integer, BigInteger>();
            var scale = BigInteger.ONE.shiftLeft(bits);
            for (int i = 0; i < n; i++) demand.put(i, scale.negate());
            demand.put(n, BigInteger.valueOf(groups * (length / 2) + 1).multiply(scale));
            rows.add(new ExactLinearProgram.Constraint(demand, BigInteger.ZERO));
            var model = new Model(rows, low, high, null);
            var cuts = separate(model, true, 64L << 20, true);
            if (!missing) check(cuts.stream().anyMatch(c -> c.terms().equals(Map.of(n, BigInteger.ONE)) && c.upper().signum() == 0), "Lost shared lower-bound premise in closure");
            else {
                var witness = new ExactRational[low.length];
                Arrays.fill(witness, ExactRational.ZERO);
                witness[n] = ExactRational.ONE;
                for (int g = 0; g < groups; g++) for (int i = 0; i < length - (g == 0 ? 0 : 1); i += 2) witness[g * length + i] = ExactRational.ONE;
                check(fits(rows, witness) && fits(cuts, witness), "Open feasible neighbor lost to sparse closure");
            }
        }
    }

    private static List<ExactLinearProgram.Constraint> separate(Model model, boolean pairs, long memory, boolean archive) throws Exception {
        var budget = budget(memory);
        var journal = new CountProof.Journal(32L << 20);
        budget.proofJournal(journal);
        List<ExactLinearProgram.Constraint> cuts;
        try (var search = pairs ? CountZeroHalfCuts.pairs(model.rows, model.low, model.high, budget) :
                new CountZeroHalfCuts(model.rows, model.low, id -> true, budget)) {
            if (search == null) cuts = List.of();
            else { while (!search.step()) {} cuts = search.cuts(); }
        }
        check(budget.reservedBytes() == 0, "Separator leaked");
        check(!journal.truncated(), "Proof truncated");
        if (archive) {
            Path path = Files.createTempFile("cgse-zero-half", ".proof");
            try { journal.write(path); journal = CountProof.read(path); }
            finally { Files.delete(path); }
        }
        var established = new HashSet<>(model.rows.stream().map(CountProof::row).toList());
        for (int i = 0; i < model.low.length; i++) {
            established.add(new CountProof.Row(Map.of(i, BigInteger.ONE.negate()), model.low[i].negate()));
            if (model.high[i] != null) established.add(new CountProof.Row(Map.of(i, BigInteger.ONE), model.high[i]));
        }
        for (var proof : journal.derivations()) {
            check(established.containsAll(proof.axioms()), "Invented sparse-closure premise");
            check(CountProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED, "Invalid aggregation certificate");
            proof.steps().forEach(step -> established.add(step.consequence()));
        }
        for (var cut : cuts) check(established.contains(CountProof.row(cut)), "Cut lacks an original-premise proof");
        return cuts;
    }

    private static void singletonCancellation() throws Exception {
        // Two parallel signed pairs imply x <= 0. In the second model
        // the signs reverse and imply x >= 1. One remaining term suffices
        // to carry either consequence into a third, non-Boolean coordinate.
        for (int direction : new int[]{1, -1}) {
            var one = BigInteger.ONE;
            var zero = BigInteger.ZERO;
            var sign = BigInteger.valueOf(direction);
            var rhs = direction > 0 ? one : zero;
            var rows = List.of(
                    new ExactLinearProgram.Constraint(Map.of(0, sign, 1, one), rhs),
                    new ExactLinearProgram.Constraint(Map.of(0, sign, 1, one.negate()), rhs.subtract(one)),
                    new ExactLinearProgram.Constraint(Map.of(0, sign.negate(), 2, sign.negate()), sign.negate()));
            var model = new Model(rows, new BigInteger[]{zero, zero, zero}, new BigInteger[]{one, one, BigInteger.TWO}, null);
            var cuts = separate(model, true, 64L << 20, true);
            check(cuts.contains(new ExactLinearProgram.Constraint(Map.of(2, sign.negate()), rhs.negate())),
                    "Missing signed singleton transfer");
            for (int x = 0; x <= 1; x++) for (int y = 0; y <= 1; y++) for (int z = 0; z <= 2; z++) {
                var point = new ExactRational[]{ExactRational.of(BigInteger.valueOf(x)), ExactRational.of(BigInteger.valueOf(y)),
                        ExactRational.of(BigInteger.valueOf(z))};
                if (fits(rows, point)) check(fits(cuts, point), "Eliminated feasible signed triple");
            }
        }
    }

    private static void boundaries() throws Exception {
        Model model = cycle(97, 0, false);
        for (long bytes : new long[]{512, 16384, 131072}) separate(model, false, bytes, true);
        var measured = budget(64L << 20);
        List<ExactLinearProgram.Constraint> baseline;
        try (var search = CountZeroHalfCuts.pairs(model.rows, model.low, model.high, measured)) {
            while (!search.step()) {}
            baseline = search.cuts();
        }
        check(!baseline.isEmpty() && measured.reservedBytes() == 0, "No complete reference");
        var consuming = budget(64L << 20);
        long retained;
        try (var search = CountZeroHalfCuts.pairs(model.rows, model.low, model.high, consuming)) {
            while (!search.step()) {}
            retained = search.transferBytes();
        }
        check(retained > 0 && consuming.reservedBytes() == retained, "Lost row storage at handoff");
        consuming.release(retained);
        check(consuming.reservedBytes() == 0, "Retained cuts leaked");
        for (long slice : new long[]{1, 11, 128}) {
            var ticket = budget(64L << 20);
            try (var search = CountZeroHalfCuts.pairs(model.rows, model.low, model.high, ticket)) {
                check(CountFrontierChecks.finish(ticket, slice, search::step) > 0, "No handoff");
                check(baseline.equals(search.cuts()), "Changed cut after handoff");
            }
            check(ticket.nodes() == measured.nodes() && ticket.reservedBytes() == 0, "Repeated work or retained memory");
        }
        for (long threshold : new long[]{0, 1, measured.nodes() / 8, measured.nodes() / 4, measured.nodes() / 2}) {
            PlanningBudget[] owner = {null};
            owner[0] = new PlanningBudget(0, 20_000_000, 64L << 20,
                    () -> owner[0] != null && owner[0].nodes() >= threshold, System::nanoTime);
            try (var search = new CountZeroHalfCuts(model.rows, model.low, id -> true, owner[0])) {
                while (!search.step()) {}
                throw new AssertionError("Cancellation ignored");
            } catch (CancellationException expected) {}
            check(owner[0].reservedBytes() == 0, "Cancellation leaked");
            var shared = budget(64L << 20);
            try (var search = new CountZeroHalfCuts(model.rows, model.low, id -> true, shared)) {
                shared.charge(20_000_000 - threshold);
                try { while (!search.step()) {} throw new AssertionError("Shared cutoff ignored"); }
                catch (PlanningBudget.Exhausted expected) {}
            }
            check(shared.reservedBytes() == 0, "Shared cutoff leaked");
        }
        var tiny = new PlanningBudget(0, measured.nodes() / 8, 64L << 20, () -> false, System::nanoTime);
        try (var search = new CountZeroHalfCuts(model.rows, model.low, id -> true, tiny)) {
            try {
                while (!search.step()) {}
                throw new AssertionError("Missing request stop");
            } catch (PlanningBudget.Exhausted stop) {
                check(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT && search.cuts().isEmpty(),
                        "An incomplete odd cycle escaped");
            }
        }
        check(tiny.reservedBytes() == 0, "Tiny request leaked");
    }

    private static boolean fits(List<ExactLinearProgram.Constraint> rows, ExactRational[] point) {
        for (var row : rows) {
            ExactRational sum = ExactRational.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(point[term.getKey()].multiply(ExactRational.of(term.getValue())));
            if (sum.compareTo(ExactRational.of(row.upper())) > 0) return false;
        }
        return true;
    }
    private static PlanningBudget budget(long bytes) { return new PlanningBudget(0, 20_000_000, bytes, () -> false, System::nanoTime); }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
