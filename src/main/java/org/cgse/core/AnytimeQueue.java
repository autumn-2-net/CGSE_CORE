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
    private final boolean variants;
    private long floor, sequence, runnable;

    AnytimeQueue(PlanningBudget budget) {
        this(budget, false);
    }

    /** Alternative encodings spend their owner's share, regardless of their multiplicity. */
    static AnytimeQueue variants(PlanningBudget budget) {
        return new AnytimeQueue(budget, true);
    }

    private AnytimeQueue(PlanningBudget budget, boolean variants) {
        this.budget = Objects.requireNonNull(budget);
        this.variants = variants;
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
        runnable++;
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
        int ready = 0;
        for (Ticket t : tasks) {
            if (!t.ready || t.leased) continue;
            ready++;
            if (best == null || t.precedes(best)) {
                if (best != null) other = best.service;
                best = t;
            } else other = Math.min(other, t.service);
        }
        if (best == null) return null;
        floor = Math.max(floor, best.service);
        best.leased = true;
        best.peers = ready - 1;
        // Catch up to the next live peer. At equality give one observed
        // unit of service, initially a single operation. Always yield at a
        // continuation boundary, never abort a cursor to enforce fairness.
        best.quantum = other == Long.MAX_VALUE ? best.cost : Math.max(best.cost, other - best.service);
        return best;
    }

    final class Ticket {
        private final Object key;
        private long service = floor, order = sequence++, cost = 1, quantum, breadth = 1;
        private boolean ready = true, leased, active, done, progress;
        private int peers;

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
                boolean next = value && !done;
                if (next != ready) runnable += next ? breadth : -breadth;
                ready = next;
            }
        }

        void finish() {
            synchronized (AnytimeQueue.this) {
                if (done) return;
                if (ready) runnable -= breadth;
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
    }

    /**
     * A donation is a receipt address, never a thread clock or an
     * invitation to lease another cursor. All workers of a fork reuse
     * the same immutable route, even after the dispatch turn returns.
     */
    record Route(Ticket ticket, Route parent) {
        Turn enter(long ticks) {
            if (ticks <= 0) throw new IllegalArgumentException("Empty worker slice");
            return ticket.receive(this, ticks);
        }
    }

    final class Turn implements AutoCloseable {
        private final Ticket ticket;
        private final long quantum;
        private final Route remote;
        private final long start = budget.serviceTicks();
        private final Turn outer;
        private boolean progress, closed;
        private long participants = 1, credit;
        private boolean focused;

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
                this.quantum = remote == null && ticket.peers == 0 ? left : Math.min(quantum, left);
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

        // A bounded setup or first probe gets a single vote across the
        // competing path. This mark expires with the turn. It cannot
        // extend the slice, discount another worker or fund later retries.
        void focus() { focused = true; }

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
                // Publish the last observed ready breadth once per ticket. Siblings
                // add, serial handoffs use the widest live queue, and wrappers
                // with just one child forward its breadth without multiplying it.
                if (ticket.ready) runnable += participants - ticket.breadth;
                ticket.breadth = participants;
                if (outer != null && outer.remote == null && !variants)
                    outer.participants = Math.max(outer.participants, runnable);
                // Logarithmic weight rewards independent leaves but limits the
                // influence of speculative fan-out. No discount to the worker's
                // quantum, remote work, or the global budget. Round up for progress.
                long service;
                if (focused) {
                    // Offset dilution only on this path. Pass the saved
                    // service up once, so siblings retain their full cost.
                    // Successive ceiling divisions avoid a fan-out product.
                    // A child may have earned priority while its owner
                    // was also focused. Preserve that credit across handoff.
                    service = paid - Math.min(credit, paid - 1);
                    for (var t = this; t != null && t.remote == null && service > 1; t = t.outer)
                        service = 1 + (service - 1) / (1L + t.ticket.peers);
                    credit = paid - service;
                } else {
                    long net = paid - Math.min(credit, paid - 1);
                    service = 1 + (net - 1) / (Long.SIZE - Long.numberOfLeadingZeros(participants));
                }
                if (outer != null && outer.remote == null)
                    outer.credit += Math.min(credit, Long.MAX_VALUE - outer.credit);
                ticket.service += Math.min(service, Long.MAX_VALUE - ticket.service);
                ticket.order = sequence++;
                ticket.progress = progress && used > 0;
                ticket.active = ticket.leased = false;
            }
        }
    }
}
