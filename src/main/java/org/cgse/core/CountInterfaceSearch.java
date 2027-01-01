// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.CountInterfaceLayout.Block;
import org.cgse.core.ExactLinearProgram.Constraint;

/**
 * Condition a small cutset, then solve the independent, possibly unbounded
 * integer blocks with retained LCG and integer-kernel repair. A proof
 * excludes just one interface tuple. Only complete coverage can refute
 * this count model. No result here certifies an execution order.
 * Component memo entries belong to this exact model and their interface values.
 */
final class CountInterfaceSearch implements AutoCloseable {
    private static final String SERVICE = "count_interface";
    private static final String ASSIGN = "count_interface_assign";
    private static final String TUPLE = "count_interface_tuple";
    private final PlanningBudget.Meter meter = new PlanningBudget.Meter();

    static boolean enabled(PlanningBudget budget) {
        return budget.algorithmEnabled(SERVICE) && budget.algorithmEnabled(ASSIGN) &&
                budget.algorithmEnabled(TUPLE) && CountConditionalSearch.enabled(budget);
    }

    /** One writer advances a projection. Other tuples subscribe to its settled result. */
    private static final class Local {
        CountInterfaceRows applying;
        CountConditionalSearch search;
        BigInteger[] values;
        boolean impossible, diverged;
        final long projectionBytes;
        private Deque<AnytimeQueue.Ticket> readers;

        Local(Block block, long projectionBytes) {
            applying = new CountInterfaceRows(block);
            this.projectionBytes = projectionBytes;
        }

        boolean pending() { return applying != null || search != null; }

        void await(AnytimeQueue.Ticket ticket) {
            if (readers == null) readers = new ArrayDeque<>();
            readers.add(ticket);
            ticket.ready(false);
        }

        void settle() {
            values = search.counts();
            impossible = search.infeasible();
            search.close();
            search = null;
        }
    }

    private static final class Tuple {
        final BigInteger[] assignment;
        int cursor, copied;
        Local solving;
        CountInterfaceMemo<Local>.Match matching;
        CountRowCheck test = new CountRowCheck();
        boolean composing;

        Tuple(BigInteger[] assignment) { this.assignment = assignment; }
    }

    private final List<Constraint> original;
    private final BigInteger[] lower, upper;
    private final PlanningBudget budget;
    private final long capacity;
    private final Map<Block, CountInterfaceMemo<Local>> results = new IdentityHashMap<>();
    private final Set<Local> running = new LinkedHashSet<>();
    private final Deque<AnytimeQueue.Ticket> waiting = new ArrayDeque<>();
    private final AnytimeQueue queue;
    private List<Block> blocks;
    private List<Constraint> interfaceRows;
    private CountInterfaceLayout layout;
    private AnytimeQueue.Ticket producer;
    private Local notifying;
    private BigInteger[] next, counts;
    private int[] cutset;
    private BitSet active;
    private Tuple issuing;
    private int open, carry, removed, measured;
    private long terms, memory, hits, calls, unknown, rejected, tupleBytes, retainedBytes;
    private boolean complete, infeasible;

    CountInterfaceSearch(List<Constraint> rows, BigInteger[] lower, BigInteger[] upper, PlanningBudget budget) {
        this(rows, lower, upper, budget, null);
    }

    /** A prepared table already checked the same frozen domains. Its
     * active set must remain intact if finite elimination later resumes. */
    CountInterfaceSearch(CountSeparatorOrder source, PlanningBudget budget) {
        this(source.original, source.lower, source.upper, budget, source);
    }

    private CountInterfaceSearch(List<Constraint> rows, BigInteger[] lower, BigInteger[] upper, PlanningBudget budget,
                                 CountSeparatorOrder source) {
        original = rows;
        this.budget = budget;
        queue = new AnytimeQueue(budget);
        int n = lower.length;
        long bytes = 2048L + 448L * n + 128L * rows.size();
        // A table lends its checked coordinates but remains live. Even
        // the smallest new projection needs one variable and one tuple.
        // Only exclude a representation that cannot fit in an otherwise
        // empty order. Do not reserve this floor or count parked siblings.
        capacity = budget.memoryLimitBytes() - (source == null ? 0 : CountSeparator.baseBytes(n));
        long smallest = tupleBytes(n, 0) + projectionBytes(0, 0) + entryBytes(1, 0)
                + CountConditionalSearch.workspaceBytes(1, 0, 0, budget);
        if (!enabled(budget) || capacity - bytes < smallest || !budget.tryReserve(bytes)) complete = true;
        else memory = bytes;
        this.lower = complete ? null : source == null ? lower.clone() : lower;
        this.upper = complete ? null : source == null ? upper.clone() : upper;
        if (source != null && !complete) active = source.checkedColumns();
    }

