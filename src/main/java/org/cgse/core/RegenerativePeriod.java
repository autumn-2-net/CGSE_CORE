// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Cut the output arcs of one firing and replenish its nonterminal
 * inputs in reverse topological order. A forward pass moves already
 * affordable batches ahead of that firing. Every moved batch is deducted
 * from the tail, so the exact same word can be proposed for every round.
 * An inconsistent rate, missing supplier or residual loop is a failed
 * proposal, never a cut. Real debits and prefix minima are checked later.
 */
final class RegenerativePeriod<K> implements AutoCloseable {
    private enum Pass { ORDER, PRICE, FRONT, BACK, ASSEMBLE }
    private static final class Lot<K> {
        final K product;
        final GraphRecipe<K> recipe;
        Iterator<Map.Entry<K, Long>> ports;
        long demand, runs, front, ready;
        boolean sorted;

        Lot(K product, GraphRecipe<K> recipe) {
            this.product = product;
            this.recipe = recipe;
            ports = recipe.inputs().entrySet().iterator();
        }
    }

    private final GraphCompiler<K> compiler;
    private final GraphCompiler.Compiled<K> graph;
    private final K target;
    private final long amount;
    private final Map<K, Long> stock;
    private final Set<K> external;
    private final boolean preserve, preview;
    private final PlanningBudget budget;
    private final long started;
    private final Lot<K> root;
    private final Map<K, Lot<K>> selected = new HashMap<>();
    private final ArrayDeque<Lot<K>> stack = new ArrayDeque<>();
    private final ArrayList<Lot<K>> order = new ArrayList<>();
    private final ArrayList<PlanStep> body = new ArrayList<>();
    private final Map<String, GraphRecipe<K>> bindings = new LinkedHashMap<>();
    private Pass pass = Pass.ORDER;
    private long bytes = 2048, repeats;
    private int cursor;
    private boolean paying;
    private AllocationSearch.Candidate<K> assembly;
    private RefillWitnessCheck<K> check;
    private GraphPlan<K> result;

    static <K> RegenerativePeriod<K> tryBegin(GraphCompiler<K> compiler, GraphCompiler.Compiled<K> graph,
            GraphRecipe<K> anchor, K target, long amount, Map<K, Long> stock, Set<K> external,
            boolean preserve, boolean preview, PlanningBudget budget, long started) {
        if (anchor == null || anchor.executionOutputs().getOrDefault(target, 0L) <= 1 ||
                !budget.tryReserveSpare(2048)) return null;
        try {
            return new RegenerativePeriod<>(compiler, graph, anchor, target, amount, stock, external,
                    preserve, preview, budget, started);
        } catch (RuntimeException | Error fault) {
            budget.release(2048);
            throw fault;
        }
    }

    private RegenerativePeriod(GraphCompiler<K> compiler, GraphCompiler.Compiled<K> graph, GraphRecipe<K> anchor,
            K target, long amount, Map<K, Long> stock, Set<K> external, boolean preserve,
            boolean preview, PlanningBudget budget, long started) {
        this.compiler = compiler;
        this.graph = graph;
        this.target = target;
        this.amount = amount;
        this.stock = stock;
        this.external = external;
        this.preserve = preserve;
        this.preview = preview;
        this.budget = budget;
        this.started = started;
        root = new Lot<>(target, anchor);
        selected.put(target, root);
        stack.push(root);
    }

    private boolean visit() {
        var top = stack.peek();
        if (!top.ports.hasNext()) {
            top.sorted = true;
            top.ports = null;
            order.add(stack.pop());
            if (stack.isEmpty()) {
                cursor = order.size() - 1;
                pass = Pass.PRICE;
            }
            return true;
        }
        var port = top.ports.next();
        K key = port.getKey();
        if (target.equals(key) || external.contains(key) ||
                port.getValue() <= top.recipe.outputs().getOrDefault(key, 0L)) return true;
        var known = selected.get(key);
        if (known != null) return known.sorted;
        var supplier = graph.selected().get(key);
        if (supplier == null) {
            var options = compiler.producers(key);
            if (options.isEmpty()) return true;
            supplier = options.get(0);
        }
        if (supplier.outputs().getOrDefault(key, 0L) <= supplier.inputs().getOrDefault(key, 0L)) return true;
        if (!budget.tryReserveSpare(608)) return false;
        bytes += 608;
        var nested = new Lot<>(key, supplier);
        selected.put(key, nested);
        stack.push(nested);
        return true;
    }

