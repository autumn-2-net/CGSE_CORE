// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * The selected physical bindings of a verified plan, independent of its serial encoding.
 * Each material is one vertex, even when many recipes both produce and use it.
 * Never build the Cartesian product of its producers and consumers.
 */
final class JitExecutionGraph<K> {
    record Stage(String recipe, int region, int depth) {}
    record Ring<K>(PlanStep.Repeat word, List<Stage> stages, List<K> inputs) {}
    record Projection<K>(List<Stage> stages, PlanStep residual, List<Ring<K>> rings) {}

    private final List<Stage> stages;
    private final Map<K, Integer> buffers;
    private final Map<K, BigInteger> production;
    private final Set<K> singleSource;
    private final List<Ring<K>> rings;
    private final int selected;

    private JitExecutionGraph(List<Stage> stages, Map<K, Integer> buffers,
                              Map<K, BigInteger> production, Set<K> singleSource, List<Ring<K>> rings, int selected) {
        // Transfer the private builders. Rehashing all keys into compact
        // open-addressed tables can be quadratic for strided material ids.
        this.stages = Collections.unmodifiableList(stages);
        this.buffers = Collections.unmodifiableMap(buffers);
        this.production = Collections.unmodifiableMap(production);
        this.singleSource = Collections.unmodifiableSet(singleSource);
        this.rings = Collections.unmodifiableList(rings);
        this.selected = selected;
    }

    boolean singleSource(K key) { return singleSource.contains(key); }

    private static final class Port {
        final List<Integer> users = new ArrayList<>();
        int writer = -1, writers, sources, depth;
        boolean conserved = true, reads;
        BigInteger produced = BigInteger.ZERO;
    }

    private static final class Regions {
        final int[] roots;
        Regions(int n) {
            roots = new int[n];
            java.util.Arrays.fill(roots, -1);
        }
        int find(int i) {
            int r = i;
            while (roots[r] >= 0) r = roots[r];
            while (i != r) {
                int next = roots[i];
                roots[i] = r;
                i = next;
            }
            return r;
        }
        void join(int a, int b) {
            a = find(a);
            b = find(b);
            if (a == b) return;
            if (roots[a] > roots[b]) { int tmp = a; a = b; b = tmp; }
            roots[a] += roots[b];
            roots[b] = a;
        }
    }

