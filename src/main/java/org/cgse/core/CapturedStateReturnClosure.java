// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Metered exact closure of the original return callbacks. Guaranteed-use
 * counts are lower bounds, so absence of feedback is checked on the graph. */
final class CapturedStateReturnClosure<K> implements AutoCloseable {
    private record Frame<K>(K state, Iterator<StateFamily<K>> rules) {}
    private static final class Node {
        long index = -1, low;
        boolean stacked, returned;
    }
    private final Map<StateFamily<K>, List<CapturedRecipe.Candidate<K>>> states;
    private final PlanningBudget budget;
    private final Iterator<List<CapturedRecipe.Candidate<K>>> rules;
    private Iterator<StateFamily<K>> certification;
    private Iterator<K> declaredTerminals;
    private Class<?> wearType;
    private boolean monotone;
    private Iterator<K> checkingProducts;
    private Match checking;
    private boolean isolationChecked, isolated;
    private Iterator<CapturedRecipe.Candidate<K>> transitions;
    private final Set<K> terminals = new HashSet<>(), cyclic = new HashSet<>();
    private final Deque<K> pending = new ArrayDeque<>();
    private final Deque<Frame<K>> frames = new ArrayDeque<>();
    private final Map<K, Node> nodes = new HashMap<>();
    private final Deque<K> component = new ArrayDeque<>();
    private long memory, nextIndex;
    private int frameSlots;
    private K componentRoot, firstMember;
    private boolean done, complete;

    CapturedStateReturnClosure(Map<StateFamily<K>, List<CapturedRecipe.Candidate<K>>> states,
                              PlanningBudget budget) {
        this.states = states; this.budget = budget; rules = states.values().iterator();
        certification = states.keySet().iterator();
    }

    boolean step() {
        if (done) return true;
        do {
            advance();
        } while (!done && budget.continueTurn());
        return done;
    }

    /** Inspect only the immutable family contracts. If certification fails the
     * caller may fill the existing transition lists before continuing step(). */
    boolean inspectContracts() {
        if (done || certification == null) return true;
        do {
            advance();
        } while (!done && certification != null && budget.continueTurn());
        return done || certification == null;
    }

    private void advance() {
        budget.compilationCharge(1);
        if (certification != null) {
            if (declaredTerminals != null && declaredTerminals.hasNext()) {
                K key = declaredTerminals.next();
                if (!terminals.contains(key) && reserve(48)) terminals.add(key);
                return;
            }
            declaredTerminals = null;
            if (!certification.hasNext()) {
                monotone = complete = done = true;
                return;
            }
            var rule = certification.next();
            var declared = rule.monotoneWearTerminals();
            if (declared == null || wearType != null && wearType != rule.getClass()) {
                // No inference from samples, IDs or decreasing capacities.
                certification = null;
                terminals.clear();
                return;
            }
            wearType = rule.getClass();
            declaredTerminals = declared.iterator();
        } else if (componentRoot != null) {
            K state = component.removeLast(); nodes.get(state).stacked = false;
            if (firstMember == null) firstMember = state;
            else {
                markCycle(firstMember); markCycle(state);
            }
            if (state.equals(componentRoot)) { componentRoot = firstMember = null; }
        } else if (transitions != null) {
            if (transitions.hasNext()) {
                var transition = transitions.next();
                remember(transition.stack().what(), true); rememberReturn(transition.remaining(), true);
            } else transitions = null;
        } else if (rules.hasNext()) transitions = rules.next().iterator();
        else {
            if (frames.isEmpty()) {
                if (pending.isEmpty()) { complete = done = true; return; }
                K next = pending.removeFirst();
                var root = nodes.get(next);
                if (root.index >= 0) return;
                enter(next, root);
                if (done) return;
            }
            var frame = frames.peekLast();
            if (!frame.rules().hasNext()) {
                frames.removeLast();
                var node = nodes.get(frame.state());
                if (!frames.isEmpty()) {
                    var parent = nodes.get(frames.peekLast().state()); parent.low = Math.min(parent.low, node.low);
                }
                if (node.low == node.index) {
                    if (component.peekLast().equals(frame.state())) {
                        // Ordinary wear is usually a long DAG of singleton
                        // components. Finish that constant-size case inline.
                        component.removeLast(); node.stacked = false;
                    } else componentRoot = frame.state();
                }
                return;
            }
            var rule = frame.rules().next();
            if (!rule.accepts(frame.state()) || rule.capacity(frame.state()) <= 0) return;
            K after = rule.nominalAfterOne(frame.state());
            var child = rememberReturn(after, false);
            if (child == null || after.equals(frame.state())) return;
            if (child.index < 0) enter(after, child);
            else if (child.stacked) {
                var node = nodes.get(frame.state()); node.low = Math.min(node.low, child.index);
            }
        }
    }

