// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Match a private return/burn projection, retaining the encounter order of both sides. */
final class CountFuelCompilation<K> implements AutoCloseable {
    private record Return<K>(GraphRecipe<K> row, CountPortKey inputs) {}

    private final RecipeCountModel<K> model;
    private final PlanningBudget budget;
    private final List<GraphRecipe<K>> programs;
    private final Map<CountPortKey, List<GraphRecipe<K>>> candidates = new HashMap<>();
    private final Set<K> produced = new HashSet<>(), accounts = new HashSet<>();
    private final Set<String> ids = new HashSet<>(), consumed = new HashSet<>();
    private final List<Return<K>> returns = new ArrayList<>();
    private final Map<String, K> burned = new HashMap<>();
    private final List<CountRecoveryFuel.Route<K>> routes = new ArrayList<>();
    private final List<GraphRecipe<K>> rows = new ArrayList<>();
    private Iterator<Map.Entry<K, Long>> inputs, outputs;
    private Iterator<GraphRecipe<K>> bucket;
    private Iterator<Map.Entry<K, Long>> costs;
    private Return<K> current;
    private Map.Entry<K, Long> cost;
    private GraphRecipe<K> row;
    private K catalyst;
    private String id;
    private CountRecoveryFuel.Program<K> projecting;
    private int position, sum;
    private long temporary, retained, ports;
    private enum Phase { START, INDEX, MATCH, CHECK, PROJECT, DONE }
    private Phase phase = Phase.START;
    private CountRecoveryFuel<K> result;

    CountFuelCompilation(RecipeCountModel<K> model, List<GraphRecipe<K>> programs, PlanningBudget budget) {
        this.model = model;
        this.programs = programs;
        this.budget = budget;
    }

