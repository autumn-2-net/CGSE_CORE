// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static java.math.BigInteger.*;

/** Internal ownership tests. No player-order reproduction is implied. */
public final class CountReverseScopeTest {
    static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
    }
    static ExactLinearProgram.Constraint demand() {
        return new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), ONE.negate());
    }
    static void testPoint(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi, BigInteger... value) {
        for (int i = 0; i < lo.length; ++i)
            if (value[i].compareTo(lo[i]) < 0 || value[i].compareTo(hi[i]) > 0)
                throw new AssertionError("Domain excluded known point " + Arrays.toString(value));
        for (var row : rows) {
            BigInteger sum = ZERO;
            for (var t : row.terms().entrySet()) sum = sum.add(t.getValue().multiply(value[t.getKey()]));
            if (sum.compareTo(row.upper()) > 0) throw new AssertionError("Invalid fixture");
        }
    }
    static void foreignCanonical() {
        var b = budget();
        var lo = new BigInteger[]{ZERO, ZERO};
        var hi = new BigInteger[]{ONE, ONE};
        var rows = List.of(demand());
        testPoint(rows, lo, hi, ZERO, ONE);
        // A genuine cut in a different LP. Its coefficients survive any permutation.
        var other = new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE), ZERO);
        try (var root = CountModelViews.create(rows, lo, hi, b);
             var r = new CountReduction(rows, lo, hi, b);
             var alt = CountCanonicalModel.create(List.of(other), lo, hi, b);
             var consumer = new CountLcg(rows, lo, hi, b, 131072)) {
            while (!r.step()) {}
            if (root == null || alt == null || r.variables() != 2) throw new AssertionError("Fixture failed to compile");
            var misplaced = root.registerLp(r, alt);
            if (misplaced == null) return;
            root.publishCuts(misplaced, List.of(new CountLpLearning.Cut(alt.rows().get(0), Map.of(0, ONE), ONE)), 0, alt);
            int imported = root.importCuts(root.original(), 0, consumer, consumer);
            while (!consumer.step()) {}
            if (consumer.infeasible() || imported != 0) throw new AssertionError("Foreign LP removed (0,1)");
        }
    }
    static void restrictedResource() {
        var b = budget();
        var lo = new BigInteger[]{ZERO, ZERO};
        var hi = new BigInteger[]{TWO, TWO};
        var rows = List.of(demand(), new ExactLinearProgram.Constraint(Map.of(0, ONE), ZERO),
                new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, valueOf(3)), valueOf(3)));
        testPoint(rows, lo, hi, ZERO, ONE);
        try (var root = CountModelViews.create(rows, lo, hi, b)) {
            var v = root.original();
            try (var n = new CountNetwork(v.rows(), new BigInteger[]{ONE, ZERO}, hi, b, 2, 65536)) {
                while (!n.step()) {}
                if (n.paused()) throw new AssertionError("Fixture local cutoff");
                n.publishBounds(root, v);
            }
            var d = root.domains(v);
            testPoint(rows, d.lower(), d.upper(), ZERO, ONE);
        }
    }
    static void signed(boolean probing) {
        var b = budget();
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE), ONE.negate()));
        var lo = new BigInteger[]{ONE.negate(), ONE.negate()};
        var hi = new BigInteger[]{ZERO, ZERO};
        testPoint(rows, lo, hi, ONE.negate(), ZERO);
        if (probing) {
            try (var p = new CountProbing(rows, lo, hi, b)) {
                while (!p.step()) {}
                testPoint(p.cuts(), lo, hi, ONE.negate(), ZERO);
                if (p.infeasible()) throw new AssertionError("Signed probe rejected a valid assignment");
            }
        } else try (var s = new CountQuickSolve(rows, lo, hi, b)) {
            while (!s.step()) {}
            if (s.infeasible()) throw new AssertionError("Signed quick solver rejected a valid assignment");
        }
    }
    static void limit() {
        var proof = new CountProof.Certificate("proof_work", 1,
                List.of(new CountProof.Row(Map.of(0, ONE), ONE.negate())), List.of(), List.of(), true);
        long[] paid = {0};
        var status = CountProof.verify(proof, 1, x -> paid[0] += x);
        if (paid[0] != 1 || status != CountProof.Verdict.INCOMPLETE)
            throw new AssertionError("Incomplete checker stepped past approved work");
    }
    public static void main(String[] args) {
        if (args.length == 0) {
            for (var mode : new String[]{"lp", "resource", "quick", "probe", "limit"})
                main(new String[]{mode});
            return;
        }
        switch (args[0]) {
            case "lp" -> foreignCanonical();
            case "resource" -> restrictedResource();
            case "quick" -> signed(false);
            case "probe" -> signed(true);
            case "limit" -> limit();
            default -> throw new AssertionError(args[0]);
        }
    }
}