    boolean step() {
        if (complete) return true;
        budget.checkpoint();
        try (var visit = meter.enter(budget); var service = budget.algorithm(SERVICE)) {
            if (blocks == null) return prepare();
            // A single settlement can unblock a large group. Do not hand
            // the notification loop an unbounded turn or a new search grant.
            while (notifying != null) {
                var readers = notifying.readers;
                var blocked = readers != null && !readers.isEmpty() ? readers : waiting;
                if (blocked.isEmpty()) {
                    notifying.readers = null;
                    notifying = null;
                    break;
                }
                budget.dispatch();
                blocked.removeFirst().ready(true);
                if (!budget.continueTurn()) return false;
            }
            var ticket = queue.select();
            if (ticket == null) return finish("incomplete");
            try (var turn = ticket.begin()) {
                if (ticket == producer) return emit();
                var tuple = (Tuple) ticket.key();
                if (advance(tuple, ticket)) {
                    ticket.finish();
                    release(tupleBytes);
                    open--;
                    if (producer != null) producer.ready(true);
                    if (counts != null) return finish("witness");
                    if (open == 0 && producer == null) {
                        infeasible = unknown == 0;
                        return finish(infeasible ? "interfaces_exhausted" : "interfaces_incomplete");
                    }
                }
                return false;
            }
        }
    }

    private boolean prepare() {
        if (layout == null) {
            while (measured < original.size()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                terms += original.get(measured++).terms().size();
                if (!budget.continueTurn()) return false;
            }
            if (terms > (Long.MAX_VALUE - memory) / 192L || !budget.tryReserve(192L * terms))
                return finish("layout_memory");
            memory += 192L * terms;
            layout = new CountInterfaceLayout(original, lower, upper, active, budget);
            active = null;
        }
        if (!layout.step()) return false;
        if (layout.refused()) return finish("layout_memory");
        if (layout.impossible) {
            infeasible = true;
            return finish("fixed_contradiction");
        }
        if (layout.blocks.isEmpty()) return finish("inseparable");
        blocks = layout.blocks;
        interfaceRows = layout.interfaceRows;
        cutset = layout.cut;
        removed = layout.removed;
        tupleBytes = tupleBytes(lower.length, removed);
        retainedBytes = memory;
        next = lower.clone();
        producer = queue.add(this, ASSIGN);
        budget.note(SERVICE, "admitted; interface=" + removed + "; blocks=" + blocks.size() +
                "; largest=" + layout.largest);
        layout = null;
        return false;
    }

    private boolean emit() {
        if (issuing == null) {
            budget.charge(1);
            if (!budget.tryReserve(tupleBytes)) {
                if (open == 0) return finish("tuple_memory");
                producer.ready(false);
                return false;
            }
            memory += tupleBytes;
            issuing = new Tuple(next.clone());
            carry = 0;
        }
        // Finish the mixed-radix carry before publishing this tuple, so
        // coverage is known even if the last tuple settles immediately.
        while (carry < removed) {
            budget.charge(1);
            int id = cutset[carry];
            if (next[id].compareTo(upper[id]) < 0) {
                next[id] = next[id].add(BigInteger.ONE);
                break;
            }
            next[id] = lower[id];
            carry++;
            if (!budget.continueTurn()) return false;
        }
        if (carry == removed) {
            producer.finish();
            producer = null;
        } else producer.ready(false);
        queue.add(issuing, TUPLE);
        issuing = null;
        open++;
        return false;
    }