    static <K> JitExecutionGraph<K> compile(GraphPlan<K> plan, PlanningBudget budget) {
        var counts = plan.patternTimesExact();
        long reserved = 0;
        try {
            if (budget != null) {
                long bytes = 256L * counts.size();
                if (!budget.tryCacheScan(counts.size()) || !budget.tryReserve(bytes)) return null;
                reserved = bytes;
            }
            var ids = new ArrayList<>(counts.keySet());
            var ports = new HashMap<K, Port>();
            var regions = new Regions(ids.size());
            for (int i = 0; i < ids.size(); i++) {
                var recipe = plan.recipes().get(ids.get(i));
                if (budget != null) {
                    int size = Math.addExact(recipe.inputs().size(), recipe.executionOutputs().size());
                    long bytes = 320L * size;
                    if (!budget.tryCacheScan(size) || !budget.tryReserve(bytes)) return null;
                    reserved += bytes;
                }
                for (var e : recipe.inputs().entrySet()) {
                    K key = e.getKey();
                    Port p = ports.computeIfAbsent(key, ignored -> new Port());
                    p.users.add(i);
                    long read = recipe.reusableInputs().getOrDefault(key, 0L);
                    p.reads |= read != 0;
                    // Only a pure read or an exact physical return is a conserved tool.
                    p.conserved &= read == e.getValue() && !recipe.executionOutputs().containsKey(key) ||
                            !recipe.configurationInputs().containsKey(key) &&
                                    e.getValue().equals(recipe.executionOutputs().get(key));
                }
                for (var e : recipe.executionOutputs().entrySet()) {
                    Port p = ports.computeIfAbsent(e.getKey(), ignored -> new Port());
                    p.conserved &= e.getValue().equals(recipe.inputs().get(e.getKey()));
                    p.produced = p.produced.add(counts.get(ids.get(i)).multiply(BigInteger.valueOf(e.getValue())));
                    p.writers++;
                    p.sources++;
                    p.writer = i;
                }
            }

            // Join all writers, including those encountered before the first reader.
            // One-way shared feeds and sinks need no barrier. A prefix cannot steal
            // the bill of a later consumer because all uses are already funded.
            int[] incoming = new int[ids.size()];
            for (int i = 0; i < ids.size(); i++) {
                var recipe = plan.recipes().get(ids.get(i));
                if (budget != null && (i & 127) == 0) budget.checkpoint();
                for (K key : recipe.executionOutputs().keySet()) {
                    var p = ports.get(key);
                    if (!p.conserved && !p.users.isEmpty()) regions.join(i, p.writer);
                }
                for (K key : recipe.inputs().keySet()) {
                    Port p = ports.get(key);
                    if (p.conserved) continue;
                    if (p.writers != 0) {
                        incoming[i]++;
                        regions.join(i, p.writer);
                    }
                    // Mixed read/consume arcs can reserve a token for a later use.
                    if (p.reads) incoming[i]++;
                }
            }
            var order = new ArrayList<Integer>();
            var singleSource = new HashSet<K>();
            ports.forEach((key, port) -> { if (port.writers == 1) singleSource.add(key); });
            for (int i = 0; i < ids.size(); i++) if (incoming[i] == 0) order.add(i);
            for (int pos = 0; pos < order.size(); pos++) {
                if (budget != null && (pos & 127) == 0) budget.checkpoint();
                for (K key : plan.recipes().get(ids.get(order.get(pos))).executionOutputs().keySet()) {
                    var p = ports.get(key);
                    if (!p.conserved && --p.writers == 0)
                        for (int user : p.users) if (--incoming[user] == 0) order.add(user);
                }
            }
            boolean[] coupled = new boolean[ids.size()];
            for (int i = 0; i < ids.size(); i++) if (incoming[i] != 0) coupled[regions.find(i)] = true;
            var buffers = new HashMap<K, Integer>();
            var production = new HashMap<K, BigInteger>();
            var stages = new ArrayList<Stage>();
            for (int pos = order.size() - 1; pos >= 0; pos--) {
                if (budget != null && (pos & 127) == 0) budget.checkpoint();
                int i = order.get(pos), region = regions.find(i);
                if (coupled[region]) continue;
                var recipe = plan.recipes().get(ids.get(i));
                int depth = 1;
                for (K key : recipe.executionOutputs().keySet()) {
                    var p = ports.get(key);
                    if (p.conserved || p.users.isEmpty()) continue;
                    buffers.put(key, region);
                    production.put(key, p.produced);
                    depth = Math.max(depth, p.depth + 1);
                }
                for (K key : recipe.inputs().keySet()) {
                    var p = ports.get(key);
                    p.depth = Math.max(p.depth, depth);
                }
                stages.add(new Stage(ids.get(i), region, depth));
            }
            Collections.reverse(stages);
            var rings = new ArrayList<Ring<K>>();
            if (stages.size() < ids.size()) {
                var roots = plan.steps() instanceof PlanStep.Sequence seq ? seq.children() : List.of(plan.steps());
                if (budget != null && !budget.tryCacheScan(roots.size())) return null;
                int pos = 0;
                for (var root : roots) {
                    if (budget != null && (pos++ & 127) == 0) budget.checkpoint();
                    if (root instanceof PlanStep.Repeat loop && loop.body() instanceof PlanStep.Sequence body) {
                        if (budget != null && !budget.tryCacheScan(body.children().size())) return null;
                        var ring = ring(plan, ports, loop, body, budget);
                        if (ring != null) rings.add(ring);
                    }
                }
            }
            return new JitExecutionGraph<>(stages, buffers, production, singleSource, rings, ids.size());
        } finally {
            if (reserved != 0) budget.release(reserved);
        }
    }

    /**
     * Safe regions are closed under all non-conserved two-way material dependencies.
     * Their topological residual stays executable even after partial grants. Recheck
     * headroom against live ownership on reload and after replacing a suffix.
     */
    Projection<K> project(PlanStep pending, Map<String, BigInteger> remaining,
                       Map<String, GraphRecipe<K>> recipes, ToLongFunction<K> forecast, boolean fresh) {
        if (stages.isEmpty() && rings.isEmpty()) return new Projection<>(List.of(), pending, List.of());
        var coupled = new HashSet<Integer>();
        Map<K, BigInteger> outputs = production;
        if (!fresh) {
            outputs = new HashMap<>();
            for (Stage stage : stages) {
                var count = remaining.get(stage.recipe);
                if (count == null) continue;
                for (var e : recipes.get(stage.recipe).executionOutputs().entrySet())
                    if (buffers.containsKey(e.getKey()))
                        outputs.merge(e.getKey(), count.multiply(BigInteger.valueOf(e.getValue())), BigInteger::add);
            }
        }
        for (var entry : outputs.entrySet()) {
            if (entry.getValue().compareTo(BigInteger.valueOf(Long.MAX_VALUE - forecast.applyAsLong(entry.getKey()))) > 0)
                coupled.add(buffers.get(entry.getKey()));
        }
        if (coupled.isEmpty() && stages.size() == selected) return new Projection<>(stages, null, List.of());
        var lifted = new HashSet<String>();
        var pipelines = new ArrayList<Ring<K>>();
        for (var ring : rings) {
            if (!funded(ring, remaining, recipes, forecast)) continue;
            pipelines.add(ring);
            if (!fresh) for (var stage : ring.stages) lifted.add(stage.recipe);
        }
        var safe = new ArrayList<Stage>();
        for (Stage stage : stages) if (!coupled.contains(stage.region) && remaining.containsKey(stage.recipe)) {
            lifted.add(stage.recipe);
            safe.add(stage);
        }
        if (lifted.isEmpty()) return new Projection<>(List.of(), pending, pipelines);
        return new Projection<>(safe, lifted.containsAll(remaining.keySet()) ? null : without(pending, lifted), pipelines);
    }

