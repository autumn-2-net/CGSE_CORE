// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** CoverFairProbe in original draw order, plus the resource boundaries of CoverAdmissionProbe. */
public final class HistoricalCoverCutsTest {
    private static final long WORK = 20_000_000;
    private static int certificates, cuts, points;

    private static BigInteger[] fill(int n, BigInteger value) {
        var values = new BigInteger[n];
        Arrays.fill(values, value);
        return values;
    }

    private static boolean valid(Constraint row, BigInteger[] values) {
        BigInteger sum = ZERO;
        for (var term : row.terms().entrySet())
            sum = sum.add(term.getValue().multiply(values[term.getKey()]));
        return sum.compareTo(row.upper()) <= 0;
    }

    private static List<Constraint> run(List<Constraint> rows, ExactRational[] point, long work, long bytes) {
        var budget = new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(32L << 20);
        budget.proofJournal(journal);
        List<Constraint> result;
        try (var search = new CountCoverCuts(rows, fill(point.length, ZERO), fill(point.length, ONE), point, budget)) {
            while (!search.step()) {}
            result = search.cuts();
        }
        if (budget.reservedBytes() != 0 || budget.searchWork() > work) throw new AssertionError("resource leak");
        if (result.size() != new HashSet<>(result).size()) throw new AssertionError("duplicate cut");
        for (var cut : result) {
            ExactRational activity = ExactRational.ZERO;
            for (var e : cut.terms().entrySet())
                activity = activity.add(point[e.getKey()].multiply(ExactRational.of(e.getValue())));
            if (activity.compareTo(ExactRational.of(cut.upper())) <= 0) throw new AssertionError("no separation");
        }
        int certified = journal.knapsacks().size() + journal.entries().stream().mapToInt(p -> p.forbidden().size()).sum();
        if (certified != result.size()) throw new AssertionError("missing certificate");
        for (var proof : journal.entries()) {
            certificates++;
            if (CountProof.verify(proof, WORK) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("invalid basic cover");
        }
        for (var proof : journal.knapsacks()) {
            certificates++;
            if (CountProof.verify(proof, WORK) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("invalid lifted cover");
        }
        return result;
    }

    private static void enumerate() {
        var random = new Random(15392172);
        for (int sample = 0; sample < 1200; sample++) {
            boolean wide = sample % 2 == 0;
            int active = 2 + random.nextInt(8), n = wide ? 89 : active;
            int planted = random.nextInt(1 << active);
            var point = new ExactRational[n];
            for (int i = 0; i < n; i++) point[i] = new ExactRational(valueOf(random.nextInt(5)), valueOf(4));
            var rows = new ArrayList<Constraint>();
            BigInteger scale = sample % 7 == 0 ? TEN.pow(40) : ONE;
            for (int k = 0; k < (wide ? 160 : 15); k++) {
                var terms = new TreeMap<Integer, BigInteger>();
                BigInteger rhs = valueOf(random.nextInt(25) - (wide ? 0 : 5)).multiply(scale);
                for (int i = 0; i < active; i++) {
                    int a = random.nextInt(15) - 7;
                    if (a == 0) continue;
                    var value = valueOf(a).multiply(scale);
                    terms.put(i, value);
                    if (wide && (planted & (1 << i)) != 0) rhs = rhs.add(value);
                }
                rows.add(new Constraint(terms, rhs));
            }
            var separated = run(rows, point, WORK, 64L << 20);
            cuts += separated.size();
            for (int mask = 0; mask < (1 << active); mask++) {
                var values = fill(n, ZERO);
                for (int i = 0; i < active; i++) if ((mask & (1 << i)) != 0) values[i] = ONE;
                if (rows.stream().anyMatch(r -> !valid(r, values))) continue;
                points++;
                for (var cut : separated) if (!valid(cut, values)) throw new AssertionError("lost solution " + sample);
            }
        }
    }

    private static Constraint pair(int last, boolean scaled) {
        var a = scaled ? TWO : ONE;
        return new Constraint(Map.of(last - 1, a, last, a), scaled ? valueOf(3) : ONE);
    }

    private static void late() {
        var point = new ExactRational[89];
        Arrays.fill(point, new ExactRational(valueOf(3), valueOf(5)));
        List<Constraint> rows = new ArrayList<>();
        for (int r = 0; r < 24; r++) {
            Map<Integer, BigInteger> terms = new TreeMap<>();
            BigInteger total = ZERO;
            for (int i = 0; i < 87; i++) {
                var weight = valueOf(1 + (i + r) % 89);
                terms.put(i, weight);
                total = total.add(weight);
            }
            rows.add(new Constraint(terms, total.multiply(valueOf(3)).add(valueOf(4)).divide(valueOf(5))));
        }
        rows.add(pair(88, true));
        if (!run(rows, point, WORK, 64L << 20).contains(pair(88, false))) throw new AssertionError("late resource");
        for (int stop : new int[]{0, 1, 3, 10}) for (long memory : new long[]{1024, 65536, 1048576}) {
            var budget = new PlanningBudget(0, WORK, memory, () -> false, System::nanoTime);
            try (var search = new CountCoverCuts(rows, fill(89, ZERO), fill(89, ONE), point, budget)) {
                for (int i = 0; i < stop && !search.step(); i++) {}
                budget.cancel();
                while (!search.step()) {}
                throw new AssertionError("ignored cancellation");
            } catch (CancellationException expected) {
                if (budget.reservedBytes() != 0) throw new AssertionError("cancelled storage");
            }
        }
    }

    private static void boundaries() {
        for (int mode = 0; mode < 4; mode++) {
            int n = mode == 0 ? 513 : 89, height = mode == 1 ? 1025 : 100;
            long work = mode == 2 ? 20_000 : WORK, bytes = mode == 3 ? 1024 : 64L << 20;
            var point = new ExactRational[n];
            Arrays.fill(point, new ExactRational(valueOf(3), valueOf(5)));
            var rows = new ArrayList<Constraint>();
            for (int j = 0; j < height - 12; j++) rows.add(new Constraint(Map.of(j % n, ONE), ONE));
            for (int i = 0; i < 12; i++) rows.add(pair(n - 1 - 2 * i, true));
            var result = run(rows, point, work, bytes);
            if (mode == 3) {
                if (!result.isEmpty()) throw new AssertionError("unfunded cuts");
            } else {
                for (int i = 0; i < 12; i++) if (!result.contains(pair(n - 1 - 2 * i, false)))
                    throw new AssertionError("lost independent resource " + mode + "/" + i);
                Collections.reverse(rows);
                if (!new HashSet<>(result).equals(new HashSet<>(run(rows, point, work, bytes))))
                    throw new AssertionError("row order changed independent cuts");
            }
        }
        var budget = new PlanningBudget(0, WORK, 64L << 20, () -> false, System::nanoTime);
        var empty = new ExactRational[89];
        Arrays.fill(empty, ExactRational.ZERO);
        var rows = new ArrayList<Constraint>();
        for (int r = 0; r < 100; r++) rows.add(new Constraint(Map.of(r % 89, ONE, (r + 1) % 89, TWO), TWO));
        Thread.currentThread().interrupt();
        try (var search = new CountCoverCuts(rows, fill(89, ZERO), fill(89, ONE), empty, budget)) {
            while (!search.step()) {}
            throw new AssertionError("ignored interrupt");
        } catch (CancellationException expected) {
            if (budget.reservedBytes() != 0) throw new AssertionError("interrupted storage");
        } finally { Thread.interrupted(); }
    }

    // The first light item can replace one of the four equal items.
    // Including both light items with coefficient one would incorrectly
    // exclude a valid assignment selecting two heavy and two light items.
    private static void interactingLifts() {
        var row = new Constraint(Map.of(0, valueOf(4), 1, valueOf(4), 2, valueOf(4),
                3, valueOf(4), 4, ONE, 5, ONE), valueOf(12));
        var point = new ExactRational[6];
        Arrays.fill(point, new ExactRational(valueOf(7), TEN));
        point[4] = point[5] = new ExactRational(TWO, valueOf(5));
        var separated = run(List.of(row), point, 8192, 1L << 20);
        if (separated.isEmpty()) throw new AssertionError("missing sequential lift");
        for (int mask = 0; mask < 64; mask++) {
            var assignment = fill(6, ZERO);
            for (int i = 0; i < 6; i++) if ((mask & (1 << i)) != 0) assignment[i] = ONE;
            if (valid(row, assignment)) for (var cut : separated)
                if (!valid(cut, assignment)) throw new AssertionError("lift lost feasible point " + mask);
        }
    }

    // An LP point can be zero on a variable that a later branch uses.
    // The same capacity still limits that assignment.
    private static void zeroActivity() {
        var threeQuarters = new ExactRational(valueOf(3), valueOf(4));
        var point = new ExactRational[]{threeQuarters, threeQuarters, ExactRational.ZERO};
        var row = new Constraint(Map.of(0, TWO, 1, TWO, 2, TWO), valueOf(3));
        var separated = run(List.of(row), point, 1024, 1L << 20);
        for (int i = 0; i < 2; i++) {
            var later = new BigInteger[]{ZERO, ZERO, ONE};
            later[i] = ONE;
            if (separated.stream().allMatch(c -> valid(c, later)))
                throw new AssertionError("inactive choice missed by lift");
        }
    }

    private static void longCover() {
        int n = 513;
        var point = new ExactRational[n];
        Arrays.fill(point, new ExactRational(ONE, TWO));
        var row = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) row.put(i, TWO);
        var result = run(List.of(new Constraint(row, valueOf(n))), point, 8192, 1L << 20);
        if (result.size() != 1 || result.get(0).terms().size() != n ||
                !result.get(0).upper().equals(valueOf(n / 2))) throw new AssertionError("wide lift");
    }

    public static void main(String[] args) {
        boundaries();
        longCover();
        interactingLifts();
        zeroActivity();
        late();
        enumerate();
        if (cuts == 0 || points == 0 || certificates == 0) throw new AssertionError("empty replay");
        System.out.println("1200 models, valid assignments=" + points + ", violated cuts=" + cuts +
                ", checked certificates=" + certificates);
    }
}