    private boolean advance(Tuple tuple, AnytimeQueue.Ticket ticket) {
        if (tuple.cursor == blocks.size()) {
            if (!tuple.composing) {
                budget.charge(1);
                tuple.composing = true;
                tuple.test = new CountRowCheck();
            }
            if (!tuple.test.step(original, tuple.assignment, budget)) return false;
            if (tuple.test.failed()) throw new IllegalStateException("Invalid interface composition");
            counts = tuple.assignment;
            return true;
        }
        if (tuple.test != null) {
            if (!tuple.test.step(interfaceRows, tuple.assignment, budget)) return false;
            if (tuple.test.failed()) return reject();
            tuple.test = null;
        }
        var block = blocks.get(tuple.cursor);
        if (tuple.solving == null) {
            if (tuple.matching == null)
                tuple.matching = results.computeIfAbsent(block, k -> new CountInterfaceMemo<>(k.parameters)).new Match();
            if (!tuple.matching.step(tuple.assignment, budget)) return false;
            var local = tuple.matching.result();
            if (local != null) {
                hits++;
                if (local.pending()) local.await(ticket);
            } else {
                local = begin(block, tuple.matching);
                if (local == null) {
                    if (producer != null) producer.ready(false);
                    if (!running.isEmpty()) {
                        ticket.ready(false);
                        waiting.addLast(ticket);
                        return false;
                    }
                    unknown++;
                    return true;
                }
            }
            tuple.solving = local;
            boolean waitingForPeer = tuple.matching.result() != null && local.pending();
            tuple.matching = null;
            if (waitingForPeer || budget.yieldRequested()) return false;
        }
        var local = tuple.solving;
        if (local.applying != null) {
            if (!local.applying.step(block, tuple.assignment, budget)) return false;
            local.search = new CountConditionalSearch(local.applying.result(), block.low, block.high, budget, block.terms);
            local.applying = null;
            if (budget.yieldRequested()) return false;
        }
        if (local.search != null) {
            budget.relay();
            if (!local.search.step()) {
                if (producer != null && !local.diverged && local.search.offerAnotherTuple()) {
                    local.diverged = true;
                    producer.ready(true);
                }
                return false;
            }
            local.settle();
            running.remove(local);
            release(local.projectionBytes);
            if (local.readers != null || !waiting.isEmpty()) notifying = local;
        }
        if (local.impossible) return reject();
        if (local.values == null) {
            unknown++;
            return true;
        }
        while (tuple.copied < block.variables.length) {
            budget.charge(1);
            int i = tuple.copied++;
            var value = local.values[i];
            if (value.compareTo(block.low[i]) < 0 || block.high[i] != null && value.compareTo(block.high[i]) > 0)
                throw new IllegalStateException("Invalid interface domain");
            tuple.assignment[block.variables[i]] = value;
            if (!budget.continueTurn()) return false;
        }
        tuple.solving = null;
        tuple.copied = 0;
        tuple.cursor++;
        return false;
    }

    private static long tupleBytes(int columns, int dimensions) {
        return 256L + 8L * columns + 64L * dimensions;
    }

    private static long projectionBytes(int rows, long overlays) {
        return 512L + 8L * rows + 96L * overlays;
    }

    private static long entryBytes(int variables, long key) {
        return 224L + key + 64L * variables;
    }

    private Local begin(Block block, CountInterfaceMemo<Local>.Match key) {
        long projection = projectionBytes(block.rows.size(), block.overlays);
        long bytes = projection + entryBytes(block.variables.length, key.bytes());
        long matrix = CountConditionalSearch.workspaceBytes(block.variables.length, block.rows.size(), block.terms, budget);
        if (budget.availableBytes() - bytes < matrix || !budget.tryReserve(bytes)) {
            // All tuples use the same block shape. If it cannot fit even
            // with the shortest key and no other tuples, stop issuing new
            // ones. A previously computed projection could still help, or
            // space may return when another owner settles. Never close the
            // model on this observation.
            if (producer != null && key.emptyBlock() && capacity - retainedBytes - tupleBytes - projection -
                    entryBytes(block.variables.length, key.minimumBytes()) < matrix) {
                producer.finish();
                producer = null;
                if (issuing != null) {
                    issuing = null;
                    release(tupleBytes);
                }
            }
            return null;
        }
        retainedBytes += bytes - projection;
        memory += bytes;
        var local = new Local(block, projection);
        key.attach(local);
        running.add(local);
        calls++;
        return local;
    }

    private boolean reject() {
        rejected++;
        return true;
    }

    private void release(long bytes) {
        budget.release(bytes);
        memory -= bytes;
    }

    private boolean finish(String reason) {
        complete = true;
        budget.note(SERVICE, reason + "; calls=" + calls + "; hits=" + hits +
                "; rejected=" + rejected + "; unknown=" + unknown +
                "; work=" + meter.search() + "; infeasible=" + infeasible);
        return true;
    }

    BigInteger[] counts() { return counts == null ? null : counts.clone(); }
    boolean infeasible() { return infeasible; }

    @Override public void close() {
        complete = true;
        for (var local : running) if (local.search != null) local.search.close();
        queue.finish();
        running.clear();
        results.clear();
        waiting.clear();
        producer = null;
        issuing = null;
        notifying = null;
        next = null;
        if (layout != null) layout.close();
        layout = null;
        blocks = null;
        cutset = null;
        active = null;
        interfaceRows = null;
        budget.release(memory);
        memory = 0;
    }
}
