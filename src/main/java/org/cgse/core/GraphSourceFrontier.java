// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One compiled domain's pending and visited producer choices. A rejected
 * assignment is repaired only on the decisions named in its proven conflict.
 * Suggestions from stock and coproduct scouts carry no negative authority.
 */
final class GraphSourceFrontier<K> implements AutoCloseable {
    static final String SCOUT = "graph.source_scout";

    private final CapturedBounds.Order<K> order;
    private final K target;
    private final PlanningBudget budget;
    private GraphCompiler<K> compiler;
    private final ArrayDeque<Map<K, Integer>> pending = new ArrayDeque<>();
    private final Set<Map<K, Integer>> seen = new HashSet<>();
    private final Set<Map<K, Integer>> queued = new HashSet<>();
    private long frontierMemory;
    private Map<K, Integer> choices;
    private boolean frontierTruncated;
    private InitialSources initialSources;
    private GraphSourceScout<K> sourceScout;
    private boolean sourceScoutTried;
    private GraphSourceOrder<K> alternativeOrder;
    private Iterator<K> alternatives;
    private boolean repairing;
    private K repair;
    private int ordinal, sourceCount;

    GraphSourceFrontier(CapturedBounds.Order<K> order, PlanningBudget budget) {
        this.order = order;
        this.target = order.target();
        this.budget = budget;
        pending.add(Map.of());
    }

    boolean empty() { return pending.isEmpty(); }
    boolean truncated() { return frontierTruncated; }
    int visited() { return seen.size(); }
    int queued() { return pending.size(); }
    boolean scouting() { return sourceScout != null || initialSources != null; }

    Map<K, Integer> select(GraphCompiler<K> domain) {
        if (compiler != null && compiler != domain) throw new IllegalStateException("Source domain changed");
        compiler = domain;
        budget.charge(1);
        choices = pending.removeFirst();
        queued.remove(choices);
        if (!seen.add(choices)) return null;
        if (seen.size() == 1 && !sourceScoutTried && initialSources == null &&
                compiler.producers(target).size() > 1 && budget.algorithmEnabled(SCOUT))
            initialSources = new InitialSources();
        return choices;
    }

    /** Reorder the same live assignment without reserving a second copy. */
    boolean prefer(Map<K, Integer> first) {
        queueChoice(first, true);
        if (!first.equals(pending.peekFirst())) return false;
        seen.remove(choices);
        queued.add(choices);
        pending.addLast(choices);
        return true;
    }

    void prepare(GraphCompiler.Compiled<K> graph, Map<K, Integer> core, GraphPlan<K> candidate,
                 GraphCompiler.Region<K> unresolvedRegion) {
        clearAlternativeOrder();
        repairing = core != null;
        alternatives = (repairing ? core.keySet() : graph.selected().keySet()).iterator();
        if (!repairing && candidate != null && (!candidate.missingExact().isEmpty() || unresolvedRegion != null)) {
            var region = candidate.missingExact().isEmpty() ? unresolvedRegion : null;
            alternativeOrder = new GraphSourceOrder<>(compiler, graph.selected(), candidate, region, budget);
        }
    }

    TaskState advanceAlternatives() {
        if (repairing) return advanceRepair();
        if (alternativeOrder != null) {
            if (!alternativeOrder.step()) return TaskState.RUNNABLE;
            K preferred = alternativeOrder.poll();
            if (preferred != null) {
                queueNext(preferred, true);
                return TaskState.RUNNABLE;
            }
            alternativeOrder.close();
            alternativeOrder = null;
        }
        if (!alternatives.hasNext()) return finishAlternatives();
        budget.charge(1);
        queueNext(alternatives.next(), false);
        return TaskState.RUNNABLE;
    }

    // A conflict only excludes one joint assignment. Lower ordinals remain
    // possible too. Keep both the key and ordinal cursors across a yield.
    private TaskState advanceRepair() {
        do {
            if (ordinal == sourceCount) {
                if (!alternatives.hasNext()) return finishAlternatives();
                budget.charge(1);
                repair = alternatives.next();
                ordinal = 0;
                sourceCount = compiler.producers(repair).size();
            } else {
                budget.charge(1);
                int index = ordinal++;
                if (index == choices.getOrDefault(repair, 0)) continue;
                queueChoice(GraphSourceChoices.changed(choices, repair, index), false);
                return TaskState.RUNNABLE;
            }
        } while (budget.continueTurn());
        return TaskState.RUNNABLE;
    }

