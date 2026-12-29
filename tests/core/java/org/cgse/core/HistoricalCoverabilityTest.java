// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** The archived generators share a seed, but only one draws LP instances first. */
public final class HistoricalCoverabilityTest {
    public static void main(String[] args) {
        networks(new Random(928918), false);
        var random = new Random(928918);
        linearModels(random);
        networks(random, true);
    }

    private static PlanningBudget budget() {
        var budget = new PlanningBudget(0, 20_000_000, 256L << 20, () -> false, System::nanoTime);
        budget.proofJournal(new CountProof.Journal(32L << 20));
        return budget;
    }

    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var count : point) if (count.signum() < 0 || count.compareTo(valueOf(4)) > 0) return false;
        for (var row : rows) {
            var sum = ZERO;
            for (var term : row.terms().entrySet())
                sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static void linearModels(Random random) {
        int cuts = 0, witnesses = 0, probes = 0;
        for (int sample = 0; sample < 2000; sample++) {
            int n = 2 + random.nextInt(3);
            var low = new BigInteger[n];
            var high = new BigInteger[n];
            var objective = new BigInteger[n];
            Arrays.fill(low, ZERO);
            Arrays.fill(high, valueOf(4));
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int i = 0; i < n; i++) {
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), high[i]));
                objective[i] = valueOf(random.nextInt(7) - 3);
            }
            // Both loop conditions intentionally draw again on every iteration.
            for (int r = 0; r < 3 + random.nextInt(6); r++) {
                var terms = new TreeMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) {
                    int c = random.nextInt(11) - 5;
                    if (c != 0) terms.put(i, valueOf(c));
                }
                rows.add(new ExactLinearProgram.Constraint(terms, valueOf(random.nextInt(19) - 5)));
            }
            var budget = budget();
            ExactRational[] point;
            try (var lp = new ExactLinearProgram(n, rows, objective, budget)) {
                while (!lp.step()) {}
                point = lp.result() == ExactLinearProgram.Result.OPTIMAL ? lp.point() : null;
            }
            try (var bounds = new CountObbt(rows, low, high, point, budget)) {
                while (!bounds.step()) {}
                cuts += bounds.cuts().size();
                for (int code = 0; code < (int) Math.pow(5, n); code++) {
                    int digits = code;
                    var x = new BigInteger[n];
                    for (int i = 0; i < n; i++, digits /= 5) x[i] = valueOf(digits % 5);
                    if (valid(rows, x) && (bounds.infeasible() || !valid(bounds.cuts(), x)))
                        throw new AssertionError("Lost integer point in sample " + sample);
                }
                if (bounds.counts() != null && !valid(rows, bounds.counts())) throw new AssertionError("Invalid bound witness");
            }
            for (var proof : budget.proofJournal().rounding())
                if (CountProof.verify(proof, 2_000_000) != CountProof.Verdict.VERIFIED) throw new AssertionError("Bad OBBT certificate");
            if (point != null) {
                try (var pump = new CountFeasibilityPump(rows, low, high, point, budget)) {
                    while (!pump.step()) {}
                    if (pump.counts() != null) {
                        witnesses++;
                        if (!valid(rows, pump.counts())) throw new AssertionError("Invalid pump witness");
                    }
                }
                for (int i = 0; i < n; i++) if (!point[i].integral()) {
                    try (var probe = new CountBranchProbe(rows, low, high, point, i, budget, true).objective(objective)) {
                        while (!probe.step()) {}
                        probes++;
                        if (probe.chosen() < 0 || probe.chosen() >= n || point[probe.chosen()].integral())
                            throw new AssertionError("Invalid branching coordinate");
                    }
                    break;
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("LP workspace leaked");
        }
        if (cuts == 0 || witnesses == 0 || probes == 0) throw new AssertionError("Missing linear coverage");
        System.out.println("LP models=2000 cuts=" + cuts + " witnesses=" + witnesses + " probes=" + probes);
    }

    private static void networks(Random random, boolean inductive) {
        int witnessed = 0, closed = 0, unknown = 0, inductionWords = 0, inductionProofs = 0;
        for (int sample = 0; sample < 3000; sample++) {
            int n = 2 + random.nextInt(4), t = 1 + random.nextInt(7);
            var names = new ArrayList<String>();
            for (int i = 0; i < n; i++) names.add("k" + i);
            var recipes = new ArrayList<GraphRecipe<String>>();
            for (int r = 0; r < t; r++) {
                int take = 1 + random.nextInt(3);
                int[] in = new int[n], out = new int[n];
                for (int j = 0; j < take; j++) in[random.nextInt(n)]++;
                for (int j = 0; j < take - (random.nextInt(5) == 0 ? 1 : 0); j++) out[random.nextInt(n)]++;
                var slots = new ArrayList<GraphRecipe.Slot<String>>();
                var outputs = new LinkedHashMap<String, Long>();
                for (int i = 0; i < n; i++) {
                    if (in[i] != 0) slots.add(new GraphRecipe.Slot<>(names.get(i), in[i]));
                    if (out[i] != 0) outputs.put(names.get(i), (long) out[i]);
                }
                if (outputs.isEmpty()) outputs.put(names.get(0), 1L);
                recipes.add(new GraphRecipe<>("r" + r, "r" + r, slots, outputs));
            }
            var stock = new LinkedHashMap<String, Long>();
            var goals = new LinkedHashMap<String, BigInteger>();
            for (var key : names) {
                stock.put(key, 0L);
                goals.put(key, ZERO);
            }
            for (int j = 0; j < 1 + random.nextInt(6); j++) stock.merge(names.get(random.nextInt(n)), 1L, Long::sum);
            for (int j = 0; j < 1 + random.nextInt(6); j++) goals.merge(names.get(random.nextInt(n)), ONE, BigInteger::add);
            boolean reachable = CountReachabilityTest.bfs(recipes, stock, goals);
            var budget = budget();
            var initial = stock.values().stream().map(BigInteger::valueOf).toList();
            var target = List.copyOf(goals.values());
            // InductionOracle uses exactly the first 500 forward networks,
            // including the fresh random draw in the token loop conditions.
            if (!inductive && sample < 500) {
                var account = budget();
                try (var search = new CountInduction<>(recipes, names, initial, target, account)) {
                    while (!search.step()) {}
                    switch (search.result()) {
                        case CLOSED -> {
                            if (reachable || CountInduction.verify(search.proof(), 20_000_000, ignored -> {})
                                    != CountProof.Verdict.VERIFIED)
                                throw new AssertionError("invalid induction " + sample);
                            inductionProofs++;
                        }
                        case WITNESS -> {
                            if (!reachable) throw new AssertionError("false induction witness " + sample);
                            CountReachabilityTest.verifyWord(recipes, stock, goals, search.witness());
                            inductionWords++;
                        }
                        case UNKNOWN -> {}
                    }
                }
                for (var proof : account.proofJournal().inductions())
                    if (CountInduction.verify(proof, 20_000_000, ignored -> {}) != CountProof.Verdict.VERIFIED)
                        throw new AssertionError("invalid recorded induction " + sample);
                for (var proof : account.proofJournal().executions())
                    if (ExecutionProof.verify(proof, 20_000_000) != CountProof.Verdict.VERIFIED)
                        throw new AssertionError("induction execution replay failed " + sample);
                if (account.reservedBytes() != 0) throw new AssertionError("retained induction");
            }
            BackwardCoverability.Result result;
            PlanStep word;
            if (inductive) {
                try (var pdr = new PdrCoverability<>(recipes, names, initial, target, List.of(), budget)) {
                    while (!pdr.step()) {}
                    result = pdr.result();
                    word = pdr.witness();
                }
            } else {
                var actions = recipes.stream().map(recipe -> new BackwardCoverability.Action<>(
                        new PlanStep.Batch(recipe.id(), 1), SequenceSummary.recipe(recipe))).toList();
                try (var por = new ForwardCoverability<>(recipes, names, initial, target, actions, budget)) {
                    while (!por.step()) {}
                    result = por.result();
                    word = por.witness();
                }
            }
            switch (result) {
                case UNKNOWN -> unknown++;
                case CLOSED -> {
                    closed++;
                    if (reachable || budget.proofJournal().executions().isEmpty())
                        throw new AssertionError("Unsupported exclusion " + sample);
                }
                case WITNESS -> {
                    witnessed++;
                    if (!reachable) throw new AssertionError("False witness " + sample);
                    CountReachabilityTest.verifyWord(recipes, stock, goals, word);
                }
            }
            for (var proof : budget.proofJournal().executions())
                if (ExecutionProof.verify(proof, 20_000_000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("Bad replay " + sample);
            if (budget.reservedBytes() != 0) throw new AssertionError("Frontier leaked");
        }
        if (!inductive) {
            if (inductionWords == 0 || inductionProofs == 0) throw new AssertionError("missing induction coverage");
            System.out.println("Induction networks=500 witnesses=" + inductionWords + " closed=" + inductionProofs +
                    " unknown=" + (500 - inductionWords - inductionProofs));
        }
        if (witnessed == 0 || closed == 0) throw new AssertionError("Missing reachability coverage");
        System.out.println((inductive ? "PDR" : "POR") + " networks=3000 witnesses=" + witnessed +
                " closed=" + closed + " unknown=" + unknown);
    }
}
