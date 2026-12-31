// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/** One material vertex per selected key. Ordered inputs with no earlier
 * producer have no edge. Share incidence across all later index passes. */
final class JitIncidence<K> implements java.util.function.BiConsumer<K, Long> {
    static final class Port {
        // Chain ports have a single consumer. Allocate a spill array only
        // at a fork, retaining encounter order for stable topological ties.
        int users, first;
        int[] other;

        void addUser(int user) {
            if (users == 0) first = user;
            else {
                if (other == null) other = new int[3];
                else if (other.length == users - 1) other = java.util.Arrays.copyOf(other, users * 2 - 1);
                other[users - 1] = user;
            }
            users++;
        }

        int writer = -1, writers, sources, depth;
        int channel = -1, region = -1;
        long peak;
        boolean conserved = true, reads, feedsJoin;
        BigInteger produced = BigInteger.ZERO;
    }

    static final class Regions {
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

    final boolean flat;
    final Map<K, Port> ports;
    final Port[][] links;
    final int[] split, end;
    final long[] repetitions;
    final Regions regions;
    private final boolean ordered;
    private int index;
    private boolean input;
    private GraphRecipe<K> recipe;
    private BigInteger count;
    private Iterator<Map.Entry<K, Long>> entries;

    JitIncidence(int n, JitExecutionGraph.Shape shape) {
        flat = shape != null;
        ordered = flat && shape.ordered();
        ports = new HashMap<>(n);
        links = new Port[n][];
        split = new int[n];
        end = new int[n];
        repetitions = new long[n];
        regions = new Regions(n);
    }

    void begin(int i, GraphRecipe<K> rule, BigInteger runs, int size, boolean bulk) {
        index = i;
        recipe = rule;
        count = runs;
        repetitions[i] = ExactAmounts.capped(runs);
        links[i] = new Port[size];
        input = true;
        // A whole row fitting in the current grant can use the immutable
        // maps' allocation-free visitor. Both readers use the same binder.
        if (bulk) {
            rule.inputs().forEach(this);
            split[i] = end[i];
            input = false;
            rule.executionOutputs().forEach(this);
        } else entries = rule.inputs().entrySet().iterator();
    }

    boolean reading() {
        if (entries == null) return false;
        if (entries.hasNext()) return true;
        if (input) {
            split[index] = end[index];
            input = false;
            entries = recipe.executionOutputs().entrySet().iterator();
            if (entries.hasNext()) return true;
        }
        entries = null;
        return false;
    }

    void port() {
        var entry = entries.next();
        accept(entry.getKey(), entry.getValue());
    }

    @Override public void accept(K key, Long amount) {
        // In a first-writer word, a missing input port has no selected
        // producer. Raw stock never contributes an incidence edge.
        Port p = input && ordered ? ports.get(key) : ports.computeIfAbsent(key, ignored -> new Port());
        if (p == null) return;
        links[index][end[index]++] = p;
        // Even a non-conserved port can have read arcs on other
        // recipes. The per-recipe flag rules out only this binding.
        if (!recipe.hasInputReturns()) p.conserved = false;
        if (input) {
            p.addUser(index);
            if (!recipe.hasInputReturns()) return;
            long read = recipe.reusableInputs().getOrDefault(key, 0L);
            p.reads |= read != 0;
            // Only a pure read or an exact physical return is a conserved tool.
            p.conserved &= read == amount && !recipe.executionOutputs().containsKey(key) ||
                    !recipe.configurationInputs().containsKey(key) && amount.equals(recipe.executionOutputs().get(key));
        } else {
            if (p.conserved) p.conserved = amount.equals(recipe.inputs().get(key));
            p.produced = p.produced.add(amount == 1 ? count : count.multiply(BigInteger.valueOf(amount)));
            p.writers++;
            p.sources++;
            p.writer = index;
        }
    }
}