    private TaskState finishAlternatives() {
        clearAlternativeOrder();
        scoutSources();
        return TaskState.FINISHED;
    }

    private void clearAlternativeOrder() {
        alternatives = null;
        repair = null;
        ordinal = sourceCount = 0;
        if (alternativeOrder != null) alternativeOrder.close();
        alternativeOrder = null;
    }

    void queueNext(K key, boolean preferred) {
        int next = choices.getOrDefault(key, 0) + 1;
        if (next < compiler.producers(key).size()) queueChoice(GraphSourceChoices.changed(choices, key, next), preferred);
    }

    /** A direct terminal-family hint may start the independent count task. */
    boolean advanceScout() {
        if (initialSources != null) {
            if (!initialSources.step()) return false;
            boolean coupled = initialSources.coupled;
            boolean direct = initialSources.direct;
            closeInitialSources();
            if (coupled) scoutSources();
            return !coupled && direct;
        }
        boolean complete = sourceScout.step();
        var proposal = sourceScout.poll();
        if (proposal != null) queueChoice(proposal, true);
        if (complete) closeScout();
        return false;
    }

    /** A coproduct dependency can justify an early whole-source scout.
     * Inspect the family alongside, never ahead of, the ordinary source. */
    private final class InitialSources {
        final List<GraphRecipe<K>> family = compiler.producers(target);
        final Map<K, GraphRecipe<K>> coproducts = new HashMap<>();
        GraphRecipe<K> current;
        Iterator<K> ports;
        int at;
        boolean inputs, coupled, direct, joint;
        boolean terminal = true;
        long memory;

        boolean step() {
            do {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (ports == null || !ports.hasNext()) {
                    if (at == family.size()) {
                        if (inputs) {
                            direct = terminal && joint;
                            return true;
                        }
                        // One-resource lots have a direct stock split. Do not
                        // race that split or reorder equivalent suppliers.
                        if (!joint && coproducts.isEmpty()) return true;
                        inputs = true;
                        at = 0;
                    }
                    current = family.get(at++);
                    joint |= current.inputs().size() > 1;
                    ports = (inputs ? current.inputs() : current.executionOutputs()).keySet().iterator();
                    continue;
                }
                K key = ports.next();
                if (inputs) {
                    // A closed raw-input family is already the full
                    // allocation problem, even without coproducts.
                    terminal &= compiler.producers(key).isEmpty();
                    if (!terminal && coproducts.isEmpty()) return true;
                    if (coproducts.containsKey(key) && coproducts.get(key) != current)
                        return coupled = true;
                } else if (!key.equals(target)) {
                    if (!coproducts.containsKey(key)) {
                        if (!budget.tryReserveSpare(96)) return true;
                        memory += 96;
                        coproducts.put(key, current);
                    } else if (coproducts.get(key) != current) coproducts.put(key, null);
                }
            } while (budget.continueTurn());
            return false;
        }
    }

    private void closeInitialSources() {
        if (initialSources == null) return;
        budget.release(initialSources.memory);
        initialSources = null;
    }

    private void scoutSources() {
        if (sourceScoutTried || !budget.algorithmEnabled(SCOUT)) return;
        closeInitialSources();
        sourceScoutTried = true;
        // One-at-a-time repairs can require thousands of intermediate graphs
        // when several stock-backed sources need to change together. These
        // assignments only propose candidates: the original frontier remains,
        // and every proposal uses the same cycle solve and exact verification.
        sourceScout = new GraphSourceScout<>(compiler, target, order.stock(), order.external(), order.required().keySet(), order.force(), budget);
    }

    private void closeScout() {
        closeInitialSources();
        if (sourceScout != null) sourceScout.close();
        sourceScout = null;
    }

    private void queueChoice(Map<K, Integer> changed, boolean preferred) {
        if (seen.contains(changed) || queued.contains(changed)) return;
        var retained = GraphSourceChoices.retain(changed);
        long bytes = retained.retainedBytes();
        if (!budget.tryReserve(bytes)) {
            frontierTruncated = true;
            return;
        }
        frontierMemory += bytes;
        queued.add(retained);
        if (preferred) pending.addFirst(retained);
        else pending.addLast(retained);
    }

    @Override public void close() {
        closeScout();
        clearAlternativeOrder();
        choices = null;
        pending.clear();
        queued.clear();
        seen.clear();
        budget.release(frontierMemory);
        frontierMemory = 0;
    }
}
