// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import org.cgse.core.JitExecutionGraph.Material;
import org.cgse.core.JitExecutionGraph.Ring;
import org.cgse.core.JitExecutionGraph.Stage;
import org.cgse.core.JitIncidence.Port;
import org.cgse.core.JitShadowPlanner.Network;
import org.cgse.core.JitShadowPlanner.Route;

/** Project the port table into immutable critical-path priorities and the
 * independent chains used by the shadow planner. Does not select a plan. */
final class JitRouting<K> {
    private final GraphPlan<K> plan;
    private final String[] ids;
    private final JitIncidence<K> graph;
    private final boolean repeated;
    private final JitTopology topology;
    private final ArrayList<Ring<K>> rings = new ArrayList<>();
    private final Map<K, Material> materials;
    private Iterator<Map.Entry<K, Port>> ports;
    private Stage[] stages;
    private Route[] routes;
    private int[] heads, next, starts;
    private int channels, components, longest, rootDepth, pos, ordinal, linked, scan, first;
    private boolean uniform = true, forks;
    private long commonRuns;
    private int row = -1, region, depth, out, in, written, read, mark;
    private int[] inputs, outputs;
    private long peak;
    private boolean feedsJoin;
    private JitRingScan<K> loops;
    JitExecutionGraph<K> result;

    JitRouting(GraphPlan<K> plan, String[] ids, JitIncidence<K> graph, boolean repeated) {
        this.plan = plan;
        this.ids = ids;
        this.graph = graph;
        this.repeated = repeated;
        topology = new JitTopology(graph);
        materials = new HashMap<>(Math.min(ids.length, graph.ports.size()));
    }

    boolean step(PlanningBudget budget) {
        if (!graph.flat && stages != null && pos == 0 && stages.length < ids.length) {
            if (loops == null) loops = new JitRingScan<>(plan, graph.ports, rings);
            if (!loops.done()) return !loops.advance(budget);
        }
        // Read at most the current grant, and stop before switching to the
        // separate ring writer. Account even the last, incomplete batch.
        int limit = budget == null ? Integer.MAX_VALUE : budget.scanBatch(Math.max(1, ids.length));
        int used = 0;
        try {
            if (stages == null) {
                while (used < limit) {
                    used++;
                    if (topology.step()) {
                        pos = topology.ordered;
                        stages = new Stage[topology.stages];
                        // No competing routes on a single chain.
                        if (repeated && !topology.singlePath()) routes = new Route[stages.length];
                        break;
                    }
                }
            } else if (pos != 0) {
                while (pos != 0 && used < limit) {
                    used++;
                    route();
                }
            } else {
                while (used < limit) {
                    if (ports != null && budget != null) budget.checkpoint();
                    used++;
                    if (assemble()) return true;
                }
            }
            return false;
        } finally {
            if (budget != null) budget.recordCacheScans(used);
        }
    }

    private boolean assemble() {
        if (routes != null && longest < routes.length && channels != 0 && next == null) {
            next = new int[stages.length];
            heads = new int[ids.length];
        } else if (next != null && linked < stages.length) {
            var stage = stages[linked++];
            int component = stage.region();
            if (heads[component] == 0) components++;
            next[stage.ordinal()] = heads[component] - 1;
            heads[component] = stage.ordinal() + 1;
        } else if (next != null && starts == null) {
            starts = new int[components];
        } else if (starts != null && first < components) {
            int head = heads[scan++];
            if (head != 0) starts[first++] = head - 1;
        } else {
            if (ports == null) ports = graph.ports.entrySet().iterator();
            if (ports.hasNext()) material(ports.next());
            else {
                Network network = starts == null ? null : new Network(routes, channels, uniform, starts, next);
                result = new JitExecutionGraph<>(Arrays.asList(stages), materials, forks, rings, ids.length, network);
                return true;
            }
        }
        return false;
    }

    private void material(Map.Entry<K, Port> entry) {
        Port p = entry.getValue();
        if (p.region >= 0) {
            materials.put(entry.getKey(), new Material(p.region, p.sources == 1, p.users > 1,
                    JitIndexBuild.headroom(p.produced)));
            forks |= p.users > 1;
        } else if (p.sources == 1) materials.put(entry.getKey(), JitExecutionGraph.SINK);
    }

    private void route() {
        if (row == -1) {
            int i = topology.order[pos - 1];
            region = graph.regions.find(i);
            if (topology.coupled[region]) {
                pos--;
                return;
            }
            row = i;
            depth = 1;
            in = mark = written = read = 0;
            out = graph.split[row];
            feedsJoin = false;
            peak = graph.repetitions[i];
            if (commonRuns == 0) commonRuns = peak;
            uniform &= commonRuns == peak;
            if (routes != null) {
                inputs = new int[out];
                outputs = new int[graph.end[row] - out];
            }
        } else if (out < graph.end[row]) {
            Port p = graph.links[row][out++];
            if (p.conserved || p.users == 0) return;
            p.region = region;
            feedsJoin |= p.feedsJoin;
            depth = Math.max(depth, p.depth + 1);
            peak = Math.max(peak, p.peak);
            if (routes != null) outputs[written++] = p.channel;
            uniform &= p.users == 1 && p.sources == 1;
        } else if (in < graph.split[row]) {
            Port p = graph.links[row][in++];
            if (p.conserved || p.sources == 0) return;
            if (routes != null) {
                if (p.channel == -1) p.channel = channels++;
                inputs[read++] = p.channel;
                feedsJoin |= read > 1;
            }
            p.depth = Math.max(p.depth, depth);
            p.peak = Math.max(p.peak, peak);
        } else if (routes != null && feedsJoin && mark < graph.split[row]) {
            graph.links[row][mark++].feedsJoin = true;
        } else {
            if (read == 0 && rootDepth == 0) rootDepth = depth;
            uniform &= read <= 1 && written <= 1 && (read != 0 || depth == rootDepth);
            stages[stages.length - ordinal - 1] = new Stage(ids[row], region, depth, repeated ? ordinal : -1,
                    JitShadowPlanner.plus(depth - 1L, peak));
            if (routes != null)
                routes[ordinal] = new Route(inputs, read, outputs, written, graph.repetitions[row], feedsJoin);
            longest = Math.max(longest, depth);
            ordinal++;
            row = -1;
            pos--;
        }
    }
}
