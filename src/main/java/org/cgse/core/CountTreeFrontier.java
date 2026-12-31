// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Ownership at the count-tree barrier. A split adds cheap, stealable
 * descriptors. A worker slot opens one proof partition at a time. Witness
 * searches can stay warm without consuming another partition's slot.
 * Workers mutate a branch only after it has left all three queues.
 */
final class CountTreeFrontier<K> implements AutoCloseable {
    private final Deque<IntegerCountBranch<K>> partitions = new ArrayDeque<>();
    private final Deque<IntegerCountBranch<K>> active = new ArrayDeque<>();
    private final Deque<IntegerCountBranch<K>> resumed = new ArrayDeque<>();

    int size() { return partitions.size() + active.size() + resumed.size(); }
    boolean isEmpty() { return partitions.isEmpty() && active.isEmpty() && resumed.isEmpty(); }

    IntegerCountBranch<K> single() {
        if (size() != 1) return null;
        return !partitions.isEmpty() ? partitions.peek() : !active.isEmpty() ? active.peek() : resumed.peek();
    }

    void add(IntegerCountBranch<K> branch) {
        if (branch.deferredVisit) resumed.addLast(branch);
        else if (branch.ownsPartition && !branch.initialized) partitions.addLast(branch);
        else active.addLast(branch);
    }

    void prioritize(IntegerCountBranch<K> branch) { active.addFirst(branch); }

    boolean duplicates(IntegerCountBranch<K> branch) {
        // Only running auxiliaries can have a reduced domain to compare.
        for (var peer : active) if (branch.sameAuxiliarySearch(peer)) return true;
        for (var peer : resumed) if (branch.sameAuxiliarySearch(peer)) return true;
        return false;
    }

    void keepReplays() {
        drain(partitions);
        active.removeIf(this::retireUnpriced);
        resumed.removeIf(this::retireUnpriced);
    }

    private boolean retireUnpriced(IntegerCountBranch<K> branch) {
        if (branch.replay != null) return false;
        branch.close();
        return true;
    }

    // The split owner descends from the tail. Thieves visit the oldest
    // untouched sibling. A refusal must not remove the descriptor.
    IntegerCountBranch<K> transfer(PlanningScheduler.Slice slice, PlanningBudget budget, boolean descend) {
        var next = descend ? partitions.peekLast() : partitions.peekFirst();
        if (next == null || next.openingBytes() > budget.availableBytes() || !slice.tryDispatchWorker()) return null;
        return descend ? partitions.removeLast() : partitions.removeFirst();
    }

    /** Only expose parked schedules that could have a worker. The remainder
     * stays in the pressure-aware pool, still reusable by an equal vector. */
    int scheduleOpenings(int parallelism, PlanningBudget budget) {
        int free = parallelism;
        for (var branch : active) if (branch.autonomousSchedule()) free--;
        for (var branch : resumed) if (branch.autonomousSchedule()) free--;
        if (free <= 0) return 0;
        long bytes = budget.availableBytes();
        if (!partitions.isEmpty()) bytes -= partitions.getFirst().openingBytes();
        long fit = bytes / (IntegerCountBranch.DESCRIPTOR_BYTES + CountBranchWorkspace.replay(0));
        return (int) Math.min(free, Math.max(isEmpty() ? 1L : 0L, fit));
    }

    private void expose(int workers) {
        if (partitions.isEmpty()) return;
        // Count only the small resident set. A large split costs no repeated
        // traversal or queue rotations while its head is in flight.
        int live = 0;
        for (var branch : active) if (branch.ownsPartition) live++;
        for (var branch : resumed) if (branch.ownsPartition) live++;
        while (live < workers && !partitions.isEmpty()) {
            // A stream of one-visit proofs must not jump the FIFO ahead of
            // an existing auxiliary or a paid schedule on every turn.
            active.addLast(partitions.removeFirst());
            live++;
        }
    }

    /** Put a funded visit first without reading or disturbing cold domains. */
    private boolean funded(Deque<IntegerCountBranch<K>> queue, long available) {
        for (int left = queue.size(); left > 0; left--) {
            if (queue.getFirst().openingBytes() <= available) return true;
            queue.addLast(queue.removeFirst());
        }
        return false;
    }

    List<IntegerCountBranch<K>> take(PlanningScheduler.Slice slice, PlanningBudget budget, CountTreeService service) {
        expose(slice == null ? 1 : slice.searchWidth());
        int ready = active.size() + resumed.size();
        budget.dispatch(ready);
        int width = slice == null ? 1 : slice.searchWidth(ready);
        long available = budget.availableBytes();
        boolean fresh = funded(active, available);
        boolean continuing = funded(resumed, available);
        if (!fresh && !continuing) {
            // Nothing can progress without reclaim. Give just one descriptor
            // the ordinary allocation attempt; no refusal is a domain proof.
            fresh = !active.isEmpty();
            continuing = !resumed.isEmpty();
        }
        boolean resume = service.preferContinuation(fresh, continuing);
        var first = (resume ? resumed : active).removeFirst();
        if (width == 1) return List.of(first);
        var selected = new ArrayList<IntegerCountBranch<K>>(width);
        selected.add(first);
        // No reservation has been made yet. Deduct only actual opening costs
        // for parallel peers so they cannot all spend the same free space.
        available -= first.openingBytes();
        for (var queue : List.of(active, resumed)) {
            for (int left = queue.size(); left > 0 && selected.size() < width; left--) {
                var next = queue.removeFirst();
                long claim = next.openingBytes();
                if (claim > available) queue.addLast(next);
                else {
                    selected.add(next);
                    available -= claim;
                }
            }
        }
        return selected;
    }

    private void drain(Deque<IntegerCountBranch<K>> queue) {
        while (!queue.isEmpty()) queue.removeFirst().close();
    }

    @Override public void close() {
        drain(partitions);
        drain(active);
        drain(resumed);
    }
}