    private boolean price() {
        var lot = order.get(cursor);
        if (lot.ports == null) {
            var recipe = lot.recipe;
            long gain = recipe.outputs().get(lot.product) - recipe.inputs().getOrDefault(lot.product, 0L);
            lot.runs = lot == root ? 1 : 1 + (lot.demand - 1) / gain;
            lot.ports = recipe.inputs().entrySet().iterator();
            bindings.put(recipe.id(), recipe);
        }
        if (lot.ports.hasNext()) {
            var port = lot.ports.next();
            var next = selected.get(port.getKey());
            if (next == null) return true;
            long debit = port.getValue() - lot.recipe.outputs().getOrDefault(port.getKey(), 0L);
            if (debit <= 0) return true;
            if (lot.runs > (Long.MAX_VALUE - next.demand) / debit) return false;
            next.demand += debit * lot.runs;
        } else {
            lot.ready = stock.getOrDefault(lot.product, 0L)
                    - root.recipe.inputs().getOrDefault(lot.product, 0L);
            lot.ports = null;
            if (--cursor >= 0) return true;
            long gain = root.recipe.outputs().get(target) - root.demand;
            if (gain <= 0 || root.demand == 0) return false;
            repeats = 1 + (amount - 1) / gain;
            cursor = 0;
            pass = Pass.FRONT;
        }
        return true;
    }

    private void advance() {
        var lot = order.get(cursor);
        if (lot == root) {
            body.add(new PlanStep.Batch(root.recipe.id(), 1));
            cursor = 0;
            pass = Pass.BACK;
            return;
        }
        if (lot.ports == null) {
            lot.front = lot.runs;
            lot.ports = lot.recipe.inputs().entrySet().iterator();
        }
        // First cap the proposed lot by every input. Charge that final
        // count only, so a sibling can use any unspent shared intermediate.
        if (lot.front != 0 && lot.ports.hasNext()) {
            var port = lot.ports.next();
            K key = port.getKey();
            if (external.contains(key)) return;
            var source = selected.get(key);
            long held = source != null ? source.ready :
                    stock.getOrDefault(key, 0L) - root.recipe.inputs().getOrDefault(key, 0L);
            long debit = port.getValue() - lot.recipe.outputs().getOrDefault(key, 0L);
            if (paying) {
                if (source != null && debit > 0) source.ready -= debit * lot.front;
            } else if (held < port.getValue()) lot.front = 0;
            else if (debit > 0) lot.front = Math.min(lot.front, 1 + (held - port.getValue()) / debit);
            return;
        }
        if (!paying && lot.front > 0) {
            paying = true;
            lot.ports = lot.recipe.inputs().entrySet().iterator();
            body.add(new PlanStep.Batch(lot.recipe.id(), lot.front));
            long unit = lot.recipe.outputs().get(lot.product) - lot.recipe.inputs().getOrDefault(lot.product, 0L);
            // Credit only the chosen product. Ignore surplus beyond the
            // representable range and coproducts until exact verification.
            long room = Long.MAX_VALUE - Math.max(0, lot.ready);
            lot.ready += lot.front > room / unit ? room : unit * lot.front;
            return;
        }
        paying = false;
        cursor++;
    }

    boolean step() {
        if (check != null) {
            if (!check.reprice(assembly.plan)) return false;
            if (check.accepted()) {
                result = assembly.plan;
                if (check.netProduction(result)) result.markNetProductionVerified();
            }
            return true;
        }
        for (int i = 0; i < 32; i++) {
            budget.check();
            switch (pass) {
                case ORDER -> { if (!visit()) return true; }
                case PRICE -> { if (!price()) return true; }
                case FRONT -> advance();
                case BACK -> {
                    var lot = order.get(cursor++);
                    if (lot == root) {
                        PlanStep word = FrozenPlanSteps.owned(body);
                        if (repeats > 1) word = new PlanStep.Repeat(word, repeats);
                        assembly = new AllocationSearch.Candidate<>(word, bindings, target, amount, stock,
                                Map.of(), external, preserve, true, preview, budget, started)
                                .startupCatalog(compiler.verificationCatalog(), Set.of());
                        pass = Pass.ASSEMBLE;
                        return false;
                    }
                    if (lot.runs > lot.front) body.add(new PlanStep.Batch(lot.recipe.id(), lot.runs - lot.front));
                }
                case ASSEMBLE -> {
                    if (!assembly.step()) return false;
                    var plan = assembly.plan;
                    if (plan == null || !plan.feasible() && (!preview || plan.missingExact().size() != 1 ||
                            !plan.missingExact().containsValue(BigInteger.ONE))) return true;
                    check = new RefillWitnessCheck<>(compiler, stock, external, Map.of(), Set.of(), true, budget);
                    check.fromAssembly(assembly);
                    return false;
                }
            }
        }
        return false;
    }

    GraphPlan<K> result() { return result; }
    AllocationSearch.Candidate<K> assembly() { return assembly; }

    @Override
    public void close() {
        if (check != null) check.reset();
        if (assembly != null) assembly.close();
        budget.release(bytes);
        bytes = 0;
    }
}
