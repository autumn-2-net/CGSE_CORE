// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.cgse.core.JitExecutionGraph.Ring;
import org.cgse.core.JitExecutionGraph.Stage;
import org.cgse.core.JitIncidence.Port;

/** A closed marked graph has one private token arc between adjacent stages.
 * Check even wide batches one key at a time. The word itself never changes. */
final class JitRingScan<K> {
    private final GraphPlan<K> plan;
    private final Map<K, Port> ports;
    private final List<Ring<K>> rings;
    private final Iterator<PlanStep> roots;
    private PlanStep.Repeat word;
    private List<PlanStep> body;
    private List<Stage> stages;
    private List<K> inputs;
    private Set<String> seen;
    private Iterator<K> keys;
    private GraphRecipe<K> recipe;
    private K token;
    private int at;

    JitRingScan(GraphPlan<K> plan, Map<K, Port> ports, List<Ring<K>> rings) {
        this.plan = plan;
        this.ports = ports;
        this.rings = rings;
        roots = (plan.steps() instanceof PlanStep.Sequence seq ? seq.children() : List.of(plan.steps())).iterator();
    }

    boolean done() { return word == null && !roots.hasNext(); }

    /** False only if the planner has no remaining preparation credit. */
    boolean advance(PlanningBudget budget) {
        if (word == null) {
            if (budget != null && !budget.tryCacheScan(1)) return false;
            if (roots.next() instanceof PlanStep.Repeat loop && loop.times() > 1 &&
                    loop.body() instanceof PlanStep.Sequence sequence) {
                body = sequence.children();
                if (body.size() > 1 && body.size() <= plan.knownPatternTimes().size()) {
                    word = loop;
                    stages = new ArrayList<>();
                    inputs = new ArrayList<>();
                    seen = new HashSet<>();
                    keys = null;
                    at = 0;
                }
            }
        } else if (stages.size() < body.size() && keys == null) {
            if (budget != null && !budget.tryCacheScan(1)) return false;
            if (body.get(stages.size()) instanceof PlanStep.Batch batch && batch.runs() == 1 &&
                    BigInteger.valueOf(word.times()).equals(plan.knownPatternTimes().get(batch.recipe())) &&
                    seen.add(batch.recipe())) {
                recipe = plan.recipes().get(batch.recipe());
                keys = recipe.inputs().keySet().iterator();
                token = null;
            } else word = null;
        } else {
            if (budget != null) budget.cacheScan();
            if (stages.size() < body.size()) input();
            else output();
        }
        return true;
    }

    private void input() {
        if (keys.hasNext()) {
            K key = keys.next();
            var p = ports.get(key);
            if (p.conserved) return;
            if (p.reads) word = null;
            else if (p.writer >= 0) {
                if (token != null || p.users != 1 || p.sources != 1 ||
                        recipe.configurationInputs().containsKey(key)) word = null;
                else token = key;
            }
        } else if (token == null) word = null;
        else {
            inputs.add(token);
            int depth = body.size() - stages.size();
            stages.add(new Stage(((PlanStep.Batch) body.get(stages.size())).recipe(), -1, depth, -1, depth));
            keys = null;
        }
    }

    private void output() {
        if (keys == null) {
            recipe = plan.recipes().get(stages.get(at).recipe());
            int next = (at + 1) % body.size();
            token = inputs.get(next);
            var read = plan.recipes().get(stages.get(next).recipe()).inputs().get(token);
            if (!read.equals(recipe.executionOutputs().get(token))) word = null;
            else keys = recipe.executionOutputs().keySet().iterator();
        } else if (keys.hasNext()) {
            K key = keys.next();
            var p = ports.get(key);
            if (!p.conserved && p.users != 0 && !key.equals(token)) word = null;
        } else {
            keys = null;
            if (++at == body.size()) {
                rings.add(new Ring<>(word, Collections.unmodifiableList(stages), Collections.unmodifiableList(inputs)));
                word = null;
            }
        }
    }
}
