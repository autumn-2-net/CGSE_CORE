// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Recalling a frozen relaxation after a yield must not replay its projection. */
public final class CountLpResumeTest {
    private record Cost(long ticks, List<Double> point, long cuts) {}

    public static void main(String[] args) {
        for (boolean integer : new boolean[]{false, true}) {
            var rows = model(integer);
            var whole = run(rows, integer, 0);
            for (int visit : new int[]{1, 17, 256}) {
                var sliced = run(rows, integer, visit);
                System.out.println("integer=" + integer + " ticket=" + visit + " ticks=" + whole.ticks() + "/" + sliced.ticks());
                if (!whole.equals(sliced)) throw new AssertionError("Resumed projection changed cost or point");
            }
        }
    }

    private static Cost run(List<Constraint> rows, boolean integer, int visit) {
        var b = new PlanningBudget(0, 3_000_000, 32L << 20, () -> false, () -> 0);
        var lo = new BigInteger[48];
        var hi = lo.clone();
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, integer ? valueOf(7) : ONE);
        try (var s = new CountLcg(rows, lo, hi, b)) {
            if (integer) s.integerRelaxation();
            else s.learnedRelaxation();
            boolean pending = false;
            while (s.relaxationPoint() == null) {
                boolean done = visit == 0 ? s.step() : CountFrontierChecks.visit(b, visit,
                        () -> s.step() || s.relaxationPoint() != null);
                pending |= s.pendingRelaxation();
                if (done && s.relaxationPoint() == null) throw new AssertionError("Missing candidate");
            }
            if (visit > 0 && !pending) throw new AssertionError("Fixture had no yield");
            if (s.infeasible()) throw new AssertionError("Excluded planted feasible point");
            for (var row : rows) {
                double value = 0;
                for (var e : row.terms().entrySet()) value += e.getValue().doubleValue() * s.relaxationPoint()[e.getKey()];
                if (value > row.upper().doubleValue() + 1e-6) throw new AssertionError("Invalid restored point");
            }
            return new Cost(b.searchTicks(), Arrays.stream(s.relaxationPoint()).boxed().toList(), s.cutProgress());
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked paused LP");
        }
    }

    private static List<Constraint> model(boolean integer) {
        var rows = new ArrayList<Constraint>();
        var random = new Random(72931);
        for (int r = 0; r < 24; r++) {
            Map<Integer, BigInteger> terms = new TreeMap<>();
            while (terms.size() < 11) terms.put(random.nextInt(48), valueOf(1 + random.nextInt(12)));
            var bound = ZERO;
            for (var entry : terms.entrySet())
                bound = bound.add(entry.getValue().multiply(valueOf(entry.getKey() % (integer ? 8 : 2))));
            rows.add(new Constraint(Map.copyOf(terms), bound));
            terms.replaceAll((id, value) -> value.negate());
            rows.add(new Constraint(terms, bound.negate()));
        }
        return rows;
    }
}
