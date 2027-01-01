// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import org.cgse.core.JitExecutionGraph.Material;
import org.cgse.core.JitExecutionGraph.Shape;
import org.cgse.core.JitExecutionGraph.Stage;

/**
 * Lazy runtime reconstruction and speculative publication use the same
 * read-only traversal of one fixed word. No stock queries or plan choices.
 * Only runtime reconstruction is mandatory. A planner spends preparation
 * credit on new entries and auxiliary service on reading the incidence.
 */
final class JitIndexBuild<K> implements AutoCloseable {
    /** Shared by annotations of the same word and binding table. No user
     * key callbacks under this monitor. Execution never waits for a planner. */
    static final class Slot<K> {
        private volatile JitExecutionGraph<K> value;
        private boolean preparing;

        private synchronized boolean claim() {
            if (preparing || value != null) return false;
            preparing = true;
            return true;
        }

        private synchronized void release() { preparing = false; }

        private synchronized void publish(JitExecutionGraph<K> graph) {
            if (value == null) value = graph;
        }

        JitExecutionGraph<K> load(GraphPlan<K> plan) {
            if (value == null) try (var index = new JitIndexBuild<>(plan, null)) {
                while (!index.step()) { /* no planner owner on restore */ }
            }
            return value;
        }
    }

    private final GraphPlan<K> plan;
    private final PlanningBudget budget;
    private final Slot<K> slot;
    private boolean opened, claimed, closed;
    private long reserved;
    private PlanCountComputation counter;
    private Map<String, BigInteger> counts;
    private Iterator<Map.Entry<String, BigInteger>> rows;
    private String[] ids;
    private int at;
    private boolean repeated;
    private JitIncidence<K> bindings;
    private JitRouting<K> routes;
    private Map<K, Material> materials;
    private Stage[] chain;
    private JitIncidence.Regions pathRegion;
    private long peak;

    JitIndexBuild(GraphPlan<K> plan, PlanningBudget budget) {
        this.plan = plan;
        this.budget = budget;
        slot = plan.jit;
    }

    boolean step() {
        if (closed) return true;
        boolean pending = false;
        try {
            pending = !advance();
            return !pending;
        } catch (PlanningBudget.Exhausted expired) {
            if (budget == null) throw expired;
            return true;
        } finally {
            if (!pending) close();
        }
    }

    private boolean advance() {
        do {
            if (!opened) {
                opened = true;
                if (budget != null) {
                    budget.cacheScan();
                    if (!plan.status().executable() || !(claimed = slot.claim())) return true;
                }
            } else if (slot.value != null) return true;
            else if (routes != null) return finishRoutes();
            else if (counts == null) {
                if (counter == null) {
                    if (budget != null) budget.cacheScan();
                    counts = plan.knownPatternTimes();
                    if (counts == null) counter = new PlanCountComputation(plan.steps());
                } else {
                    // step(null) advances exactly one program edge/frame.
                    if (!reserve(counter.nextIndexBytes() - reserved) || !write()) return true;
                    if (counter.step(null)) {
                        plan.retainCounts(counter);
                        counts = counter.result();
                        counter = null;
                        releaseScratch();
                    }
                }
            } else if (rows == null) {
                if (!openRows(plan.executionShape())) return true;
            } else if (chain != null) {
                if (pathBatch()) return true;
            } else if (bindings.reading()) {
                if (!write()) return true;
                bindings.port();
            } else if (rows.hasNext()) {
                if (!write()) return true;
                var entry = rows.next();
                String id = ids[at] = entry.getKey();
                var runs = entry.getValue();
                repeated |= runs.compareTo(BigInteger.ONE) > 0;
                var recipe = plan.recipes().get(id);
                int size = Math.addExact(recipe.inputs().size(), recipe.executionOutputs().size());
                if (!bindings.flat && !reserve(336L * size)) return true;
                // K.hashCode/equals can stop the request. Do not prepay a
                // row of user keys or continue past the key which stopped it.
                bindings.begin(at++, recipe, runs, size, budget == null);
            } else {
                routes = new JitRouting<>(plan, ids, bindings, repeated);
                return finishRoutes();
            }
        } while (budget == null || budget.continueTurn());
        return false;
    }

