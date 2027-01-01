// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongConsumer;

/** Bounded explicit coverability with persistent sets, visibility and the DFS cycle proviso. */
final class ForwardCoverability<K> implements AutoCloseable {
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();

    private static final class Stop extends RuntimeException {
        final long bytes;

        Stop(long bytes) {
            super(null, null, false, false);
            this.bytes = bytes;
        }
    }

    private static final class Frame {

        final List<BigInteger> stock;
        final PlanStep edge;
        final Frame parent;
        BitSet todo;
        BitSet enabled = new BitSet();
        int action, coordinate;
        int goalCoordinate;
        boolean belowGoal;
        List<BigInteger> next;
        List<BigInteger> nextGroup;
        int groupCoordinate;

        Frame(List<BigInteger> stock, PlanStep edge, Frame parent) {
            this.stock = stock;
            this.edge = edge;
            this.parent = parent;
        }
    }

    private final List<K> keys;
    private final List<GraphRecipe<K>> recipes;
    private List<BackwardCoverability.Action<K>> actions;
    private final List<BigInteger> initial, goal;
    private Deque<Frame> stack = new ArrayDeque<>();
    private Set<List<BigInteger>> visited = new LinkedHashSet<>(), active = new HashSet<>();
    private final PlanningBudget budget;
    private final boolean reduce;
    private PartialOrder<K> order;
    private PartialOrder<K>.Closure closure;
    private BitSet proposed;
    private int inspecting;
    private BitSet[] requiredCoordinates;
    private int indexedAction, indexedCoordinate;
    private Map<K, Integer> positions = new HashMap<>();
    private final BitSet changing = new BitSet();
    private Iterator<Map.Entry<K, BigInteger>> entries;
    private boolean effects;
    private final BitSet increasing = new BitSet(), decreasing = new BitSet();
    private int dominanceCoordinate = -1;
    private Map<List<BigInteger>, BigInteger> covered = new HashMap<>();
    private List<BigInteger> initialGroup = new ArrayList<>();
    private int initialCoordinate;
    private boolean indexed;
    private boolean pendingSuccessor;
    private long dominated;
    private long work, memory, omitted, cycleExpansions;
    private CoverabilityBoundary<K> checking;
    private BackwardCoverability.Result result;
    private Frame previous;
    private List<PlanStep> path;
    private PlanStep witness;

    ForwardCoverability(List<GraphRecipe<K>> recipes, List<K> keys, List<BigInteger> initial, List<BigInteger> goal,
                        List<BackwardCoverability.Action<K>> actions, PlanningBudget budget) {
        this(recipes, keys, initial, goal, actions, budget, true);
    }

    ForwardCoverability(List<GraphRecipe<K>> recipes, List<K> keys, List<BigInteger> initial, List<BigInteger> goal,
                        List<BackwardCoverability.Action<K>> actions, PlanningBudget budget, boolean reduce) {
        this.recipes = recipes;
        this.keys = keys;
        this.initial = initial;
        this.goal = goal;
        this.reduce = reduce;
        this.budget = budget;
        if (recipes.stream().anyMatch(GraphRecipe::batchSensitiveInputs)) {
            result = BackwardCoverability.Result.UNKNOWN;
            return;
        }
        try {
            long bytes = indexBytes(keys.size(), actions.size());
            if (!budget.tryReserveSpare(bytes)) throw new Stop(bytes);
            memory += bytes;
            this.actions = List.copyOf(actions);
            requiredCoordinates = new BitSet[actions.size()];
            push(initial, -1);
        } catch (Stop stopped) {
            result = BackwardCoverability.Result.UNKNOWN;
        } catch (RuntimeException | Error failure) {
            // push() can be cancelled after the coordinate index was reserved.
            close();
            throw failure;
        }
    }

    boolean step() { return stepOrPark(null); }