    // A closed marked graph has a private token between adjacent stages.
    // Other ports must be globally one-way or conserved. No competing use,
    // configuration charge on a feedback arc, or hidden source is admissible.
    private static <K> Ring<K> ring(GraphPlan<K> plan, Map<K, Port> ports, PlanStep.Repeat word,
                                    PlanStep.Sequence body, PlanningBudget budget) {
        int n = body.children().size();
        if (n < 2 || word.times() <= 1 || n > plan.patternTimesExact().size()) return null;
        var stages = new ArrayList<Stage>();
        var inputs = new ArrayList<K>();
        var seen = new HashSet<String>();
        for (int i = 0; i < n; i++) {
            if (budget != null && (i & 127) == 0) budget.checkpoint();
            if (!(body.children().get(i) instanceof PlanStep.Batch b) || b.runs() != 1 ||
                    !BigInteger.valueOf(word.times()).equals(plan.patternTimesExact().get(b.recipe())) ||
                    !seen.add(b.recipe())) return null;
            var r = plan.recipes().get(b.recipe());
            K token = null;
            for (K key : r.inputs().keySet()) {
                var p = ports.get(key);
                if (p.conserved) continue;
                if (p.reads) return null;
                if (p.writer < 0) continue;
                if (token != null || p.users.size() != 1 || p.sources != 1 ||
                        r.configurationInputs().containsKey(key)) return null;
                token = key;
            }
            if (token == null) return null;
            inputs.add(token);
            stages.add(new Stage(b.recipe(), -1, n - i));
        }
        for (int i = 0; i < n; i++) {
            var r = plan.recipes().get(stages.get(i).recipe);
            int next = (i + 1) % n;
            K key = inputs.get(next);
            if (!plan.recipes().get(stages.get(next).recipe).inputs().get(key).equals(r.executionOutputs().get(key)))
                return null;
            for (K output : r.executionOutputs().keySet()) {
                var p = ports.get(output);
                if (!p.conserved && !p.users.isEmpty() && !output.equals(key)) return null;
            }
        }
        return new Ring<>(word, List.copyOf(stages), List.copyOf(inputs));
    }

    private static <K> boolean funded(Ring<K> ring, Map<String, BigInteger> remaining,
                                      Map<String, GraphRecipe<K>> recipes, ToLongFunction<K> forecast) {
        // Each directed arc carries the same number of token units with
        // possibly different physical amounts. Bound the worst concentration.
        long previous = 0, tokens = 0, capacity = Long.MAX_VALUE;
        long first = remaining.getOrDefault(ring.stages.get(0).recipe, BigInteger.ZERO).longValueExact();
        for (int i = 0; i < ring.stages.size(); i++) {
            var id = ring.stages.get(i).recipe;
            var key = ring.inputs.get(i);
            long unit = recipes.get(id).inputs().get(key);
            long stock = forecast.applyAsLong(key);
            long count = remaining.getOrDefault(id, BigInteger.ZERO).longValueExact();
            if (i > 0 && (count < previous || stock / unit != count - previous)) return false;
            previous = count;
            capacity = Math.min(capacity, (Long.MAX_VALUE - stock % unit) / unit);
            if (stock / unit > capacity - tokens) return false;
            tokens += stock / unit;
        }
        return previous > 0 && (first == 0 || tokens > 0);
    }

    // Copy each structural node at most once. Preserve shared subprograms and
    // repeat counts even for a mixture of opaque feedback and independent DAGs.
    private static PlanStep without(PlanStep root, Set<String> removed) {
        var done = new IdentityHashMap<PlanStep, PlanStep>();
        var stack = new ArrayDeque<PlanStep>();
        stack.push(root);
        while (!stack.isEmpty()) {
            var step = stack.peek();
            if (done.containsKey(step)) { stack.pop(); continue; }
            if (step instanceof PlanStep.Batch b) {
                done.put(step, removed.contains(b.recipe()) ? null : b);
            } else if (step instanceof PlanStep.Repeat r) {
                if (!done.containsKey(r.body())) { stack.push(r.body()); continue; }
                var next = done.get(r.body());
                done.put(step, next == null ? null : next == r.body() ? r : new PlanStep.Repeat(next, r.times()));
            } else {
                var children = ((PlanStep.Sequence) step).children();
                for (var child : children) if (!done.containsKey(child)) stack.push(child);
                if (stack.peek() != step) continue;
                var parts = new ArrayList<PlanStep>();
                boolean changed = false;
                for (var child : children) {
                    var next = done.get(child);
                    if (next != null) parts.add(next);
                    changed |= next != child;
                }
                done.put(step, !changed ? step : parts.isEmpty() ? null :
                        parts.size() == 1 ? parts.get(0) : new PlanStep.Sequence(parts));
            }
            stack.pop();
        }
        return done.get(root);
    }
}