    private boolean finishRoutes() {
        while (!routes.step(budget)) if (budget != null && !budget.continueTurn()) return false;
        if (routes.result != null) publish(routes.result);
        return true;
    }

    private boolean openRows(Shape shape) {
        int n = counts.size();
        boolean path = shape != null && shape.path() && n > 0;
        long bytes = 352L * n;
        if (budget != null) {
            // Known shapes can decline before touching a single port. The
            // verified path uses only one output per row, never its raw inputs.
            long entries = n + (path ? n : shape == null ? 0 : shape.ports());
            if (entries > budget.remainingCachePreparationTicks() / PlanningBudget.Operation.SCAN.ticks) return false;
            if (!path && shape != null) bytes += shape.ordered()
                    ? 336L * shape.writes() + 64L * (shape.ports() - shape.writes()) : 336L * shape.ports();
        }
        if (!reserve(bytes)) return false;
        ids = new String[n];
        rows = counts.entrySet().iterator();
        if (path) {
            pathRegion = new JitIncidence.Regions(n);
            chain = new Stage[n];
            materials = new HashMap<>(n);
        } else bindings = new JitIncidence<>(n, shape);
        return true;
    }

    // In a certified chain the first-use order is the unique topological
    // order. Use the same region labels as rebuilding a save without a shape.
    private boolean pathBatch() {
        if (rows.hasNext()) {
            int count = ids.length - at;
            if (budget != null) {
                // Only immutable internal string ids are read in this pass.
                count = budget.scanBatch(count);
                if (!budget.tryCacheScan(count)) return true;
            }
            while (count-- > 0) {
                var entry = rows.next();
                ids[at] = entry.getKey();
                repeated |= entry.getValue().compareTo(BigInteger.ONE) > 0;
                if (at > 0) pathRegion.join(at, at - 1);
                at++;
            }
            return false;
        }
        if (!write()) return true;
        path(--at);
        if (at != 0) return false;
        publish(new JitExecutionGraph<>(Arrays.asList(chain), materials, false, List.of(), ids.length, null));
        return true;
    }

    private void path(int i) {
        String id = ids[i];
        var count = counts.get(id);
        peak = Math.max(peak, ExactAmounts.capped(count));
        int depth = ids.length - i;
        int region = pathRegion.find(i);
        chain[i] = new Stage(id, region, depth, repeated ? depth - 1 : -1, JitShadowPlanner.plus(depth - 1L, peak));
        var output = plan.recipes().get(id).executionOutputs().entrySet().iterator().next();
        Material material = JitExecutionGraph.SINK;
        if (depth > 1) {
            if (output.getValue() != 1) count = count.multiply(BigInteger.valueOf(output.getValue()));
            material = new Material(region, true, false, headroom(count));
        }
        materials.put(output.getKey(), material);
    }

    static long headroom(BigInteger produced) {
        return produced.bitLength() > 63 ? -1 : Long.MAX_VALUE - produced.longValue();
    }

    private void publish(JitExecutionGraph<K> graph) {
        if (budget != null) budget.checkpoint();
        slot.publish(graph);
    }

    private boolean write() {
        return budget == null || budget.tryCacheScan(1);
    }

    private boolean reserve(long bytes) {
        if (budget == null || bytes <= 0) return true;
        if (!budget.tryReserveSpare(bytes)) return false;
        reserved += bytes;
        return true;
    }

    private void releaseScratch() {
        if (reserved != 0) budget.release(reserved);
        reserved = 0;
    }

    @Override public void close() {
        closed = true;
        if (claimed) slot.release();
        claimed = false;
        releaseScratch();
    }
}