    boolean stepOrPark(LongConsumer await) {
        if (result != null) return true;
        long before = budget.threadTicks();
        try {
            if (checking != null) return closeReachability();
            budget.checkpoint();
            if (!indexed && !indexRequirements()) return false;
            indexInitial();
            if (stack.isEmpty()) return closeReachability();
            Frame frame = stack.peek();
            while (!frame.belowGoal && frame.goalCoordinate < keys.size()) {
                charge();
                if (frame.stock.get(frame.goalCoordinate).compareTo(goal.get(frame.goalCoordinate)) < 0) frame.belowGoal = true;
                frame.goalCoordinate++;
                if (budget.yieldRequested()) return false;
            }
            if (!frame.belowGoal) return trace(frame);
            if (frame.todo == null) {
                if (frame.action >= 0 && !enabled(frame)) return false;
                frame.todo = !reduce || frame.enabled.cardinality() < 2 ? frame.enabled : persistent(frame);
                if (frame.todo == null) return false;
                proposed = null;
                frame.next = null;
            }
            int id = frame.todo.nextSetBit(0);
            if (id < 0) {
                stack.pop();
                active.remove(frame.stock);
                return false;
            }
            if (frame.next == null) frame.next = new ArrayList<>(keys.size());
            while (frame.next.size() < keys.size()) {
                charge();
                int k = frame.next.size();
                var delta = actions.get(id).summary().delta(keys.get(k));
                var held = frame.stock.get(k);
                frame.next.add(delta.signum() == 0 ? held : held.add(delta));
                if (budget.yieldRequested()) return false;
            }
            if (!pendingSuccessor && !visited.contains(frame.next)) {
                if (dominanceCoordinate < 0) pendingSuccessor = true;
                else {
                    if (frame.nextGroup == null) frame.nextGroup = new ArrayList<>(keys.size() - 1);
                    while (frame.groupCoordinate < keys.size()) {
                        charge();
                        int k = frame.groupCoordinate++;
                        if (k != dominanceCoordinate) frame.nextGroup.add(frame.next.get(k));
                    }
                    charge();
                    var maximum = covered.get(frame.nextGroup);
                    var value = frame.next.get(dominanceCoordinate);
                    if (maximum != null && maximum.compareTo(value) >= 0) dominated++;
                    else pendingSuccessor = true;
                }
            }
            if (pendingSuccessor) {
                // The current frame keeps the paid successor scratch.
                // No other edge can mutate this traversal while parked.
                frame.next = List.copyOf(frame.next);
                push(frame.next, id);
                if (dominanceCoordinate >= 0)
                    covered.put(List.copyOf(frame.nextGroup), frame.next.get(dominanceCoordinate));
                pendingSuccessor = false;
            }
            // Do not consume an edge until its successor has been retained.
            frame.todo.clear(id);
            frame.next = null;
            frame.nextGroup = null;
            frame.groupCoordinate = 0;
            return false;
        } catch (Stop stopped) {
            if (await != null && pendingSuccessor) {
                await.accept(stopped.bytes);
                return false;
            }
            return finish(BackwardCoverability.Result.UNKNOWN);
        } finally {
            work += charges.add(budget, before);
        }
    }

    private boolean trace(Frame frame) {
        if (path == null) {
            previous = frame;
            path = new ArrayList<>();
        }
        while (previous.edge != null) {
            charge();
            path.add(previous.edge);
            previous = previous.parent;
            if (budget.yieldRequested()) return false;
        }
        // Keep the original sequence root even for a single firing.
        witness = path.size() == 1 ? FrozenPlanSteps.owned(path) : FrozenPlanSteps.ownedReverse(path);
        path = null;
        previous = null;
        return finish(BackwardCoverability.Result.WITNESS);
    }

