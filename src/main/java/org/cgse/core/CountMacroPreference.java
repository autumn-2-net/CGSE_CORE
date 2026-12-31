// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/**
 * Initial ordering hint only. An exit is deferred when the same debits
 * can supply strictly more products. The caller retains the complete view.
 */
final class CountMacroPreference<K> {
    private final List<GraphRecipe<K>> recipes;
    private final int[] label, count;
    private CountPortGroups<K> inputs = new CountPortGroups<>();
    private final Map<Integer, Map<K, List<GraphRecipe<K>>>> rows = new HashMap<>();
    private final Set<String> omitted = new HashSet<>();
    private enum Phase { GROUP, POST, COMPARE, FREEZE }
    private Phase phase = Phase.GROUP;
    private int position;
    private Iterator<K> products;
    private List<GraphRecipe<K>> matches;
    private Iterator<GraphRecipe<K>> peers;
    private GraphRecipe<K> peer;
    private Iterator<Map.Entry<K, Long>> compare;
    private boolean better;
    private List<GraphRecipe<K>> filtered;

    CountMacroPreference(List<GraphRecipe<K>> recipes) {
        this.recipes = recipes;
        label = new int[recipes.size()];
        count = new int[recipes.size() + 1];
    }

    boolean step(PlanningBudget budget) {
        if (recipes.size() < 2) return true;
        do {
            if (position == recipes.size()) {
                switch (phase) {
                    case GROUP -> {
                        inputs = null;
                        if (rows.isEmpty()) return true;
                        phase = Phase.POST;
                    }
                    case POST -> phase = Phase.COMPARE;
                    case COMPARE -> {
                        if (omitted.isEmpty()) return true;
                        filtered = new ArrayList<>(recipes.size() - omitted.size());
                        phase = Phase.FREEZE;
                    }
                    case FREEZE -> { return true; }
                }
                position = 0;
            }
            var row = recipes.get(position);
            if (phase == Phase.GROUP && row.isOrdinary()) {
                int id = inputs.label(row.inputs(), budget);
                if (id == 0) return false;
                label[position++] = id;
                if (++count[id] == 2) rows.put(id, new HashMap<>());
            } else {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (phase == Phase.FREEZE) {
                    if (!omitted.contains(row.id())) filtered.add(row);
                } else if (count[label[position]] > 1 && !visit(row)) continue;
                position++;
            }
        } while (budget.continueTurn());
        return false;
    }

    private boolean visit(GraphRecipe<K> row) {
        if (compare != null) {
            var port = compare.next();
            long supplied = peer.outputs().getOrDefault(port.getKey(), 0L);
            if (supplied >= port.getValue()) {
                better |= supplied > port.getValue();
                if (compare.hasNext()) return false;
                if (better) {
                    omitted.add(row.id());
                    peers = null;
                }
            }
            compare = null;
            peer = null;
            return peers == null;
        }
        if (peers != null) {
            if (!peers.hasNext()) {
                peers = null;
                return true;
            }
            var other = peers.next();
            if (row != other && !omitted.contains(other.id()) && other.outputs().size() >= row.outputs().size()) {
                peer = other;
                better = other.outputs().size() > row.outputs().size();
                compare = row.outputs().entrySet().iterator();
            }
            return false;
        }
        if (products == null) products = row.outputs().keySet().iterator();
        var key = products.next();
        var postings = rows.get(label[position]);
        if (phase == Phase.POST) {
            postings.computeIfAbsent(key, unused -> new ArrayList<>()).add(row);
        } else {
            var list = postings.get(key);
            if (matches == null || list.size() < matches.size()) matches = list;
        }
        if (products.hasNext()) return false;
        products = null;
        if (phase == Phase.POST) return true;
        peers = matches.iterator();
        matches = null;
        return false;
    }

    List<GraphRecipe<K>> preferred(PlanningBudget budget) {
        if (filtered == null) return recipes;
        budget.note("count_recovery", "returning_candidate; optional_exits_deferred=" + omitted.size());
        return FrozenRecipes.owned(filtered);
    }
}
