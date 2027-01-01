// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Borrow immutable terms only after matching the complete source identities
 * and bounding the current order's remapping cost. A failed match changes
 * neither the order ledger nor the caller's partially constructed matrix. */
final class CountCatalogTranslation<K> implements AutoCloseable {
    private enum Stage { ADMIT, COLUMNS, REMOVED, ADDED, ESTIMATE, DELTAS, KEYS, ROW, TERMS, DONE }
    private final CountCatalog<K> donor;
    private final List<GraphRecipe<K>> current;
    private final List<K> keys;
    private final Set<K> supplied;
    private final PlanningBudget budget;
    private final GraphCatalogIndex<K> index;

    private Stage stage = Stage.ADMIT;
    private long memory;
    private int[] mapped;
    private final List<Integer> added = new ArrayList<>();
    private final Set<K> changed = new HashSet<>();
    private int position, common, column;
    private boolean moved;
    private long cold, addedPorts, copied, translated, rebuilt;
    private GraphRecipe<K> recipe;
    private Iterator<K> inputs, outputs;

    private final Map<K, Map<Integer, BigInteger>> additions = new HashMap<>();
    private final Map<K, Map<Integer, BigInteger>> shared = new LinkedHashMap<>();
    private K key;
    private Map<Integer, BigInteger> original;
    private Iterator<Map.Entry<Integer, BigInteger>> retained, extra;
    private ExactLinearProgram.RowBuilder row;
    private boolean same;
    private int length;

    CountCatalogTranslation(CountCatalog<K> donor, List<GraphRecipe<K>> current, List<K> keys,
                            Set<K> supplied, PlanningBudget budget, GraphCatalogIndex<K> index) {
        this.donor = donor;
        this.current = current;
        this.keys = keys;
        this.supplied = supplied;
        this.budget = budget;
        this.index = index;
    }

    boolean step() {
        do {
            switch (stage) {
                case DONE -> { return true; }
                case ADMIT, COLUMNS, REMOVED, ADDED, ESTIMATE -> {
                    try { match(); }
                    catch (RuntimeException failure) {
                        budget.failedLookup("count_overlap", failure);
                        stage = Stage.DONE;
                    }
                }
                case DELTAS -> deltas();
                case KEYS -> nextKey();
                case ROW -> startRow();
                case TERMS -> appendTerm();
            }
        } while (!budget.yieldRequested());
        return stage == Stage.DONE;
    }

    private void match() {
        switch (stage) {
            case ADMIT -> {
                budget.cacheScan();
                if (current.isEmpty() || donor.recipes.isEmpty() || !donor.uniqueColumns() ||
                        donor.incidences <= keys.size()) {
                    stage = Stage.DONE;
                    return;
                }
                long bytes = 256L + 4L * donor.recipes.size() + 24L * current.size() + 80L * donor.keys.size();
                if (!budget.tryReserveSpare(bytes)) {
                    stage = Stage.DONE;
                    return;
                }
                memory = bytes;
                mapped = new int[donor.recipes.size()];
                stage = Stage.COLUMNS;
            }
            case COLUMNS -> matchColumn();
            case REMOVED, ADDED -> changedKeys();
            case ESTIMATE -> estimate();
            default -> throw new IllegalStateException("Completed match");
        }
    }

    private void matchColumn() {
        if (position == current.size()) {
            position = 0;
            stage = common == 0 || addedPorts + keys.size() >= cold ? Stage.DONE : Stage.REMOVED;
            return;
        }
        budget.cacheScan();
        var source = current.get(position);
        var ports = index == null ? null : index.ports(source);
        cold += ports == null ? Math.max(source.inputs().size(), source.outputs().size()) : ports.changed().length;
        Integer old = donor.column(source);
        if (old == null) {
            added.add(position);
            addedPorts += source.inputs().size() + (long) source.outputs().size();
        } else {
            // Zero marks an unmatched donor column. Duplicates require a
            // fresh model because a one-to-one translation is impossible.
            if (mapped[old] != 0) { stage = Stage.DONE; return; }
            mapped[old] = position + 1;
            common++;
            moved |= old != position;
        }
        position++;
    }

