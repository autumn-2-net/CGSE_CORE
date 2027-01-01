// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongConsumer;

/** A private proposal index. Until construction finishes no partially
 * populated producer list can be used for demand allocation. */
final class CountDemandIndex<K> implements AutoCloseable {
    record Incidence(int row, BigInteger coefficient) {}
    private enum Stage { MEASURE, COLUMNS, OMIT, ROWS, READY, DECLINED }

    final List<List<Incidence>> columns = new ArrayList<>();
    final List<int[]> producers = new ArrayList<>();
    int[] netSources;
    int omittedColumn = -1;

    private final GraphCompiler<K> compiler;
    private final RecipeCountModel<K> model;
    private final K target;
    private final boolean force, structuralOnly;
    private final String omittedConversion;
    private final PlanningBudget budget;
    private Map<String, Integer> ids = new HashMap<>();
    private final int gross;
    private Stage stage = Stage.MEASURE;
    private long memory, entries;
    private int column, row, gain;
    private CountRefinedProjection.AtZero projection;
    private Iterator<GraphRecipe<K>> sources;
    private Iterator<Map.Entry<Integer, BigInteger>> terms;
    private int[] chosenAt, choices;
    private int size;

    CountDemandIndex(GraphCompiler<K> compiler, RecipeCountModel<K> model, K target, boolean force,
                     boolean structuralOnly, String omittedConversion) {
        this.compiler = compiler;
        this.model = model;
        this.target = target;
        this.force = force;
        this.structuralOnly = structuralOnly;
        this.omittedConversion = omittedConversion;
        budget = model.budget;
        // Gross output follows the material rows. A separate gain row is
        // present when the balance alone does not imply positive production.
        gross = model.rowKeys.size();
        gain = model.constraints.size() == gross + 2 ? gross + 1 : -1;
    }

    boolean step() { return step(null); }

    boolean step(LongConsumer await) {
        do {
            switch (stage) {
                case MEASURE -> {
                    long request = measure();
                    if (request != 0) {
                        if (await == null) stage = Stage.DECLINED;
                        else { await.accept(request); return false; }
                    }
                }
                case COLUMNS -> column();
                case OMIT -> omit();
                case ROWS -> row();
                case READY, DECLINED -> { return true; }
            }
        } while (!budget.yieldRequested());
        return false;
    }

    boolean ready() { return stage == Stage.READY; }

    private long measure() {
        if (row < model.constraints.size()) {
            budget.charge(1);
            var constraint = model.constraints.get(row++);
            entries += constraint.terms().size();
            if (constraint.upper().bitLength() > 1024) stage = Stage.DECLINED;
            return 0;
        }
        // Includes 1024-bit counts, 2048-bit deficits and incidence tables.
        long bytes = 4096L + 512L * ((long) model.recipes.size() + model.constraints.size());
        if (!structuralOnly) {
            if (entries > (Long.MAX_VALUE - bytes) / 640L) { stage = Stage.DECLINED; return 0; }
            bytes += 640L * entries;
        }
        if (!budget.tryReserve(bytes)) return bytes;
        memory = bytes;
        row = 0;
        stage = structuralOnly && omittedConversion == null ? Stage.READY : Stage.COLUMNS;
        return 0;
    }

    private void column() {
        if (column == model.recipes.size()) {
            if (structuralOnly) stage = Stage.READY;
            else {
                chosenAt = new int[column];
                stage = Stage.ROWS;
            }
            return;
        }
        budget.charge(1);
        var recipe = model.recipes.get(column);
        if (!structuralOnly) {
            ids.put(recipe.id(), column);
            columns.add(new ArrayList<>());
        }
        if (recipe.id().equals(omittedConversion)) {
            // Substitute zero only in this private terminal view. Untouched
            // rows and original column coordinates stay valid.
            model.rowTemplates = null;
            model.recoveryTemplates = null;
            omittedColumn = column;
            stage = Stage.OMIT;
        }
        column++;
    }

    private void omit() {
        if (projection != null) {
            if (!projection.step(budget)) return;
            model.constraints.set(row++, projection.result);
            projection = null;
        } else if (row < model.constraints.size()) {
            budget.charge(1);
            var source = model.constraints.get(row);
            if (!source.terms().containsKey(omittedColumn)) { row++; return; }
            long bytes = CountRefinedProjection.projectedBytes(source);
            if (!budget.tryReserveSpare(bytes)) { stage = Stage.DECLINED; return; }
            memory += bytes;
            projection = new CountRefinedProjection.AtZero(source, omittedColumn);
        } else {
            row = 0;
            stage = Stage.COLUMNS;
        }
    }

    private void row() {
        if (row == model.constraints.size()) {
            // Prefer positive net producers for gross output in the greedy
            // sweep only. The reversible allocator still sees every column.
            if (force && gain >= 0 && gross < producers.size()) {
                int[] positive = producers.get(gain);
                if (positive.length > 0 && positive.length < producers.get(gross).length) netSources = positive;
            }
            ids = null;
            chosenAt = null;
            stage = Stage.READY;
            return;
        }
        var constraint = model.constraints.get(row);
        if (terms == null) {
            budget.checkpoint();
            choices = new int[constraint.terms().size()];
            size = 0;
            terms = constraint.terms().entrySet().iterator();
            if (row < gross) {
                K key = model.rowKeys.get(row);
                if (force && gain < 0 && target.equals(key)) gain = row;
                sources = compiler.producers(key).iterator();
            }
        }
        if (sources != null && sources.hasNext()) {
            budget.charge(1);
            var id = ids.get(sources.next().id());
            if (id != null && constraint.terms().getOrDefault(id, BigInteger.ZERO).signum() < 0) choose(id);
        } else if (terms.hasNext()) {
            budget.charge(1);
            var term = terms.next();
            columns.get(term.getKey()).add(new Incidence(row, term.getValue()));
            if (term.getValue().signum() < 0) choose(term.getKey());
        } else {
            producers.add(size == choices.length ? choices : Arrays.copyOf(choices, size));
            choices = null;
            sources = null;
            terms = null;
            row++;
        }
    }

    private void choose(int id) {
        if (chosenAt[id] != row + 1) {
            chosenAt[id] = row + 1;
            choices[size++] = id;
        }
    }

    @Override public void close() {
        budget.release(memory);
        memory = 0;
    }
}
