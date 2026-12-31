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
    /** Only issued for a flat batch fold (no multi-stage repeat body).
     * Distinct recipe ports. Ordered means every written key is written
     * once before any consumption. In a path every operation also has a
     * single output and only its successor consumes it. See SummaryComputation. */
    record Shape(long ports, long writes, boolean ordered, boolean path) {}

    record Stage(String recipe, int region, int depth, int ordinal, long priority) {}
    record Ring<K>(PlanStep.Repeat word, List<Stage> stages, List<K> inputs) {}
    record Projection<K>(List<Stage> stages, PlanStep residual, Map<String, BigInteger> residualCounts,
                         List<Ring<K>> rings,
                         JitShadowPlanner.Network network) {}

    private final List<Stage> stages;
    // Largest occupancy that still leaves room for every planned output.
    // A negative value means even an empty buffer cannot cover the peak.
    record Material(int region, boolean unique, boolean shared, long headroom) {}
    static final Material SINK = new Material(-1, true, false, 0);
    private final Map<K, Material> materials;
    private final boolean forks;
    private final List<Ring<K>> rings;
    final JitShadowPlanner.Network network;
    private final int selected;

    // Take ownership of the completed arrays and tables, never of incidence
    // or its temporary user lists. All builders retire before publication.
    JitExecutionGraph(List<Stage> stages, Map<K, Material> materials, boolean forks,
                      List<Ring<K>> rings, int selected, JitShadowPlanner.Network network) {
        this.stages = Collections.unmodifiableList(stages);
        this.materials = materials;
        this.forks = forks;
        this.rings = Collections.unmodifiableList(rings);
        this.selected = selected;
        this.network = network;
    }

    boolean singleSource(K key) {
        var material = materials.get(key);
        return material != null && material.unique;
    }

    boolean sharedFeed(K key) {
        var material = materials.get(key);
        return material != null && material.shared;
    }

    private boolean buffered(K key) {
        var material = materials.get(key);
        return material != null && material.region >= 0;
    }

    boolean hasForks() { return forks; }

    /**
     * Safe regions are closed under all non-conserved two-way material dependencies.
     * Their topological residual stays executable even after partial grants. Recheck
     * headroom against live ownership on reload and after replacing a suffix.
     */
    Projection<K> project(PlanStep pending, Map<String, BigInteger> remaining,
                       Map<String, GraphRecipe<K>> recipes, ToLongFunction<K> forecast, boolean fresh) {
        if (stages.isEmpty() && rings.isEmpty()) return new Projection<>(List.of(), pending, remaining, List.of(), null);
        var coupled = new HashSet<Integer>();
        if (fresh) {
            for (var e : materials.entrySet()) {
                var p = e.getValue();
                if (p.region < 0) continue;
                long occupied = forecast.applyAsLong(e.getKey());
                if (occupied < 0 || occupied > p.headroom) coupled.add(p.region);
            }
        } else {
            var outputs = new HashMap<K, BigInteger>();
            for (Stage stage : stages) {
                var count = remaining.get(stage.recipe);
                if (count == null || count.signum() == 0) continue;
                for (var e : recipes.get(stage.recipe).executionOutputs().entrySet())
                    if (buffered(e.getKey()))
                        outputs.merge(e.getKey(), count.multiply(BigInteger.valueOf(e.getValue())), BigInteger::add);
            }
            for (var entry : outputs.entrySet()) {
                if (entry.getValue().compareTo(BigInteger.valueOf(Long.MAX_VALUE - forecast.applyAsLong(entry.getKey()))) > 0)
                    coupled.add(materials.get(entry.getKey()).region);
            }
        }
        if (fresh && coupled.isEmpty() && stages.size() == selected) return new Projection<>(stages, null, Map.of(), List.of(), network);
        var lifted = new HashSet<String>();
        var pipelines = new ArrayList<Ring<K>>();
        for (var ring : rings) {
            if (!funded(ring, remaining, recipes, forecast)) continue;
            pipelines.add(ring);
            if (!fresh) for (var stage : ring.stages) lifted.add(stage.recipe);
        }
        var safe = new ArrayList<Stage>();
        for (Stage stage : stages) if (!coupled.contains(stage.region) &&
                remaining.getOrDefault(stage.recipe, BigInteger.ZERO).signum() > 0) {
            lifted.add(stage.recipe);
            safe.add(stage);
        }
        if (lifted.isEmpty()) return new Projection<>(List.of(), pending, remaining, pipelines, null);
        var projected = fresh && safe.size() == stages.size() ? network : rankRemaining(safe, remaining, recipes);
        if (lifted.containsAll(remaining.keySet()))
            return new Projection<>(safe, null, Map.of(), pipelines, projected);
        // Projection drops whole bindings. Filter the already verified
        // counts in the same first-occurrence order as the pending word.
        var counts = new java.util.LinkedHashMap<String, BigInteger>();
        remaining.forEach((id, n) -> {
            if (!lifted.contains(id)) counts.put(id, n);
        });
        return new Projection<>(safe, without(pending, lifted), counts, pipelines, projected);
    }

    private static final class Rank {
        int depth;
        long peak;
    }

    /** Reuse the published topological order. A restored job has no timing samples,
     * and both its initial queue and its first worker pass must price only unpaid runs. */
    private JitShadowPlanner.Network rankRemaining(List<Stage> live, Map<String, BigInteger> remaining,
                                                   Map<String, GraphRecipe<K>> recipes) {
        if (live.isEmpty()) return null;
        if (network == null) {
            // Single waves, isolated bindings and unbranched chains have no worker index.
            var downstream = new HashMap<K, Rank>();
            for (int i = live.size() - 1; i >= 0; i--) {
                var stage = live.get(i);
                var recipe = recipes.get(stage.recipe);
                int depth = 1;
                long peak = ExactAmounts.capped(remaining.get(stage.recipe));
                for (K key : recipe.executionOutputs().keySet()) {
                    var next = downstream.get(key);
                    if (next == null) continue;
                    depth = Math.max(depth, next.depth + 1);
                    peak = Math.max(peak, next.peak);
                }
                live.set(i, new Stage(stage.recipe, stage.region, depth, -1, JitShadowPlanner.plus(depth - 1L, peak)));
                for (K key : recipe.inputs().keySet()) if (buffered(key)) {
                    var rank = downstream.computeIfAbsent(key, ignored -> new Rank());
                    rank.depth = Math.max(rank.depth, depth);
                    rank.peak = Math.max(rank.peak, peak);
                }
            }
            return null;
        }

        // A producer may remain after its consumer has finished from initial stock,
        // or a consumer may still be spending the last producer's return. Drop both
        // dangling ends so no obsolete channel participates in a maximum or a join.
        int[] channel = new int[network.channels()];
        for (var stage : live) {
            var route = network.routes()[stage.ordinal];
            for (int i = 0; i < route.read(); i++) channel[route.inputs()[i]] |= 1;
            for (int i = 0; i < route.written(); i++) channel[route.outputs()[i]] |= 2;
        }
        int channels = 0;
        for (int i = 0; i < channel.length; i++) channel[i] = channel[i] == 3 ? channels++ : -1;
        int[] depths = new int[channels];
        long[] peaks = new long[channels];
        boolean[] joins = new boolean[channels];
        var routes = new JitShadowPlanner.Route[live.size()];
        int[] ordinal = new int[network.routes().length];
        java.util.Arrays.fill(ordinal, -1);
        boolean uniform = true, repeated = false;
        long common = 0, reads = 0, writes = 0;
        int longest = 0, rootDepth = 0;
        for (int i = live.size() - 1; i >= 0; i--) {
            var stage = live.get(i);
            var route = network.routes()[stage.ordinal];
            int index = routes.length - i - 1;
            ordinal[stage.ordinal] = index;
            var inputs = channels(route.inputs(), route.read(), channel);
            var outputs = channels(route.outputs(), route.written(), channel);
            long runs = ExactAmounts.capped(remaining.get(stage.recipe)), peak = runs;
            int depth = 1;
            boolean join = inputs.length > 1;
            for (int key : outputs) {
                depth = Math.max(depth, depths[key] + 1);
                peak = Math.max(peak, peaks[key]);
                join |= joins[key];
            }
            for (int key : inputs) {
                depths[key] = Math.max(depths[key], depth);
                peaks[key] = Math.max(peaks[key], peak);
                joins[key] |= join;
            }
            if (inputs.length == 0 && rootDepth == 0) rootDepth = depth;
            if (common == 0) common = runs;
            reads += inputs.length;
            writes += outputs.length;
            uniform &= common == runs && inputs.length <= 1 && outputs.length <= 1 &&
                    (inputs.length != 0 || rootDepth == depth);
            repeated |= runs > 1;
            longest = Math.max(longest, depth);
            live.set(i, new Stage(stage.recipe, stage.region, depth, index, JitShadowPlanner.plus(depth - 1L, peak)));
            routes[index] = inputs == route.inputs() && outputs == route.outputs() && runs == route.runs() &&
                    join == route.feedsJoin() ? route :
                    new JitShadowPlanner.Route(inputs, inputs.length, outputs, outputs.length, runs, join);
        }
        if (!repeated || channels == 0 || longest == routes.length) return null;
        // Each retained channel has at least one reader and writer. Any excess
        // indicates a fork or merge, even when every route has just one port.
        uniform &= reads == channels && writes == channels;
        if (live.size() == stages.size())
            return new JitShadowPlanner.Network(routes, channels, uniform, network.starts(), network.next());

        // Compact the original disjoint component chains in their original order.
        int[] starts = new int[network.starts().length], next = new int[routes.length];
        int n = 0;
        for (int head : network.starts()) {
            int previous = -1;
            for (int i = head; i >= 0; i = network.next()[i]) {
                if (ordinal[i] < 0) continue;
                if (previous < 0) starts[n++] = ordinal[i];
                else next[previous] = ordinal[i];
                previous = ordinal[i];
            }
            if (previous >= 0) next[previous] = -1;
        }
        return new JitShadowPlanner.Network(routes, channels, uniform, java.util.Arrays.copyOf(starts, n), next);
    }

    private static int[] channels(int[] keys, int count, int[] mapping) {
        int kept = 0;
        boolean unchanged = count == keys.length;
        for (int i = 0; i < count; i++) {
            int mapped = mapping[keys[i]];
            unchanged &= mapped == keys[i];
            if (mapped >= 0) kept++;
        }
        if (unchanged) return keys;
        int[] result = new int[kept];
        int index = 0;
        for (int i = 0; i < count; i++) {
            int mapped = mapping[keys[i]];
            if (mapped >= 0) result[index++] = mapped;
        }
        return result;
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