    private void changedKeys() {
        if (portsRemaining()) {
            budget.cacheScan();
            K port = inputs.hasNext() ? inputs.next() : outputs.next();
            if (donor.ids.containsKey(port)) changed.add(port);
        } else if (stage == Stage.REMOVED && position < donor.recipes.size()) {
            budget.cacheScan();
            if (mapped[position] == 0) open(donor.recipes.get(position));
            position++;
        } else if (stage == Stage.ADDED && position < added.size()) {
            open(current.get(added.get(position++)));
        } else {
            position = 0;
            stage = stage == Stage.REMOVED ? Stage.ADDED : Stage.ESTIMATE;
        }
    }

    private boolean portsRemaining() {
        return inputs != null && (inputs.hasNext() || outputs.hasNext());
    }

    private void open(GraphRecipe<K> source) {
        recipe = source;
        inputs = source.inputs().keySet().iterator();
        outputs = source.outputs().keySet().iterator();
    }

    private void estimate() {
        if (position < keys.size()) {
            budget.cacheScan();
            K material = keys.get(position++);
            if (supplied.contains(material)) return;
            Integer id = donor.ids.get(material);
            var terms = id == null ? null : donor.terms(id);
            if (terms == null) rebuilt++;
            else if (moved || changed.contains(material)) {
                translated++;
                copied += terms.size();
            }
            return;
        }
        // Include both port probes for every missing row and the entire
        // current RHS overlay. A tie uses the known cold construction.
        long rectangle = rebuilt * current.size();
        long checks = addedPorts + keys.size() + translated + rectangle;
        long scans = copied + addedPorts + 2 * rectangle;
        position = 0;
        stage = checks >= cold || scans * PlanningBudget.Operation.SCAN.ticks >=
                (cold - checks) * PlanningBudget.WORK_SCALE ? Stage.DONE : Stage.DELTAS;
    }

    private void deltas() {
        if (!portsRemaining()) {
            if (position == added.size()) {
                position = 0;
                stage = Stage.KEYS;
            } else {
                column = added.get(position++);
                open(current.get(column));
            }
            return;
        }
        boolean output = !inputs.hasNext();
        K material = output ? outputs.next() : inputs.next();
        if (output && recipe.inputs().containsKey(material)) {
            budget.checkpoint();
            return;
        }
        // A new source contributes a new coefficient, even on a cache hit.
        budget.charge(1);
        if (supplied.contains(material)) return;
        Integer id = donor.ids.get(material);
        if (id == null || donor.terms(id) == null) return;
        var value = RecipeCountModel.coefficient(recipe, material);
        if (value.signum() != 0)
            additions.computeIfAbsent(material, ignored -> new LinkedHashMap<>()).put(column, value);
    }

    private void nextKey() {
        if (position == keys.size()) { stage = Stage.DONE; return; }
        budget.cacheScan();
        key = keys.get(position++);
        if (supplied.contains(key)) return;
        Integer id = donor.ids.get(key);
        if (id == null) return;
        original = donor.terms(id);
        if (original == null) return;
        if (!moved && !changed.contains(key)) shared.put(key, original);
        else stage = Stage.ROW;
    }

    private void startRow() {
        budget.charge(1);
        row = new ExactLinearProgram.RowBuilder();
        retained = original.entrySet().iterator();
        extra = additions.getOrDefault(key, Map.of()).entrySet().iterator();
        same = true;
        length = 0;
        stage = Stage.TERMS;
    }

    private void appendTerm() {
        boolean old = retained.hasNext();
        if (!old && !extra.hasNext()) {
            // Compare while translating. Avoid a second traversal on the
            // final step, especially for dense rows with equal coefficients.
            shared.put(key, same && length == original.size() ? original : row.build(BigInteger.ZERO).terms());
            row = null;
            stage = Stage.KEYS;
            return;
        }
        budget.operation(PlanningBudget.Operation.SCAN, 0);
        var term = old ? retained.next() : extra.next();
        int coordinate = old ? mapped[term.getKey()] - 1 : term.getKey();
        if (coordinate < 0) return;
        row.add(coordinate, term.getValue());
        length++;
        if (same && !term.getValue().equals(original.get(coordinate))) same = false;
    }

    Map<K, Map<Integer, BigInteger>> result() {
        if (stage != Stage.DONE) throw new IllegalStateException("Partial donor match");
        return shared;
    }

    @Override public void close() {
        budget.release(memory);
        memory = 0;
    }
}
