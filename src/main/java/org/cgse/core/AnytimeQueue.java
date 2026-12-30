// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Objects;

/**
 * Ready continuations share service, never pieces of the request allowance.
 * A ticket owns the accumulated (fractional) cost, a turn owns the clock
 * reading on one worker. Parking retains both the cursor and any overshoot.
 * A new arrival or a dependency wake-up cannot collect idle-time credit.
 *
 * Selection leases the cursor to exactly one worker. The owner may select
 * several tickets before dispatching them, or execute one inline. Returning
 * a turn has no implication about feasibility, proof or completeness.
 */
final class AnytimeQueue {
    private final PlanningBudget budget;
    private final ArrayList<Ticket> tasks = new ArrayList<>();
    private long floor, sequence;

    AnytimeQueue(PlanningBudget budget) {
        this.budget = Objects.requireNonNull(budget);
    }

    Ticket add(Object key) {
        return add(key, 1, 0);
    }

    // An existing cursor may have paid for some of its setup before it
    // joins a portfolio. Estimates set the first visit only, never eligibility.
    synchronized Ticket add(Object key, long estimatedVisitTicks, long paidTicks) {
        if (paidTicks < 0 || estimatedVisitTicks < 0) throw new IllegalArgumentException("Negative service");
        Ticket ticket = new Ticket(Objects.requireNonNull(key));
        ticket.cost = Math.max(1, estimatedVisitTicks);
        ticket.service += Math.min(paidTicks, Long.MAX_VALUE - floor);
        tasks.add(ticket);
        return ticket;
    }

    synchronized int readyPeers() {
        int n = 0;
        for (Ticket t : tasks) if (t.ready) n++;
        return n;
    }

    synchronized Ticket select() {
        Ticket best = null;
        long other = Long.MAX_VALUE;
        for (Ticket t : tasks) {
            if (!t.ready || t.leased) continue;
            if (best == null || t.precedes(best)) {
                if (best != null) other = best.service;
                best = t;
            } else other = Math.min(other, t.service);
        }
        if (best == null) return null;
        floor = Math.max(floor, best.service);
        best.leased = true;
        best.contested = other != Long.MAX_VALUE;
        // Catch up to the next live peer. At equality give one observed
        // unit of service, initially a single operation. Always yield at a
        // continuation boundary, never abort a cursor to enforce fairness.
        best.quantum = other == Long.MAX_VALUE ? best.cost : Math.max(best.cost, other - best.service);
        return best;
    }

    final class Ticket {
        private final Object key;
        private long service = floor, order = sequence++, cost = 1, quantum;
        private boolean ready = true, contested, leased, active, done, progress;

        private Ticket(Object key) { this.key = key; }

        private Turn receive(Route route, long ticks) {
            return new Turn(this, ticks, route);
        }

        Object key() { return key; }

        /** Attribute completed child work from another worker, exactly once.
         * The worker has already paid the request ledger. */
        void account(long paidTicks) {
            if (paidTicks < 0) throw new IllegalArgumentException("Negative service");
            synchronized (AnytimeQueue.this) {
                service += Math.min(paidTicks, Long.MAX_VALUE - service);
            }
        }

        private boolean precedes(Ticket other) {
            if (service != other.service) return service < other.service;
            if (progress != other.progress) return progress;
            return order < other.order;
        }

        void ready(boolean value) {
            synchronized (AnytimeQueue.this) {
                if (value && !ready) service = Math.max(service, floor);
                ready = value && !done;
            }
        }

        void finish() {
            synchronized (AnytimeQueue.this) {
                if (done) return;
                done = true;
                ready = false;
                tasks.remove(this);
            }
        }

        void release() {
            synchronized (AnytimeQueue.this) {
                if (active) throw new IllegalStateException("Running continuation");
                leased = false;
            }
        }

        Turn begin() {
            synchronized (AnytimeQueue.this) {
                if (active || !leased || done) throw new IllegalStateException("No continuation lease");
                active = true;
            }
            return new Turn(this, quantum, null);
        }

        /**
         * Bind a worker slice for a donated partition. The donor remains the
         * sole owner of its cursor. A delayed worker can finish after that
         * cursor's dispatch turn has closed, without moving a clock mark.
         */
        Turn delegated(long sliceTicks) {
            if (sliceTicks <= 0) throw new IllegalArgumentException("Empty worker slice");
            return new Route(this, null).enter(sliceTicks);
        }
    }

    /**
     * A donation is a receipt address, never a thread clock or an
     * invitation to lease another cursor. All workers of a fork reuse
     * the same immutable route, even after the dispatch turn returns.
     */
    record Route(Ticket ticket, Route parent) {
        Turn enter(long ticks) { return ticket.receive(this, ticks); }
    }

    final class Turn implements AutoCloseable {
        private final Ticket ticket;
        private final long quantum;
        private final Route remote;
        private final long start = budget.serviceTicks();
        private final Turn outer;
        private boolean progress, closed;
        private int participants = 1;

        // Charge the owner queue the mean cost per independent child.
        // This changes only virtual time, never the work ledger, measured
        // quantum, enclosing turn or worker debit. Sampling it per turn
        // prevents a finished child from retaining a vote.
        void shareService(int children) { participants = Math.max(1, children); }

        private Turn(Ticket ticket, long quantum, Route remote) {
            this.ticket = ticket;
            this.remote = remote;
            outer = budget.enterTurn(this);
            if (outer == null) {
                this.quantum = quantum;
            } else {
                long elapsed = start - outer.start;
                long left = Long.compareUnsigned(elapsed, outer.quantum) >= 0 ? 0 : outer.quantum - elapsed;
                // A sole child has no peer to yield to. Inherit the
                // existing owner's remaining visit without restarting it.
                this.quantum = remote == null && !ticket.contested ? left : Math.min(quantum, left);
            }
        }

        Route route() {
            if (remote != null) return remote;
            return new Route(ticket, outer == null ? null : outer.route());
        }

        boolean yielded() { return budget.yieldRequested(this); }

        boolean spent(long now) {
            return Long.compareUnsigned(now - start, quantum) >= 0;
        }

        void progress() { progress = true; }

        @Override
        public void close() {
            if (closed) return;
            budget.leaveTurn(this, outer);
            closed = true;
            long used = budget.serviceTicks() - start;
            if (remote != null) {
                // Local ancestors observe this interval on the same
                // clock. A remote owner receives exactly one debit per
                // participating worker before the barrier is released.
                next: for (var r = remote; r != null; r = r.parent()) {
                    for (Turn t = outer; t != null; t = t.outer)
                        if (t.ticket == r.ticket()) continue next;
                    r.ticket().account(used < 0 ? Long.MAX_VALUE : used);
                }
                return;
            }
            synchronized (AnytimeQueue.this) {
                // A zero-work dependency transition yields its place, but
                // never debits the search account. Estimate the next atomic
                // visit only from overshoots, not from a whole catch-up run.
                long paid = used < 0 ? Long.MAX_VALUE : Math.max(1, used);
                if (quantum == ticket.cost) ticket.cost += (paid - ticket.cost) / 2;
                else if (paid > quantum) ticket.cost += (paid - quantum) / 2;
                // Round up so even a one-tick visit makes progress.
                long service = 1 + (paid - 1) / participants;
                ticket.service += Math.min(service, Long.MAX_VALUE - ticket.service);
                ticket.order = sequence++;
                ticket.progress = progress && used > 0;
                ticket.active = ticket.leased = false;
            }
        }
    }
}