    boolean step() {
        if (phase == Phase.DONE) return true;
        try {
            do {
                switch (phase) {
                    case START -> {
                        long bytes = 1024L + 384L * programs.size();
                        if (!budget.tryReserveSpare(bytes)) return abandon();
                        temporary = bytes;
                        phase = Phase.INDEX;
                    }
                    case INDEX -> index();
                    case MATCH -> match();
                    case CHECK -> checkAccounts();
                    case PROJECT -> project();
                    case DONE -> { return true; }
                }
                if (phase == Phase.DONE) return true;
            } while (budget.continueTurn());
            return false;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private void scan() { budget.operation(PlanningBudget.Operation.SCAN, 0); }

    private void index() {
        if (row == null) {
            if (position == programs.size()) {
                if (returns.isEmpty() || candidates.isEmpty()) { close(); return; }
                position = 0;
                phase = Phase.MATCH;
                return;
            }
            scan();
            row = programs.get(position++);
            long bytes = 80L * row.outputs().size();
            if (!budget.tryReserveSpare(bytes)) { close(); return; }
            temporary += bytes;
            ids.add(row.id());
            outputs = row.outputs().entrySet().iterator();
            if (row.isOrdinary()) {
                sum = 0;
                inputs = row.inputs().entrySet().iterator();
            }
        } else if (outputs.hasNext()) {
            scan();
            produced.add(outputs.next().getKey());
        } else if (inputs != null && inputs.hasNext()) {
            scan();
            sum += inputs.next().hashCode();
        } else {
            if (inputs != null) {
                var key = new CountPortKey(row.inputs().size(), sum);
                // A burn cannot return its catalyst. A different returned
                // input would violate the requirement that all others are raw.
                if (row.hasInputReturns()) returns.add(new Return<>(row, key));
                else candidates.computeIfAbsent(key, unused -> new ArrayList<>()).add(row);
            }
            row = null;
            inputs = outputs = null;
        }
    }

    private void match() {
        if (row != null) {
            compare();
        } else if (bucket != null && bucket.hasNext()) {
            scan();
            var candidate = bucket.next();
            if (!consumed.contains(candidate.id()) && candidate.outputs().size() + 1 == current.row.outputs().size()) {
                row = candidate;
                inputs = row.inputs().entrySet().iterator();
                outputs = row.outputs().entrySet().iterator();
                catalyst = null;
            }
        } else if (costs != null && costs.hasNext()) {
            scan();
            cost = costs.next();
            if (produced.contains(cost.getKey()) || model.external.contains(cost.getKey())) return;
            var matches = candidates.get(current.inputs.without(cost));
            bucket = matches == null ? null : matches.iterator();
        } else if (position < returns.size()) {
            scan();
            current = returns.get(position++);
            costs = current.row.inputs().entrySet().iterator();
        } else if (routes.isEmpty()) {
            close();
        } else {
            position = 0;
            phase = Phase.CHECK;
        }
    }

    /** A digest selects candidates only. Equal cardinalities and this exact
     * comparison establish both set differences without a copy for each cost. */
    private void compare() {
        scan();
        var returned = current.row;
        if (inputs.hasNext()) {
            var term = inputs.next();
            K key = term.getKey();
            if (key.equals(cost.getKey()) || !term.getValue().equals(returned.inputs().get(key))) {
                row = null;
            } else if (produced.contains(key)) {
                if (catalyst != null || !term.getValue().equals(returned.outputs().get(key)) ||
                        row.outputs().containsKey(key) || model.external.contains(key)) row = null;
                else catalyst = key;
            }
        } else if (catalyst == null) {
            row = null;
        } else if (outputs.hasNext()) {
            var term = outputs.next();
            if (!term.getValue().equals(returned.outputs().get(term.getKey()))) row = null;
        } else {
            if (id == null) id = "@recovery_fuel/" + routes.size();
            if (!ids.add(id)) { id += "/"; return; }
            consumed.add(returned.id());
            consumed.add(row.id());
            burned.put(row.id(), catalyst);
            accounts.add(catalyst);
            accounts.add(cost.getKey());
            routes.add(new CountRecoveryFuel.Route<>(id, returned, row, catalyst,
                    returned.outputs().get(catalyst), cost.getKey(), cost.getValue()));
            id = null;
            row = null;
            costs = null;
            bucket = null;
        }
    }

    private void checkAccounts() {
        if (row == null) {
            if (position == programs.size()) {
                long bytes = 512L + 16L * programs.size() + 192L * routes.size();
                if (!budget.tryReserveSpare(bytes)) { close(); return; }
                retained = bytes;
                position = 0;
                phase = Phase.PROJECT;
                return;
            }
            scan();
            var next = programs.get(position++);
            catalyst = burned.get(next.id());
            if (!consumed.contains(next.id())) add(next);
            else if (catalyst == null) return;
            row = next;
            inputs = row.inputs().entrySet().iterator();
            outputs = row.outputs().entrySet().iterator();
        } else if (inputs.hasNext() || outputs.hasNext()) {
            scan();
            var key = (inputs.hasNext() ? inputs : outputs).next().getKey();
            if (!key.equals(catalyst) && accounts.contains(key)) close();
        } else row = null;
    }

    private void add(GraphRecipe<K> recipe) {
        rows.add(recipe);
        ports += recipe.inputs().size() + (long) recipe.outputs().size();
    }

    private void project() {
        if (projecting == null) {
            if (position == routes.size()) {
                budget.note("count_recovery_fuel", "routes=" + routes.size() + "; accounts=" + accounts.size() +
                        "; recipes=" + programs.size() + "->" + rows.size());
                result = new CountRecoveryFuel<>(model, budget, routes, FrozenRecipes.owned(rows), retained, ports);
                retained = 0;
                phase = Phase.DONE;
                return;
            }
            var route = routes.get(position);
            long bytes = CountRecoveryFuel.Program.bytes(route, false);
            if (!budget.tryReserveSpare(bytes)) { close(); return; }
            retained += bytes;
            projecting = new CountRecoveryFuel.Program<>(route, false);
        }
        var recipe = projecting.advance(budget);
        if (recipe != null) {
            add(recipe);
            projecting = null;
            position++;
        }
    }

    CountRecoveryFuel<K> take() {
        if (phase != Phase.DONE) throw new IllegalStateException("Unfinished recovery fuel view");
        var value = result;
        result = null;
        return value;
    }

    private boolean abandon() { close(); return true; }

    @Override public void close() {
        if (result != null) result.close();
        result = null;
        budget.release(temporary + retained);
        temporary = retained = 0;
        phase = Phase.DONE;
    }
}