    private boolean indexRequirements() {
        while (indexedCoordinate < keys.size()) {
            charge();
            int k = indexedCoordinate++;
            if (positions.put(keys.get(k), k) != null) throw new IllegalArgumentException("Duplicate material");
            if (budget.yieldRequested()) return false;
        }
        while (indexedAction < actions.size()) {
            var summary = actions.get(indexedAction).summary();
            if (entries == null) {
                charge();
                requiredCoordinates[indexedAction] = new BitSet(keys.size());
                entries = summary.required().entrySet().iterator();
            }
            while (entries.hasNext()) {
                charge();
                var term = entries.next();
                Integer k = positions.get(term.getKey());
                int sign = term.getValue().signum();
                if (k != null && sign != 0) {
                    if (effects) {
                        changing.set(indexedAction);
                        if (sign > 0) increasing.set(k);
                        else decreasing.set(k);
                    } else if (sign > 0) requiredCoordinates[indexedAction].set(k);
                }
                if (budget.yieldRequested()) return false;
            }
            if (!effects) {
                effects = true;
                entries = summary.delta().entrySet().iterator();
            } else {
                effects = false;
                entries = null;
                indexedAction++;
                if (budget.yieldRequested()) return false;
            }
        }
        if (!reduce) positions.clear();
        // Equal control states with more of one consumable resource cover
        // states with less. Replay checks closure over all original actions.
        if (!reduce) {
            decreasing.andNot(increasing);
            dominanceCoordinate = decreasing.nextSetBit(0);
        }
        return indexed = true;
    }

    private void indexInitial() {
        if (dominanceCoordinate < 0 || initialCoordinate > keys.size()) return;
        while (initialCoordinate < keys.size()) {
            charge();
            int k = initialCoordinate++;
            if (k != dominanceCoordinate) initialGroup.add(initial.get(k));
        }
        charge();
        covered.put(List.copyOf(initialGroup), initial.get(dominanceCoordinate));
        initialCoordinate++;
    }

    private boolean enabled(Frame frame) {
        // A zero effect in all tracked coordinates cannot enable another
        // transition. The certificate still includes every original arc.
        while ((frame.action = changing.nextSetBit(frame.action)) >= 0) {
            int k = requiredCoordinates[frame.action].nextSetBit(frame.coordinate);
            charge();
            if (k < 0) {
                frame.enabled.set(frame.action++);
                frame.coordinate = 0;
            } else if (frame.stock.get(k).compareTo(actions.get(frame.action).summary().required(keys.get(k))) < 0) {
                frame.action++;
                frame.coordinate = 0;
            } else frame.coordinate = k + 1;
            if (budget.yieldRequested()) return false;
        }
        return true;
    }

    private BitSet persistent(Frame frame) {
        // Only the current frame is under consideration. No successor is
        // installed before the visibility and cycle checks have run to completion.
        if (proposed == null) {
            if (order == null) order = new PartialOrder<>(actions.size(), i -> actions.get(i).summary(), budget);
            if (closure == null) closure = order.new Closure(changing, frame.enabled, key -> {
                Integer k = positions.get(key);
                return k == null ? BigInteger.ZERO : frame.stock.get(k);
            }, Set.of());
            proposed = closure.step();
            if (proposed == null) return null;
            closure = null;
            if (proposed.isEmpty() || proposed.equals(frame.enabled)) return frame.enabled;
            inspecting = proposed.nextSetBit(0);
        }
        while (inspecting >= 0) {
            if (frame.next == null) frame.next = new ArrayList<>(keys.size());
            var action = actions.get(inspecting).summary();
            while (frame.next.size() < keys.size()) {
                charge();
                int k = frame.next.size();
                var change = action.delta(keys.get(k));
                if (goal.get(k).signum() > 0 && change.signum() != 0) return frame.enabled;
                frame.next.add(frame.stock.get(k).add(change));
                if (budget.yieldRequested()) return null;
            }
            if (active.contains(frame.next)) {
                cycleExpansions++;
                return frame.enabled;
            }
            frame.next = null;
            inspecting = proposed.nextSetBit(inspecting + 1);
        }
        omitted += frame.enabled.cardinality() - proposed.cardinality();
        return proposed;
    }

