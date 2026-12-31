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
 *
 * A queue of independent cursors is a tournament tree. The next leaf
 * competes at its own service, not the total cost of all its siblings.
 * Each level forwards just the advance of the minimum. Alternative
 * encodings are the exception: they represent one cursor to the caller.
 */
final class AnytimeQueue {
    private final PlanningBudget budget;
    private final ArrayList<Ticket> tasks = new ArrayList<>();
    private final boolean variants;
    // Virtual time alone can be fractional. Deadlines, visit costs and every
    // charge to PlanningBudget stay in the original integer clock.
    private double floor;
    private long sequence;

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
        ticket.credit(paidTicks);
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
        double other = Double.POSITIVE_INFINITY;
        int ready = 0, available = 0;
        for (Ticket t : tasks) {
            if (!t.ready) continue;
            ready++;
            if (t.leased) continue;
            available++;
            if (best == null || t.precedes(best)) {
                if (best != null) other = best.service;
                best = t;
            } else other = Math.min(other, t.service);
        }
        if (best == null) return null;
        floor = Math.max(floor, best.service);
        best.leased = true;
        // Leased siblings compete for service but cannot take this visit.
        // Encodings share a lane even when they compete locally for a turn.
        best.hasPeer = available > 1;
        best.rivals = variants ? 0 : ready - 1;
        // Catch up to the next live peer. At equality give one observed
        // unit of service, initially a single operation. Always yield at a
        // continuation boundary, never abort a cursor to enforce fairness.
        best.quantum = best.hasPeer ? Math.max(best.cost, (long) Math.ceil(other - best.service)) : best.cost;
        return best;
    }

    final class Ticket {
        private final Object key;
        private double service = floor, correction;
        private long order = sequence++, cost = 1, quantum;
        private volatile boolean ready = true;
        private boolean leased, active, done, progress;
        private boolean hasPeer;
        private int rivals;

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
                credit(paidTicks);
            }
        }

        // Preserve sub-tick preferences through every relay. Rounding a
        // fraction on each view (or clearing its remainder on a weight
        // change) would give a family extra service. Compensate additions
        // so short visits still advance a long-lived cursor.
        private void credit(double ticks) {
            double delta = ticks - correction;
            double next = service + delta;
            correction = (next - service) - delta;
            service = next;
        }

        // Never acquire the parent lock. A delayed donation can finish
        // after its original dispatch turn. Relay the exact increment on
        // a transparent path, without subtracting two large timestamps.
        private double forward(double ticks) {
            synchronized (AnytimeQueue.this) {
                double advance = ticks;
                if (!variants) {
                    for (Ticket t : tasks) if (t != this && t.ready)
                        advance = Math.min(advance, t.service - service);
                }
                credit(ticks);
                return Math.max(0, advance);
            }
        }

        private boolean precedes(Ticket other) {
            if (service != other.service) return service < other.service;
            if (progress != other.progress) return progress;
            return order < other.order;
        }

        void ready(boolean value) {
            synchronized (AnytimeQueue.this) {
                if (value && !ready && service < floor) {
                    service = floor;
                    correction = 0;
                }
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
    }

    /**
     * A donation is a receipt address, never a thread clock or an
     * invitation to lease another cursor. All workers of a fork reuse
     * the same immutable route, even after the dispatch turn returns.
     */
    record Route(Ticket ticket, Route parent, long rivals, long focus) {
        Route(Ticket ticket, Route parent) {
            this(ticket, parent, ticket.rivals + (parent == null ? 0 : parent.rivals), 0);
        }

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
        private boolean relay;
        private final long rivals;
        private long children, focus;
        private double forwarded;

        private Turn(Ticket ticket, long quantum, Route remote) {
            this.ticket = ticket;
            this.remote = remote;
            outer = budget.enterTurn(this);
            // A partition inherits the dispatch path once, regardless of
            // inline execution, later re-leases or migration to another worker.
            rivals = remote != null ? remote.rivals : ticket.rivals + (outer == null ? 0 : outer.rivals);
            if (outer == null) {
                this.quantum = quantum;
            } else {
                long elapsed = start - outer.start;
                long left = Long.compareUnsigned(elapsed, outer.quantum) >= 0 ? 0 : outer.quantum - elapsed;
                // A sole child has no peer to yield to. Inherit the
                // existing owner's remaining visit without restarting it.
                this.quantum = remote == null && !ticket.hasPeer ? left : Math.min(quantum, left);
            }
        }

        Route route() {
            if (remote != null) return remote;
            // Even an empty dispatch will be paid by the worker receipt.
            // Do not charge a synthetic transition on each ancestor too.
            relay = true;
            return new Route(ticket, outer == null ? null : outer.route(), rivals, focus);
        }

        boolean yielded() { return budget.yieldRequested(this); }

        boolean spent(long now) {
            return (remote == null && !ticket.ready) || Long.compareUnsigned(now - start, quantum) >= 0;
        }

        void progress() { progress = true; }

        // One service preference per path. A batch may cover many
        // decisions. Count the alternatives and the batch width once,
        // never multiply votes from nested wrappers. No work is free on
        // the request ledger and the visit deadline is unchanged.
        void focus() { focus(1); }

        void focus(long decisions) {
            focus = Math.max(focus, decisions);
        }

        private void receive(long work, double advance) {
            relay = true;
            children += Math.min(Long.MAX_VALUE - children, Math.max(0, work));
            forwarded += advance;
        }

        private double advance(long used, long paid) {
            if (!relay) return paid;
            long direct = used < 0 ? Long.MAX_VALUE : Math.max(0, used - children);
            return direct + forwarded;
        }

        // Multiple preferences cap the SAME paid interval. Dividing
        // already weighted child service would compound nested hints.
        private static double prefer(double service, long paid, long focus, long rivals) {
            if (focus <= 0) return service;
            return Math.min(service, (double) paid / Math.max(1 + rivals, focus));
        }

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
                long paid = used < 0 ? Long.MAX_VALUE : used;
                double advance = prefer(advance(used, paid), paid, focus, rivals);
                for (var r = remote; r != null; r = r.parent()) {
                    for (Turn t = outer; t != null; t = t.outer) {
                        if (t.ticket == r.ticket()) {
                            t.receive(used, advance);
                            return;
                        }
                    }
                    advance = r.ticket().forward(prefer(advance, paid, r.focus, r.rivals));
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
                // Only local work adds a new charge. A relay can advance
                // by zero when a sibling is still on the same service.
                double service = prefer(advance(used, paid), paid, focus, rivals);
                if (outer == null) {
                    ticket.credit(service);
                } else {
                    outer.receive(used, ticket.forward(service));
                }
                ticket.order = sequence++;
                ticket.progress = progress && used > 0;
                ticket.active = ticket.leased = false;
            }
        }
    }
}
