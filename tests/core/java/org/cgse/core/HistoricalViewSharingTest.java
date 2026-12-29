// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Exact small-domain oracle for the historical affine cut and guarded conflict probes. */
public final class HistoricalViewSharingTest {
    public static void main(String[] args) {
        CountViewFactLimitsTest.main(new String[0]);
        affineCuts();
        productionCuts();
        guardedModels();
        affineConflicts();
        constants();
        proofAndResume();
        interruptions();
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 20_000_000, 128L << 20, () -> false, System::nanoTime);
    }

    private static BigInteger[] filled(int size, int value) {
        var result = new BigInteger[size];
        Arrays.fill(result, valueOf(value));
        return result;
    }

    private static Constraint atMost(int id, BigInteger value) {
        return new Constraint(Map.of(id, ONE), value);
    }

    private static CountModelViews.View view(List<Constraint> rows, BigInteger[] lo, BigInteger[] hi, CountMapping mapping) {
        var shape = new CountModelViews.Shape(lo.length, rows.stream().mapToLong(r -> r.terms().size()).sum(), 1, lo.length);
        return new CountModelViews.View("oracle", rows, lo, hi, shape, null, CountModelViews.Semantics.EQUIVALENT, mapping);
    }

    private static boolean accepts(List<Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            BigInteger left = ZERO;
            for (var term : row.terms().entrySet())
                left = left.add(term.getValue().multiply(point[term.getKey()]));
            if (left.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static List<BigInteger[]> enumerate(List<Constraint> rows, BigInteger[] lo, BigInteger[] hi) {
        List<BigInteger[]> solutions = new ArrayList<>();
        var point = lo.clone();
        while (true) {
            if (accepts(rows, point)) solutions.add(point.clone());
            int i = 0;
            while (i < point.length && point[i].equals(hi[i])) {
                point[i] = lo[i];
                i++;
            }
            if (i == point.length) return solutions;
            point[i] = point[i].add(ONE);
        }
    }

    private static void verify(CountModelViews.View root, List<BigInteger[]> solutions, CountModelViews.View view,
                               CountLcg solver, int seed) {
        while (!solver.step()) {}
        check(solver.infeasible() == solutions.isEmpty(), "Closure mismatch " + seed + " " + view.name());
        if (solver.infeasible()) return;
        var point = solver.counts();
        check(point != null && accepts(view.rows(), point), "Invalid local point " + seed);
        for (int i = 0; i < point.length; i++)
            check(point[i].compareTo(view.lower()[i]) >= 0 && point[i].compareTo(view.upper()[i]) <= 0,
                    "Point outside local domain");
        var restored = view.restore(point);
        check(restored.length == root.lower().length && solutions.stream().anyMatch(p -> Arrays.equals(p, restored)),
                "Point outside original domain " + seed);
    }

    private static CountLpLearning.Cut combine(List<Constraint> rows, Random random) {
        Map<Integer, BigInteger> parents = new LinkedHashMap<>(), weights = new TreeMap<>();
        BigInteger rhs = ZERO, divisor = ZERO;
        for (int i = 0; i < rows.size(); i++) {
            var factor = valueOf(random.nextInt(5));
            parents.put(i, factor);
            var row = rows.get(i);
            rhs = rhs.add(row.upper().multiply(factor));
            row.terms().forEach((id, c) -> weights.merge(id, c.multiply(factor), BigInteger::add));
        }
        weights.values().removeIf(ZERO::equals);
        for (var value : weights.values()) divisor = divisor.gcd(value);
        var d = divisor.max(ONE);
        weights.replaceAll((id, c) -> c.divide(d));
        var qr = rhs.divideAndRemainder(d);
        return new CountLpLearning.Cut(new Constraint(weights, qr[1].signum() < 0 ? qr[0].subtract(ONE) : qr[0]),
                parents, d);
    }

    private static void affineCuts() {
        for (int seed = 0; seed < 1600; seed++) {
            var random = new Random(seed * 7919L + 81);
            int n = 2 + seed % 3;
            var rows = new ArrayList<Constraint>();
            for (int j = 0; j < 2 + seed % 4; j++) {
                var terms = new TreeMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) {
                    int v = random.nextInt(13) - 6;
                    if (v != 0) terms.put(i, valueOf(v * (seed % 3 + 1)));
                }
                rows.add(new Constraint(terms, valueOf(random.nextInt(21) - 10)));
            }
            var expressions = new ArrayList<CountMapping.Expression>();
            for (int i = 0; i < n; i++)
                expressions.add(new CountMapping.Expression(Map.of(n - 1 - i,
                        valueOf((i % 2 == 0 ? 1 : -1) * (2 + random.nextInt(7)))), valueOf(random.nextInt(11) - 5)));
            expressions.add(new CountMapping.Expression(Map.of(0, TWO, n - 1, valueOf(3)), valueOf(-3)));
            var mapping = new CountMapping(expressions);
            var local = view(rows, filled(n, -2), filled(n, 3), mapping);
            var root = view(List.of(), filled(n + 1, -100), filled(n + 1, 100), null);
            var b = budget();
            try (var pool = CountViewCuts.create(b, root)) {
                for (int i = 0; i < 8; i++) pool.publish(local, List.of(combine(rows, random)), 0, local);
                var lifted = new ArrayList<Constraint>();
                var pulled = new ArrayList<Constraint>();
                pool.transfer(root, 0, lifted, lifted::add);
                pool.transfer(local, 0, pulled, pulled::add);
                check(lifted.size() == pulled.size(), "Round trip count");
                for (var z : enumerate(rows, local.lower(), local.upper()))
                    check(accepts(lifted, mapping.restore(z, b)) && accepts(pulled, z), "Excluded solution " + seed);
                var second = new ArrayList<CountMapping.Expression>();
                for (int i = 0; i < n; i++)
                    second.add(new CountMapping.Expression(Map.of(i, i % 2 == 0 ? TWO : valueOf(-3)), valueOf(i - 2)));
                var next = new CountMapping(second);
                var composed = mapping.then(next, b);
                for (int j = 0; j < 16; j++) {
                    var z = new BigInteger[n];
                    for (int i = 0; i < n; i++) z[i] = valueOf(random.nextInt(9) - 4);
                    check(Arrays.equals(composed.restore(z, b), mapping.restore(next.restore(z, b), b)), "Bad composition");
                }
            }
            check(b.reservedBytes() == 0, "Affine memory");
        }
    }

    private static void productionCuts() {
        var random = new Random(61993489);
        int transferred = 0;
        for (int seed = 0; seed < 1800; seed++) {
            int n = 3 + random.nextInt(5), m = 3 + random.nextInt(10), plant = random.nextInt(1 << n);
            var rows = new ArrayList<Constraint>();
            for (int j = 0; j < m; j++) {
                var terms = new TreeMap<Integer, BigInteger>();
                var rhs = valueOf(random.nextInt(7) - (seed % 4 == 0 ? 5 : 0));
                for (int i = 0; i < n; i++) {
                    int a = random.nextInt(21) - 10;
                    if (a != 0) terms.put(i, valueOf(a));
                    if (seed % 4 != 0 && (plant & (1 << i)) != 0) rhs = rhs.add(valueOf(a));
                }
                rows.add(new Constraint(terms, rhs));
            }
            var lo = filled(n, 0);
            var hi = filled(n, 1);
            var solutions = enumerate(rows, lo, hi);
            var b = budget();
            try (var models = CountModelViews.create(rows, lo, hi, b); var reduction = new CountReduction(rows, lo, hi, b)) {
                reduction.retainStrideView();
                while (!reduction.step()) {}
                models.compileLight();
                if (!reduction.infeasible()) {
                    models.addReduced(reduction);
                    try (var lp = CountLpSearch.create(reduction, n, b)) {
                        if (lp != null) {
                            lp.shareRows();
                            while (!lp.step()) {}
                            lp.publishCuts(models, reduction);
                        }
                    }
                } else check(solutions.isEmpty(), "Invalid reduction");
                try (var owner = new CountLpLearning.Session(false); var proposal = owner.solve(rows, lo, hi, b)) {
                    if (proposal != null && proposal.cut != null)
                        models.publishCuts(models.original(), List.of(proposal.cut), 0, owner);
                }
                for (var v : models.available()) try (var s = new CountLcg(v.rows(), v.lower(), v.upper(), b)) {
                    if (!CountFrontierChecks.visit(b, 1, s::step)) transferred += models.importCuts(v, 0, s, s);
                    verify(models.original(), solutions, v, s, seed);
                }
            }
            check(b.reservedBytes() == 0, "Production workspace");
        }
        check(transferred > 0, "Did not exercise any retained import");
        System.out.println("Production models=1800 transferred cuts=" + transferred);
    }

    private static void guardedModels() {
        int transferred = 0;
        for (int seed = 0; seed < 1200; seed++) {
            var random = new Random(104729L * seed + 3);
            int n = 2 + seed % 3;
            var lo = new BigInteger[n];
            var hi = new BigInteger[n];
            var witness = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                lo[i] = valueOf(seed % 5 == 0 ? random.nextInt(4) - 2 : 0);
                hi[i] = lo[i].add(valueOf(seed % 4 == 0 ? 1 : 2 + random.nextInt(3)));
                witness[i] = lo[i].add(valueOf(random.nextInt(hi[i].subtract(lo[i]).intValueExact() + 1)));
            }
            var rows = new ArrayList<Constraint>();
            for (int r = 0; r < 2 + seed % 7; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                BigInteger rhs = ZERO;
                for (int i = 0; i < n; i++) {
                    var a = valueOf(random.nextInt(19) - 9);
                    if (a.signum() != 0) terms.put(i, a);
                    rhs = rhs.add(a.multiply(witness[i]));
                }
                if (r == 0 && seed % 3 == 0) {
                    rows.add(new Constraint(Map.copyOf(terms), rhs));
                    terms.replaceAll((id, v) -> v.negate());
                    rows.add(new Constraint(terms, rhs.negate()));
                } else rows.add(new Constraint(terms, rhs.add(valueOf(random.nextInt(5) - (seed % 7 == 0 ? 2 : 0)))));
            }
            var expected = enumerate(rows, lo, hi);
            var b = budget();
            try (var models = CountModelViews.create(rows, lo, hi, b); var reduction = new CountReduction(rows, lo, hi, b);
                 var pool = CountViewConflicts.create(b, models.original())) {
                reduction.retainStrideView();
                while (!reduction.step()) {}
                models.compileLight();
                if (!reduction.infeasible()) models.addReduced(reduction);
                else check(expected.isEmpty(), "Reduction contradicted a witness");
                for (var v : models.available()) {
                    var lower = v.lower().clone();
                    var upper = v.upper().clone();
                    if (seed % 2 == 0 && lower.length > 0) {
                        int i = seed % lower.length;
                        upper[i] = lower[i].add(upper[i].subtract(lower[i]).divide(TWO));
                    }
                    if (seed % 11 == 0 && lower.length > 1) {
                        int i = (seed + 1) % lower.length;
                        lower[i] = lower[i].add(upper[i].subtract(lower[i]).divide(TWO));
                    }
                    try (var s = new CountLcg(v.rows(), lower, upper, b)) {
                        while (!s.step()) {}
                        pool.publish(v, lower, upper, s.learnedConflicts(), 0, s);
                    }
                    boolean binary = true;
                    for (int i = 0; i < lower.length; i++)
                        if (upper[i].subtract(lower[i]).compareTo(ONE) > 0) binary = false;
                    if (binary) try (var pb = new CountCdcl(v.rows(), lower, upper, b)) {
                        while (!pb.step()) {}
                        pool.publish(v, lower, upper, pb.learnedConflicts(), 0, pb);
                    }
                    // Every excluded point is independently checked against the actual rows.
                    var rejected = new ArrayList<CountConflict>();
                    for (int j = 0; j < 8; j++) {
                        var p = new BigInteger[lower.length];
                        var assumptions = new ArrayList<Constraint>();
                        for (int i = 0; i < p.length; i++) {
                            p[i] = lower[i].add(valueOf(random.nextInt(upper[i].subtract(lower[i]).intValueExact() + 1)));
                            assumptions.add(new Constraint(Map.of(i, ONE.negate()), p[i].negate()));
                            assumptions.add(atMost(i, p[i]));
                        }
                        if (!accepts(v.rows(), p)) rejected.add(new CountConflict(assumptions));
                    }
                    if (enumerate(v.rows(), lower, upper).isEmpty()) rejected.add(new CountConflict(List.of()));
                    pool.publish(v, lower, upper, rejected, 0, rejected);
                }
                for (var v : models.available()) try (var s = new CountLcg(v.rows(), v.lower(), v.upper(), b)) {
                    var local = enumerate(v.rows(), v.lower(), v.upper());
                    transferred += pool.transfer(v, 0, s, clause -> {
                        preserves(local, clause);
                        return s.learn(clause);
                    });
                    verify(models.original(), expected, v, s, seed);
                    for (var clause : s.learnedConflicts()) preserves(local, clause);
                }
                try (var foreign = CountModelViews.create(rows, lo, hi, b)) {
                    models.publishConflicts(foreign.original(), new CountModelViews.Domains(lo, hi, 0),
                            List.of(new CountConflict(List.of())), 0, foreign);
                    check(models.conflictVersion() == 0 && foreign.conflictVersion() == 0, "Crossed order scope");
                }
            }
            check(b.reservedBytes() == 0, "Guard storage");
        }
        check(transferred > 0, "Did not exercise a guarded import");
        System.out.println("Guarded models=1200 transferred conflicts=" + transferred);
    }

    private static void preserves(List<BigInteger[]> points, CountConflict clause) {
        for (var point : points) check(!accepts(clause.assumptions(), point), "Excluded feasible point");
    }

    private static CountConflict only(CountViewConflicts pool, CountModelViews.View view) {
        var facts = new ArrayList<CountConflict>();
        check(pool.transfer(view, 0, facts, facts::add) == 1, "Missing guarded transfer");
        return facts.get(0);
    }

    private static void affineConflicts() {
        for (int seed = 0; seed < 96; seed++) {
            var random = new Random(seed);
            var permutation = Arrays.asList(0, 1, 2);
            Collections.shuffle(permutation, random);
            var expressions = new ArrayList<CountMapping.Expression>();
            for (int i = 0; i < 3; i++)
                expressions.add(new CountMapping.Expression(Map.of(permutation.get(i),
                        valueOf((seed + i) % 2 == 0 ? i + 2 : -i - 2)), valueOf(seed % 7 - 3)));
            var mapping = new CountMapping(expressions);
            var lo = new BigInteger[]{valueOf(-2), ONE.negate(), ZERO};
            var hi = new BigInteger[]{valueOf(3), valueOf(3), valueOf(4)};
            var rows = List.of(new Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), TWO.negate()));
            var source = view(rows, lo, hi, mapping);
            var root = view(List.of(), filled(3, -30), filled(3, 30), null);
            var b = budget();
            try (var pool = CountViewConflicts.create(b, root)) {
                var high = hi.clone();
                high[0] = ZERO;
                pool.publish(source, lo, high, List.of(new CountConflict(List.of(atMost(1, ONE)))), 0, source);
                var lifted = only(pool, root);
                var pulled = only(pool, source);
                for (var point : enumerate(List.of(), lo, hi)) {
                    boolean forbidden = point[0].signum() <= 0 && point[1].compareTo(ONE) <= 0;
                    check(accepts(lifted.assumptions(), mapping.restore(point, b)) == forbidden &&
                            accepts(pulled.assumptions(), point) == forbidden, "Lost affine guard");
                }
            }
            check(b.reservedBytes() == 0, "Signed permutation memory");
        }
        for (int k = 0; k < 66; k++) {
            int bits = k < 64 ? 120 + k * 7 : 2048;
            var scale = ONE.shiftLeft(bits).add(valueOf(17)).multiply(valueOf(k % 2 == 0 ? 1 : -1));
            var shift = valueOf(k - 5);
            var threshold = valueOf(Long.MAX_VALUE).multiply(valueOf(100)).add(valueOf(k));
            var cutoff = threshold.divide(valueOf(3));
            var mapping = new CountMapping(List.of(new CountMapping.Expression(Map.of(0, scale), shift),
                    CountMapping.Expression.variable(1)));
            var row = new Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), threshold.negate());
            var source = view(List.of(row), filled(2, 0), new BigInteger[2], mapping);
            var root = view(List.of(), filled(2, 0), new BigInteger[2], null);
            var b = budget();
            try (var pool = CountViewConflicts.create(b, root)) {
                var clause = new CountConflict(List.of(atMost(1, threshold.subtract(cutoff).subtract(ONE))));
                pool.publish(source, source.lower(), new BigInteger[]{cutoff, null}, List.of(clause), 0, source);
                var lifted = only(pool, root);
                var pulled = only(pool, source);
                for (int i = -2; i <= 2; i++) for (int j = -2; j <= 2; j++) {
                    var z = cutoff.add(valueOf(i));
                    var w = threshold.subtract(cutoff).add(valueOf(j));
                    boolean forbidden = i <= 0 && j < 0;
                    check(accepts(lifted.assumptions(), new BigInteger[]{scale.multiply(z).add(shift), w}) == forbidden &&
                            accepts(pulled.assumptions(), new BigInteger[]{z, w}) == forbidden, "Rounded wide guard");
                }
            }
            check(b.reservedBytes() == 0, "Wide coefficient memory");
        }
    }

    private static void constants() {
        var b = budget();
        var lo = filled(2, 0);
        var hi = filled(2, 10);
        var row = new Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), valueOf(-6));
        var root = view(List.of(row), lo, hi, null);
        try (var pool = CountViewConflicts.create(b, root)) {
            var clause = new CountConflict(List.of(atMost(0, valueOf(3)), atMost(1, TWO)));
            pool.publish(root, lo, hi, List.of(clause), 0, root);
            for (int fixed = 3; fixed <= 4; fixed++) {
                var mapping = new CountMapping(List.of(new CountMapping.Expression(Map.of(), valueOf(fixed)),
                        CountMapping.Expression.variable(0)));
                var target = view(List.of(), filled(1, 0), filled(1, 10), mapping);
                var results = new ArrayList<CountConflict>();
                pool.transfer(target, 0, results, results::add);
                check(results.equals(fixed == 3 ? List.of(new CountConflict(List.of(atMost(0, TWO)))) : List.of()),
                        "Lost constant antecedent");
            }
            var coupled = new CountMapping(List.of(new CountMapping.Expression(Map.of(0, ONE, 1, ONE), ZERO),
                    CountMapping.Expression.variable(1)));
            check(pool.transfer(view(List.of(), lo, hi, coupled), 0, new Object(), c -> true) == 0,
                    "Invented unary substitution");
            pool.publish(root, lo, hi, List.of(new CountConflict(List.of(row)),
                    new CountConflict(List.of(new Constraint(Map.of(0, ONE.negate()), valueOf(-4)),
                            atMost(0, valueOf(3))))), 0, root);
            check(pool.version() == 1, "Unsupported or contradictory antecedent");
        }
        check(b.reservedBytes() == 0, "Constant mapping memory");
    }

    private static void proofAndResume() {
        for (int seed = 0; seed < 80; seed++) {
            int n = 5 + seed % 5;
            var lo = filled(n, 0);
            var hi = filled(n, 1);
            var sum = new TreeMap<Integer, BigInteger>();
            var excluded = new ArrayList<Constraint>();
            for (int i = 0; i < n; i++) {
                sum.put(i, ONE.negate());
                excluded.add(atMost(i, i == n - 1 ? ONE : ZERO));
            }
            var rows = List.of(new Constraint(sum, TWO.negate()));
            var solutions = enumerate(rows, lo, hi);
            var b = budget();
            var root = view(rows, lo, hi, null);
            var clause = new CountConflict(excluded);
            preserves(solutions, clause);
            try (var s = new CountLcg(rows, lo, hi, b)) {
                CountFrontierChecks.visit(b, 1 + seed % 5, s::step);
                check(s.learn(clause) && !s.learn(clause), "Resumed import or duplicate");
                verify(root, solutions, root, s, seed);
                for (var c : s.learnedConflicts()) preserves(solutions, c);
            }
            check(b.reservedBytes() == 0, "Import memory");
        }
        for (int seed = 0; seed < 24; seed++) {
            var lo = filled(2, 0);
            var hi = filled(2, 2);
            var rhs = valueOf(1 + seed % 3);
            var rows = List.of(new Constraint(Map.of(0, TWO, 1, TWO), rhs),
                    new Constraint(Map.of(0, TWO.negate(), 1, TWO.negate()), rhs.negate()));
            var b = budget();
            b.proofJournal(new CountProof.Journal(1L << 20));
            try (var s = new CountLcg(rows, lo, hi, b)) {
                var root = view(rows, lo, hi, null);
                verify(root, enumerate(rows, lo, hi), root, s, seed);
                for (var proof : b.proofJournal().entries())
                    check(CountProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED, "Invalid journal entry");
            }
            check(b.reservedBytes() == 0, "Receipt memory");
        }

        var b = budget();
        b.proofJournal(new CountProof.Journal(1L << 20));
        var rows = List.of(new Constraint(Map.of(0, TWO, 1, TWO), valueOf(3)));
        var cut = new Constraint(Map.of(0, ONE, 1, ONE), ONE);
        var v = view(rows, filled(2, 0), filled(2, 1), null);
        try (var pool = CountViewCuts.create(b, v); var clauses = CountViewConflicts.create(b, v)) {
            var parents = Map.of(0, ONE);
            pool.publish(v, List.of(new CountLpLearning.Cut(cut, Map.of(0, ONE.negate()), TWO),
                    new CountLpLearning.Cut(cut, Map.of(2, ONE), TWO), new CountLpLearning.Cut(cut, parents, ZERO),
                    new CountLpLearning.Cut(cut, parents, valueOf(3))), 0, v);
            check(pool.version() == 0, "Invalid proof accepted");
            var valid = new CountLpLearning.Cut(cut, parents, TWO);
            pool.publish(v, List.of(valid, valid), 0, v);
            check(pool.transfer(v, 0, new Object(), cut::equals) == 1, "Cut transfer");
            var both = new CountConflict(List.of(new Constraint(Map.of(0, ONE.negate()), ONE.negate()),
                    new Constraint(Map.of(1, ONE.negate()), ONE.negate())));
            clauses.publish(v, v.lower(), v.upper(), List.of(both, new CountConflict(List.of())), 0, v);
            check(only(clauses, v).equals(both), "Unproved original clause");
            var journal = b.proofJournal();
            check(journal.affine().size() == 1 && journal.affineConflicts().size() == 1, "Lost proof");
            check(CountAffineProof.verify(journal.affine().get(0), 1_000_000) == CountProof.Verdict.VERIFIED &&
                    CountAffineConflictProof.verify(journal.affineConflicts().get(0), 1_000_000)
                            == CountProof.Verdict.VERIFIED, "Transfer proof replay");
        }
        check(b.reservedBytes() == 0, "Journal memory");
    }

    private static void interruptions() {
        for (int limit = 1; limit <= 300; limit++) {
            int cap = limit;
            var calls = new AtomicInteger();
            var b = new PlanningBudget(0, 2_000_000, 32L << 20, () -> calls.incrementAndGet() > cap, System::nanoTime);
            var mapping = new CountMapping(List.of(new CountMapping.Expression(Map.of(0, valueOf(3)), TWO),
                    new CountMapping.Expression(Map.of(1, valueOf(-5)), valueOf(-3))));
            var rows = List.of(new Constraint(Map.of(0, TWO, 1, TWO), valueOf(3)));
            var v = view(rows, filled(2, -2), filled(2, 3), mapping);
            var root = view(List.of(), filled(2, -30), filled(2, 30), null);
            var cut = new CountLpLearning.Cut(new Constraint(Map.of(0, ONE, 1, ONE), ONE), Map.of(0, ONE), TWO);
            try (var pool = CountViewCuts.create(b, root)) {
                pool.publish(v, List.of(cut), 0, v);
                pool.transfer(v, 0, root, cut.row()::equals);
            } catch (CancellationException expected) { /* Every checkpoint must release its temporary storage. */ }
            check(b.reservedBytes() == 0, "Interrupted cut");
        }
        for (int mode = 0; mode < 3; mode++) for (int limit = 1; limit <= 160; limit++) {
            int cap = limit * 7;
            var calls = new AtomicInteger();
            boolean cancel = mode == 0;
            var b = new PlanningBudget(0, mode == 2 ? cap : 2_000_000, mode == 1 ? limit * 1024L : 32L << 20,
                    () -> cancel && calls.incrementAndGet() >= cap, System::nanoTime);
            var rows = List.of(new Constraint(Map.of(0, valueOf(6), 1, TEN), valueOf(100)),
                    new Constraint(Map.of(0, valueOf(-6), 1, TEN.negate()), valueOf(-100)));
            var lo = filled(2, 0);
            var hi = filled(2, 20);
            try (var models = CountModelViews.create(rows, lo, hi, b); var reduction = new CountReduction(rows, lo, hi, b)) {
                if (models == null) continue;
                reduction.retainStrideView();
                while (!reduction.step()) {}
                models.compileLight();
                models.addReduced(reduction);
                for (var v : models.available()) {
                    try (var s = new CountLcg(v.rows(), v.lower(), v.upper(), b)) {
                        while (!s.step()) {}
                        var scope = new CountModelViews.Domains(v.lower(), v.upper(), 0);
                        models.publishConflicts(v, scope, s.learnedConflicts(), 0, s);
                        var assumptions = new ArrayList<Constraint>();
                        for (int i = 0; i < v.lower().length; i++) assumptions.add(atMost(i, v.lower()[i]));
                        if (!accepts(v.rows(), v.lower()))
                            models.publishConflicts(v, scope, List.of(new CountConflict(assumptions)), 0, v);
                    }
                }
                for (var v : models.available()) try (var s = new CountLcg(v.rows(), v.lower(), v.upper(), b)) {
                    models.importConflicts(v, new CountFactCursor(), s, s);
                    while (!s.step()) {}
                    check(!s.infeasible(), "An interruption refuted a feasible model");
                    if (s.counts() != null) check(accepts(rows, v.restore(s.counts())), "Bad restored witness");
                }
            } catch (CancellationException | PlanningBudget.Exhausted expected) {
                // Interrupted models have no required mathematical conclusion.
            } finally {
                check(b.reservedBytes() == 0, "Interrupted conflict " + mode + " " + limit);
            }
        }
    }
}