    private static long bitBytes(int size) {
        return 8L * ((size + 63L) / 64);
    }

    static long indexBytes(int dimensions, int actions) {
        return 384L + 96L * dimensions + 4 * bitBytes(dimensions) + actions * (64L + bitBytes(dimensions));
    }

    static long frameBytes(int dimensions, int actions, boolean reduced, int changed) {
        // Unchanged coordinates share the immutable parent values. Every
        // marking retains its own references and the changed magnitudes.
        return 384L + 16L * dimensions + 112L * changed + 4 * bitBytes(actions) +
                (reduced ? 0 : 256L + dimensions * 32L);
    }

    private void push(List<BigInteger> stock, int index) {
        var action = index < 0 ? null : actions.get(index);
        int changed = action == null ? 0 : Math.min(keys.size(), action.summary().delta().size());
        long bytes = frameBytes(keys.size(), actions.size(), reduce, changed);
        if (!budget.tryReserveSpare(bytes)) {
            // Pairwise commutation is only a cache. It must never displace
            // a concrete successor. Previously selected edges stay valid.
            if (order == null) throw new Stop(bytes);
            order.close();
            if (!budget.tryReserveSpare(bytes)) throw new Stop(bytes);
        }
        memory += bytes;
        visited.add(stock);
        active.add(stock);
        var frame = new Frame(stock, action == null ? null : action.program(), stack.peek());
        // Short prefixes tend to preserve more consumable stock. In the common
        // unit-fuel case, breadth-first discovery reaches each control state
        // with its maximum fuel first, avoiding a ladder of improved revisits.
        if (dominanceCoordinate >= 0) stack.addLast(frame);
        else stack.push(frame);
    }

    private boolean closeReachability() {
        if (checking == null)
            checking = new CoverabilityBoundary<>(budget,
                    order == null ? "forward_original_closure" : "forward_por_original_closure",
                    dominanceCoordinate < 0 ? ExecutionProof.Kind.FORWARD_BOUNDARY : ExecutionProof.Kind.FORWARD_DOMINANCE,
                    keys, initial, goal, recipes, visited);
        // A reduced traversal alone is never an absence certificate.
        if (!checking.step()) return false;
        if (!checking.verified()) return finish(BackwardCoverability.Result.UNKNOWN);
        return finish(BackwardCoverability.Result.CLOSED);
    }

    private void charge() {
        budget.charge(1);
    }

    private boolean finish(BackwardCoverability.Result value) {
        result = value;
        budget.note(order == null ? "forward_original" : "forward_por", "result=" + value + "; states=" + visited.size() + "; dominated=" + dominated + "; omitted=" + omitted + "; cycle_expansions=" + cycleExpansions + "; work=" + work + "; checking=" + (checking != null));
        return true;
    }

    BackwardCoverability.Result result() {
        return result;
    }

    PlanStep witness() {
        return witness;
    }

    /** Only the root and its slots come from the traversal. The caller
     * still owns the action programs. Every slot has a paid parent edge. */
    record DetachedWord(PlanStep program, long bytes) {}

    DetachedWord takeWitness() {
        if (result != BackwardCoverability.Result.WITNESS || !(witness instanceof PlanStep.Sequence path))
            throw new IllegalStateException("No forward witness to transfer");
        long bytes = 192L + 16L * path.children().size();
        if (bytes > memory) throw new IllegalStateException("Unfunded forward path");
        var word = new DetachedWord(path, bytes);
        memory -= bytes;
        witness = null;
        return word;
    }

    @Override
    public void close() {
        if (checking != null) checking.close();
        if (order != null) order.close();
        order = null;
        closure = null;
        proposed = null;
        checking = null;
        actions = null;
        previous = null;
        path = null;
        requiredCoordinates = null;
        positions = null;
        entries = null;
        covered = null;
        initialGroup = null;
        stack = null;
        visited = null;
        active = null;
        budget.release(memory);
        memory = 0;
    }
}
