// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Continuous coverability via the state equation and forward/reverse firing
 * supports (Fraca-Haddad characterization). Drains reduce covering to reaching.
 * A positive answer concerns the relaxation alone. Resource refusal is UNKNOWN.
 */
final class ContinuousCoverability<K> implements AutoCloseable {

    enum Result {
        POSSIBLE,
        BLOCKED,
        UNKNOWN
    }

    private record Transition(Map<Integer, BigInteger> inputs, Map<Integer, BigInteger> outputs) {}

    private final RecipeCountModel<K> model;
    private final PlanningBudget budget;
    private final List<Transition> transitions = new ArrayList<>();
    private final List<ExactLinearProgram.Constraint> equations = new ArrayList<>();
    private final BitSet active = new BitSet(), support = new BitSet();
    private ExactLinearProgram solving;
    private Result result;
    private long memory;
    private int recipeIndex, drainIndex, equationIndex;

    ContinuousCoverability(RecipeCountModel<K> model, PlanningBudget budget) {
        this.model = model;
        this.budget = budget;
        if (model.recipes.size() > 64 || model.keys.size() > 64) {
            result = Result.UNKNOWN;
            return;
        }
        for (K key : model.keys) {
            budget.check();
            if (PlanningInventory.exactAmount(model.stock, key).compareTo(model.goal(key)) < 0) {
                // Transition maps plus both signs of the state equation.
                // The LP separately owns its tableau, prices and basis.
                long bytes = 4096L + 1536L * (model.recipes.size() + 3L * model.keys.size());
                for (var recipe : model.recipes) {
                    budget.check();
                    bytes += 448L * (recipe.inputs().size() + (long) recipe.outputs().size());
                }
                if (!budget.tryReserve(bytes)) result = Result.UNKNOWN;
                else memory = bytes;
                return;
            }
        }
        result = Result.POSSIBLE;
    }

    private void build() {
        if (recipeIndex < model.recipes.size()) {
            var recipe = model.recipes.get(recipeIndex++);
            Map<Integer, BigInteger> inputs = new LinkedHashMap<>(), outputs = new LinkedHashMap<>();
            for (K key : model.keys) {
                budget.check();
                long in = recipe.inputs().getOrDefault(key, 0L) - recipe.configurationInputs().getOrDefault(key, 0L);
                long out = recipe.outputs().getOrDefault(key, 0L);
                if (in > 0) inputs.put(model.ids.get(key), BigInteger.valueOf(in));
                if (out > 0) outputs.put(model.ids.get(key), BigInteger.valueOf(out));
            }
            transitions.add(new Transition(inputs, outputs));
        } else if (drainIndex < model.keys.size()) {
            int i = drainIndex++;
            transitions.add(new Transition(Map.of(i, BigInteger.ONE), Map.of()));
            if (model.external.contains(model.keys.get(i))) transitions.add(new Transition(Map.of(), Map.of(i, BigInteger.ONE)));
        } else {
            int i = equationIndex++;
            Map<Integer, BigInteger> terms = new LinkedHashMap<>(), reversed = new LinkedHashMap<>();
            for (int t = 0; t < transitions.size(); t++) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                var transition = transitions.get(t);
                BigInteger change = transition.outputs().getOrDefault(i, BigInteger.ZERO).subtract(transition.inputs().getOrDefault(i, BigInteger.ZERO));
                if (change.signum() != 0) {
                    terms.put(t, change);
                    reversed.put(t, change.negate());
                }
            }
            K key = model.keys.get(i);
            BigInteger difference = model.goal(key).subtract(PlanningInventory.exactAmount(model.stock, key));
            equations.add(new ExactLinearProgram.Constraint(terms, difference));
            equations.add(new ExactLinearProgram.Constraint(reversed, difference.negate()));
            if (equationIndex == model.keys.size()) active.set(0, transitions.size());
        }
    }

    boolean step() {
        if (result != null) return true;
        budget.check();
        if (equationIndex < model.keys.size()) {
            build();
            return false;
        }
        if (solving == null) {
            if (support.equals(active)) return refine();
            int slack = transitions.size();
            var constraints = new ArrayList<>(equations);
            Map<Integer, BigInteger> unseen = new LinkedHashMap<>();
            unseen.put(slack, BigInteger.ONE);
            for (int i = 0; i < transitions.size(); i++) {
                if (!active.get(i)) constraints.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), BigInteger.ZERO));
                else if (!support.get(i)) unseen.put(i, BigInteger.ONE.negate());
            }
            // Maximizing z <= min(1, sum(unseen counts)) discovers another
            // positive support member, or proves no unseen member can occur.
            constraints.add(new ExactLinearProgram.Constraint(unseen, BigInteger.ZERO));
            constraints.add(new ExactLinearProgram.Constraint(Map.of(slack, BigInteger.ONE), BigInteger.ONE));
            BigInteger[] objective = new BigInteger[slack + 1];
            Arrays.fill(objective, BigInteger.ZERO);
            objective[slack] = BigInteger.ONE;
            solving = new ExactLinearProgram(slack + 1, constraints, objective, budget);
            return false;
        }
        if (!solving.step()) return false;
        ExactLinearProgram.Result status = solving.result();
        ExactRational[] point = solving.point();
        solving.close();
        solving = null;
        if (status == ExactLinearProgram.Result.INFEASIBLE) return finish(Result.BLOCKED);
        if (status != ExactLinearProgram.Result.OPTIMAL) return finish(Result.UNKNOWN);
        for (int i = 0; i < transitions.size(); i++) if (point[i].signum() > 0) support.set(i);
        return point[transitions.size()].signum() == 0 ? refine() : false;
    }

    private boolean refine() {
        if (support.isEmpty()) return finish(Result.BLOCKED);
        BitSet remaining = closure(false);
        remaining.and(closure(true));
        if (remaining.equals(support)) return finish(Result.POSSIBLE);
        if (remaining.isEmpty()) return finish(Result.BLOCKED);
        active.clear();
        active.or(remaining);
        support.clear();
        return false;
    }

    private BitSet closure(boolean reverse) {
        BitSet places = new BitSet(), fired = new BitSet();
        for (int i = 0; i < model.keys.size(); i++) {
            K key = model.keys.get(i);
            if (reverse ? model.goal(key).signum() > 0 : PlanningInventory.exactAmount(model.stock, key).signum() > 0) places.set(i);
        }
        boolean changed;
        do {
            changed = false;
            for (int t = support.nextSetBit(0); t >= 0; t = support.nextSetBit(t + 1)) {
                budget.check();
                if (fired.get(t)) continue;
                var transition = transitions.get(t);
                var inputs = reverse ? transition.outputs() : transition.inputs();
                if (inputs.keySet().stream().anyMatch(i -> !places.get(i))) continue;
                fired.set(t);
                (reverse ? transition.inputs() : transition.outputs()).keySet().forEach(places::set);
                changed = true;
            }
        } while (changed);
        return fired;
    }

    Result result() {
        return result;
    }

    private boolean finish(Result status) {
        result = status;
        close();
        return true;
    }

    @Override
    public void close() {
        if (solving != null) solving.close();
        budget.release(memory);
        memory = 0;
    }
}
