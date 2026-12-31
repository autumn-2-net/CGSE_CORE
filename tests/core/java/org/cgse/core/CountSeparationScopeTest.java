// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Fractional triangle embedded after independent pairs and signed boundary controls. */
public final class CountSeparationScopeTest {
    public static void main(String[] args) {
        compete(Set.of(), 1, 2L << 20);
        compete(Set.of(CountAlgorithm.CLIQUES.id), 17, 2L << 20);
        compete(Set.of(CountAlgorithm.ROUNDING_CUTS.id), 7, 2L << 20);
        compete(Set.of(), 1, 64);
        for (boolean reverse : List.of(false, true)) for (boolean signed : List.of(false, true)) {
            int n = 701;
            var low = new BigInteger[n];
            var high = new BigInteger[n];
            var point = new ExactRational[n];
            Arrays.fill(low, ZERO);
            Arrays.fill(high, ONE);
            Arrays.fill(point, new ExactRational(ONE, TWO));
            int port = n - 1;
            low[port] = signed ? ONE.negate() : ZERO;
            high[port] = TWO;
            point[port] = ExactRational.ZERO;
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int i = 3; i + 1 < port; i += 2)
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE, i + 1, ONE), ONE));
            for (int i = 0; i < 3; i++)
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE, (i + 1) % 3, ONE, port, ONE), ONE));
            if (reverse) Collections.reverse(rows);
            for (boolean clique : List.of(false, true)) {
                var budget = new PlanningBudget(0, 100_000, 2L << 20, () -> false, System::nanoTime);
                var journal = new CountProof.Journal(4L << 20);
                budget.proofJournal(journal);
                List<ExactLinearProgram.Constraint> cuts;
                if (clique) try (var search = new CountCliques(rows, low, high, point, budget)) {
                    CountFrontierChecks.finish(budget, 71, search::step);
                    cuts = search.cuts();
                } else try (var search = new CountRoundingCuts(rows, low, point, budget)) {
                    CountFrontierChecks.finish(budget, 71, search::step);
                    cuts = search.cuts();
                }
                if (budget.reservedBytes() != 0 || journal.truncated()) throw new AssertionError("workspace");
                if (!signed && cuts.isEmpty()) throw new AssertionError("lost fractional cut for clique=" + clique);
                if (cuts.size() != journal.cliques().size() + journal.rounding().size()) throw new AssertionError("missing proof");
                for (var proof : journal.cliques()) {
                    if (CountProof.verify(proof, 100_000) != CountProof.Verdict.VERIFIED)
                        throw new AssertionError("clique proof");
                    var expected = new HashSet<CountProof.Row>();
                    for (var row : rows) if (row.terms().containsKey(port)) expected.add(CountProof.row(row));
                    for (int id : new int[]{0, 1, 2, port}) {
                        expected.add(new CountProof.Row(Map.of(id, ONE.negate()), low[id].negate()));
                        expected.add(new CountProof.Row(Map.of(id, ONE), high[id]));
                    }
                    if (!expected.equals(new HashSet<>(proof.axioms())))
                        throw new AssertionError("unrelated or missing pair premises");
                }
                for (var proof : journal.rounding())
                    if (CountProof.verify(proof, 100_000) != CountProof.Verdict.VERIFIED)
                        throw new AssertionError("rounding proof");
                for (int mask = 0; mask < 8; mask++) for (int u = low[port].intValue(); u <= 2; u++) {
                    var x = low.clone();
                    for (int i = 0; i < 3; i++) x[i] = valueOf(mask >> i & 1);
                    x[port] = valueOf(u);
                    if (holds(rows, x) && !holds(cuts, x)) throw new AssertionError("boundary coordinate lost");
                }
                System.out.println("clique=" + clique + " signed=" + signed + " cuts=" + cuts.size() + " work=" + budget.searchWork());
            }
        }
    }

    // Only positions 2, 0 and 4 of the full fractional point survive.
    // The first family to find a separating row invalidates the LP point,
    // so all other live cursors must release their workspace on retirement.
    private static void compete(Set<String> disabled, long slice, long memory) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < 3; i++) rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE, (i + 1) % 3, ONE), ONE));
        var half = new ExactRational(ONE, TWO);
        var budget = new PlanningBudget(0, 100_000, memory, () -> false, System::nanoTime).disableAlgorithms(disabled);
        var scan = new ArrayDeque<CountAlgorithm>();
        try (var round = new CountSeparation(rows, new BigInteger[]{ZERO, ZERO, ZERO}, new BigInteger[]{ONE, ONE, ONE},
                new ExactRational[]{half, ExactRational.ZERO, half, ExactRational.ZERO, half},
                new int[]{2, 0, 4}, null, false, true, budget)) {
            for (var service : CountSeparation.SERVICES) if (round.ready(service)) {
                if (disabled.contains(service.id)) throw new AssertionError("Disabled separator ran");
                scan.add(service);
            }
            CountFrontierChecks.finish(budget, slice, () -> {
                if (round.done()) return true;
                var service = scan.removeFirst();
                if (round.advance(service) != TaskState.FINISHED) scan.addLast(service);
                return round.done();
            });
            if (memory > 64 && round.cuts().isEmpty()) throw new AssertionError("Lost a violated triangle");
            for (int m = 0; m < 8; m++) {
                var x = new BigInteger[]{valueOf(m & 1), valueOf(m >> 1 & 1), valueOf(m >> 2)};
                if (holds(rows, x) && !holds(round.cuts(), x)) throw new AssertionError("Invalid cut");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked obsolete separator");
    }

    private static boolean holds(List<ExactLinearProgram.Constraint> rows, BigInteger[] x) {
        for (var row : rows) {
            var sum = ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(x[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }
}