    // A declared state may be reached from another root before it is
    // dequeued. Discovery and return membership share the same node,
    // but Tarjan indices must follow DFS entry order, not discovery order.
    private Node remember(K state, boolean enqueue) {
        if (state == null || done) return null;
        var node = nodes.get(state);
        if (node != null) return node;
        if (!reserve(128)) return null;
        node = new Node();
        nodes.put(state, node);
        if (enqueue) pending.addLast(state);
        return node;
    }
    private Node rememberReturn(K state, boolean enqueue) {
        var node = remember(state, enqueue);
        if (node != null) node.returned = true;
        return node;
    }
    private void enter(K state, Node node) {
        // A completed frame and its iterator can fund the next sibling.
        // The backing stacks remain charged at the peak traversal depth.
        if (frames.size() == frameSlots) {
            if (!reserve(128)) return;
            frameSlots++;
        }
        node.index = node.low = nextIndex++;
        node.stacked = true;
        component.addLast(state);
        frames.addLast(new Frame<>(state, states.keySet().iterator()));
    }
    private void markCycle(K key) {
        if (!cyclic.contains(key) && reserve(48)) cyclic.add(key);
    }
    private boolean reserve(long bytes) {
        if (!budget.tryReserve(bytes)) { done = true; return false; }
        memory += bytes; return true;
    }
    boolean complete() { return complete; }
    Iterator<K> cycles() { return cyclic.iterator(); }
    boolean monotone() { return monotone; }
    boolean isolated() { return isolated; }
    boolean checkingProduct() { return checking != null; }

    /** One independent query per consumer. Membership is taken from the
     * captured rules, never inferred from the observed graph or a family id. */
    final class Match {
        private final K key;
        private final Iterator<StateFamily<K>> rules = states.keySet().iterator();
        private boolean found;

        Match(K key) { this.key = key; }
        K key() { return key; }
        boolean found() { return found; }

        boolean step() {
            if (found) return true;
            while (rules.hasNext()) {
                budget.compilationCharge(1);
                if (rules.next().accepts(key)) { found = true; return true; }
                if (!budget.continueTurn()) break;
            }
            return !rules.hasNext();
        }
    }

    Match match(K key) { return new Match(key); }

    /** A manufacturing edge or ordinary return into any wear state invalidates
     * isolation. Inspect only after the common monotonicity certificate. */
    boolean inspectIsolation(Set<K> ordinaryProducts) {
        if (isolationChecked) return true;
        if (!monotone) { isolationChecked = true; return true; }
        if (checkingProducts == null) checkingProducts = ordinaryProducts.iterator();
        if (checking == null && checkingProducts.hasNext()) checking = match(checkingProducts.next());
        if (checking == null) isolated = true;
        else {
            if (!checking.step()) return false;
            boolean found = checking.found();
            checking = null;
            if (!found) return false;
        }
        checkingProducts = null;
        isolationChecked = true;
        return true;
    }

    // Monotone wear can also return unsampled intermediate states. In that
    // case a negative table lookup still needs a match against all rules.
    boolean recordedReturn(K key) {
        if (monotone) return terminals.contains(key);
        var node = nodes.get(key);
        return node != null && node.returned;
    }
    @Override public void close() {
        budget.release(memory); memory = 0;
        transitions = null; checkingProducts = null; checking = null; certification = null; declaredTerminals = null;
        componentRoot = firstMember = null;
        terminals.clear(); cyclic.clear(); pending.clear(); nodes.clear(); frames.clear(); component.clear();
    }
}
