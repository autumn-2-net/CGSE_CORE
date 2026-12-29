// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Test exact interval projection without calling CountReduction or other searches. */
public final class CountIntervalDiagramTest {
    static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
    }

    record Model(List<Constraint> rows, BigInteger[] low, BigInteger[] high) {}

    static Model triangle(int n, boolean open, boolean wide) {
        BigInteger[] low = new BigInteger[n], high = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ONE);
        if (wide) high[4] = valueOf(65);
        List<Constraint> rows = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            rows.add(new Constraint(Map.of(i, ONE), high[i]));
            rows.add(new Constraint(Map.of(i, ONE.negate()), ZERO));
        }
        // Sum of four equations demands 3 * sum(x) = 4. Without the
        // equation skipping x0, x0=1 and all others zero works.
        for (int i = open ? 1 : 0; i < 4; i++) for (var sign : List.of(ONE, ONE.negate())) {
            var terms = new TreeMap<Integer, BigInteger>();
            for (int j = 0; j < 4; j++) if (j != i) terms.put(j, sign);
            rows.add(new Constraint(terms, sign));
        }
        return new Model(rows, low, high);
    }

    static boolean accepts(List<Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            var total = ZERO;
            for (var e : row.terms().entrySet()) total = total.add(e.getValue().multiply(point[e.getKey()]));
            if (total.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    static void checkProof(CountProof.Journal journal, Model model, boolean archive) throws Exception {
        check(journal.diagrams().size() == 1);
        var proof = journal.diagrams().get(0);
        check(proof.variables() == model.low.length && proof.lower().equals(Arrays.asList(model.low)));
        for (int id = 0; id < model.high.length; id++) if (model.high[id] != null)
            check(model.high[id].equals(proof.upper().get(id)));
        var original = model.rows.stream().map(CountProof::row).toList();
        check(original.containsAll(proof.axioms()));
        check(CountProof.verify(proof, 1) == CountProof.Verdict.INCOMPLETE);
        check(CountProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED);
        if (!archive) return;
        var order = new ArrayList<>(proof.order());
        order.set(order.size() - 1, order.get(0));
        check(CountProof.verify(new CountProof.Diagram(proof.scope(), proof.variables(), proof.axioms(),
                proof.lower(), proof.upper(), order, proof.layers()), 1_000_000) == CountProof.Verdict.INVALID);
        var tail = proof.order().get(proof.order().size() - 1);
        var high = new ArrayList<>(proof.upper());
        high.set(tail, proof.lower().get(tail).subtract(ONE));
        check(CountProof.verify(new CountProof.Diagram(proof.scope(), proof.variables(), proof.axioms(),
                proof.lower(), high, proof.order(), proof.layers()), 1_000_000) == CountProof.Verdict.INVALID);
        var file = Files.createTempFile("sparse-count", ".proof");
        try {
            journal.write(file);
            var decoded = CountProof.read(file).diagrams().get(0);
            check(decoded.equals(proof) && CountProof.verify(decoded, 1_000_000) == CountProof.Verdict.VERIFIED);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    static int turns;
    static void diagram(Model model, boolean feasible, boolean archive) throws Exception {
        var b = budget();
        var journal = new CountProof.Journal(4 << 20);
        b.proofJournal(journal);
        try (var arm = new CountDecisionDiagram(model.rows, model.low, model.high, b)) {
            while (!arm.step()) {
                check(arm.matches(model.rows, model.low, model.high));
                turns++;
            }
            var result = arm.counts();
            if (result != null) {
                check(feasible && !arm.infeasible() && accepts(model.rows, result));
                for (int i = 0; i < result.length; i++)
                    check(result[i].compareTo(model.low[i]) >= 0 && (model.high[i] == null || result[i].compareTo(model.high[i]) <= 0));
            } else if (arm.infeasible()) {
                check(!feasible);
                checkProof(journal, model, archive);
            } else throw new AssertionError("lost a projected decision");
        } finally {
            check(b.reservedBytes() == 0);
        }
    }

    static void random(Random r, int id) throws Exception {
        int n = 5 + r.nextInt(117);
        var rows = new ArrayList<Constraint>();
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ONE);
        int fixed = n - 2;
        high[fixed+1] = id % 2 == 0 ? null : valueOf(1000000);
        low[fixed] = high[fixed] = valueOf(r.nextInt(10)-5);
        for (int i = 0; i < fixed; i++) {
            low[i] = valueOf(r.nextInt(7)-3);
            high[i] = low[i].add(ONE);
            rows.add(new Constraint(Map.of(i, ONE.negate()), low[i].negate()));
            rows.add(new Constraint(Map.of(i, ONE), high[i]));
        }
        int columns = Math.min(fixed, 5);
        for (int row = 0; row < 7; row++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            int a = r.nextInt(columns), b = r.nextInt(columns);
            terms.put(a, valueOf(r.nextBoolean() ? 2 : -1));
            terms.put(b, valueOf(r.nextBoolean() ? 1 : -2));
            terms.put(fixed, valueOf(r.nextBoolean() ? 3 : -3));
            BigInteger rhs = valueOf(r.nextInt(6)-1);
            for (var term : terms.entrySet()) rhs = rhs.add(term.getValue().multiply(low[term.getKey()]));
            rows.add(new Constraint(terms, rhs));
        }
        boolean feasible = false;
        var x = low.clone();
        for (int mask = 0; mask < (1 << columns); mask++) {
            for (int i = 0; i < columns; i++) x[i] = (mask & (1 << i)) == 0 ? low[i] : high[i];
            if (accepts(rows, x)) { feasible = true; break; }
        }
        Collections.shuffle(rows, r);
        diagram(new Model(rows, low, high), feasible, false);
    }

    static void omittedEndpoint() {
        var model = triangle(140, true, false);
        model.high[139] = ONE.negate();
        var b = budget();
        try (var arm = new CountDecisionDiagram(model.rows, model.low, model.high, b)) {
            while (!arm.step()) {}
            check(arm.counts() == null && !arm.infeasible());
        }
        check(b.reservedBytes() == 0);
    }

    private static void wide(boolean impossible) {
        var low = ONE.shiftLeft(80).negate();
        var high = low.add(valueOf(Integer.MAX_VALUE));
        var a = valueOf(7);
        var rows = List.of(new Constraint(Map.of(0, a), high.multiply(a).subtract(impossible ? ONE : ZERO)),
                new Constraint(Map.of(0, a.negate()), high.multiply(a).negate()));
        var budget = new PlanningBudget(0, 128, 1L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(1L << 20);
        budget.proofJournal(journal);
        try (var arm = new CountDecisionDiagram(rows, new BigInteger[]{low}, new BigInteger[]{high}, budget)) {
            while (!arm.step()) {}
            check(arm.infeasible() == impossible);
            if (impossible) {
                // The old archive cannot encode this span. No malformed proof
                // should escape just because the live search covers the box.
                check(arm.counts() == null && journal.truncated() && journal.diagrams().isEmpty());
            } else check(Arrays.equals(arm.counts(), new BigInteger[]{high}));
        }
        check(budget.reservedBytes() == 0);
    }

    static void hostileTail() {
        // The only residual row is -x <= -1. Treating x as absent would
        // accept an empty diagram with no outgoing edges. x = 1 works.
        int n = 256;
        var zero = Collections.nCopies(n, ZERO);
        var high = new ArrayList<>(zero);
        high.set(n - 1, ONE);
        var axiom = CountProof.row(new Constraint(Map.of(n - 1, ONE.negate()), ONE.negate()));
        var order = new ArrayList<Integer>();
        for (int id = 0; id < n; id++) order.add(id);
        var omitted = new CountProof.Diagram("local", n, List.of(axiom), zero, high, order,
                List.of(List.of(List.of(ONE.negate()))));
        check(CountProof.verify(omitted, 100_000) != CountProof.Verdict.VERIFIED);
        order.set(0, n - 1);
        order.set(n - 1, 0);
        var forged = new CountProof.Diagram("local", n, List.of(axiom), zero, high, order,
                List.of(List.of(List.of(ONE.negate())), List.of()));
        check(CountProof.verify(forged, 100_000) == CountProof.Verdict.INVALID);
    }

    public static void main(String[] args) throws Exception {
        for (int n : new int[]{5, 128, 192, 512}) for (boolean open : new boolean[]{false, true})
            diagram(triangle(n, open, n == 5), open, true);
        check(turns > 0);
        omittedEndpoint();
        wide(true);
        wide(false);
        hostileTail();
        var r = new Random(79903187);
        for (int i = 0; i < 168; i++) random(r, i);
    }
}
