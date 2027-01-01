// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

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
    // Setup paid before joining a portfolio belongs to the last selection.
    // A fresh arrival or wake also observes service settled since that selection.
    private double floor, admission;
    // The runnable minimum can advance past a cursor leased to another
    // worker. Its delayed receipt must not forward that interval again.
    private double forwardedThrough;
    private long sequence;
    private boolean finished;
    private int receipts;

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
        return add(key, 0, 0);
    }

    Ticket add(Object key, String algorithm) {
        return add(key, algorithm, 0, 0);
    }

    /** A disabled strategy owns no queue slot and provides no evidence. */
    Ticket optional(Object key, String algorithm) {
        return budget.algorithmEnabled(algorithm) ? add(key, algorithm) : null;
    }

    /** Preserve declaration order on the first tie without starting a wait
     * clock for an algorithm whose applicability is not yet known. */
    synchronized Ticket dormant(Object key, String algorithm) {
        if (algorithm != null && !budget.algorithmEnabled(algorithm)) return null;
        return register(key, algorithm, 0, 0, false);
    }

    // An existing cursor may have paid for some of its setup before it
    // joins a portfolio. Estimates set the first visit only, never eligibility.
    Ticket add(Object key, long estimatedVisitTicks, long paidTicks) {
        return add(key, null, estimatedVisitTicks, paidTicks);
    }

    synchronized Ticket add(Object key, String algorithm, long estimatedVisitTicks, long paidTicks) {
        return register(key, algorithm, estimatedVisitTicks, paidTicks, true);
    }

    private Ticket register(Object key, String algorithm, long estimatedVisitTicks, long paidTicks, boolean ready) {
        if (finished) throw new IllegalStateException("Finished search queue");
        if (paidTicks < 0 || estimatedVisitTicks < 0) throw new IllegalArgumentException("Negative service");
        Ticket ticket = new Ticket(Objects.requireNonNull(key), algorithm, estimatedVisitTicks > 0, ready);
        if (paidTicks == 0) ticket.service = admission;
        ticket.cost = Math.max(1, estimatedVisitTicks);
        ticket.credit(paidTicks);
        tasks.add(ticket);
        return ticket;
    }

    /** Retire a scope, including parked siblings. Active turns and late receipts
     * may still pay their actual cost, but can never restart a finished task. */
    synchronized void finish() {
        if (finished) return;
        finished = true;
        // Admission and monitoring stop immediately. An outstanding turn
        // still owes a receipt against the competitors it ran alongside.
        // Its own ticket may already have been removed individually.
        for (Ticket ticket : tasks) {
            ticket.settling = receipts != 0 && ticket.ready;
            ticket.retire();
        }
        if (receipts == 0) tasks.clear();
    }

    private synchronized void settled() {
        if (--receipts == 0 && finished) tasks.clear();
    }

    synchronized int readyPeers() {
        int n = 0;
        for (Ticket t : tasks) if (t.ready) n++;
        return n;
    }

    /**
     * An independent cursor may share its visit with other independent
     * cursors. An owner-only cursor still gets its full place in service
     * order. Snapshot eligibility before any cursor starts mutating.
     * A simultaneous visit need not yield after one operation to another
     * running peer. Each worker keeps its slice and any parent grant.
     */
    private synchronized int candidates(long round, Predicate<Ticket> eligible) {
        Ticket lead = null;
        int count = 0;
        for (var t : tasks) {
            if (!t.ready || t.leased) continue;
            if (lead == null || t.precedes(lead)) lead = t;
            if (!t.returning && eligible.test(t)) {
                t.cohort = round;
                count++;
            }
        }
        return lead != null && lead.cohort == round ? count : 0;
    }

    PlanningWave parallel(PlanningScheduler.Slice slice, PlanningSnapshot.Source<?> channel,
                          Predicate<Ticket> eligible, BiConsumer<Ticket, PlanningWave.Exchange> advance) {
        return parallel(slice, channel, eligible, advance, false, null);
    }

    // Each independent cursor may request repeated visits. The owner must
    // signal any newly available work or change to the read set at a safe
    // boundary. One-turn clients always get exactly their original visit.
    PlanningWave stream(PlanningScheduler.Slice slice, PlanningSnapshot.Source<?> channel,
                        Predicate<Ticket> eligible, BiConsumer<Ticket, PlanningWave.Exchange> advance) {
        return stream(slice, channel, eligible, advance, null);
    }

    PlanningWave stream(PlanningScheduler.Slice slice, PlanningSnapshot.Source<?> channel,
                        Predicate<Ticket> eligible, BiConsumer<Ticket, PlanningWave.Exchange> advance,
                        Function<Ticket, AlgorithmRequests.Handle<?>> request) {
        return parallel(slice, channel, eligible, advance, true, request);
    }

    private PlanningWave parallel(PlanningScheduler.Slice slice, PlanningSnapshot.Source<?> channel,
                                  Predicate<Ticket> eligible, BiConsumer<Ticket, PlanningWave.Exchange> advance,
                                  boolean resume, Function<Ticket, AlgorithmRequests.Handle<?>> request) {
        if (variants || slice.budget() != budget) return null;
        int available = slice.availableWidth();
        if (available < 2) return null;
        long round = ++cohort;
        int independent = candidates(round, eligible);
        int width = Math.min(independent, available);
        if (width == 0 || width < 2 && request == null) return null;
        long grant = slice.concurrentGrant(width);
        if (grant == 0) return null;
        var exchange = new PlanningWave.Exchange(channel);
        var work = new ArrayList<Supplier<Boolean>>(width);
        if (resume && width == independent && width == readyPeers() && budget.forkRoom() == Long.MAX_VALUE) {
            // Only lend capacity left over after every runnable peer has a
            // lane. Requests are siblings on this FIFO, never nested forks.
            if (request != null && width < available) {
                for (var ticket : tasks) {
                    if (width + work.size() == available || slice.concurrentGrant(width + work.size() + 1) == 0) break;
                    if (ticket.cohort != round) continue;
                    var child = request.apply(ticket);
                    if (child != null) work.add(() -> {
                        child.serve(ticket, exchange);
                        return true;
                    });
                }
            }
            if (width + work.size() < 2) return null;
            for (int i = 0; i < width; i++) {
                var ticket = select(round);
                work.add(new Supplier<>() {
                    private boolean issued;

                    public Boolean get() {
                        if (issued) {
                            if (!exchange.renewable() || !ticket.reacquire()) return true;
                        } else issued = true;
                        if (exchange.changed()) {
                            ticket.release();
                            return true;
                        }
                        ticket.quantum = budget.measuredWorker().visit.donationTicks();
                        ticket.hasPeer = true;
                        try (var turn = ticket.begin()) {
                            advance.accept(ticket, exchange);
                        }
                        return true;
                    }
                });
            }
            return new PlanningWave(slice, work, exchange);
        }
        if (width < 2) return null;
        for (int i = 0; i < width; i++) {
            var first = select(round);
            work.add(() -> {
                var ticket = first;
                long start = budget.turnTicks();
                while (ticket != null) {
                    long used = budget.turnTicks() - start;
                    if (exchange.changed() || Long.compareUnsigned(used, grant - PlanningBudget.WORK_SCALE) > 0) {
                        ticket.release();
                        break;
                    }
                    ticket.quantum = grant - used;
                    ticket.hasPeer = true;
                    try (var turn = ticket.begin()) {
                        advance.accept(ticket, exchange);
                    }
                    // A short visit may hand its unused room to a yet
                    // unserved sibling, never to itself or a second visit.
                    if (width == independent || exchange.changed() ||
                            Long.compareUnsigned(budget.turnTicks() - start, grant - PlanningBudget.WORK_SCALE) > 0) break;
                    ticket = select(round);
                    if (ticket != null && !slice.tryDispatchWorker()) {
                        ticket.release();
                        break;
                    }
                }
                return true;
            });
        }
        return new PlanningWave(slice, PlanningBudget.Phase.SOLVE, work);
    }

    private long cohort;

    Ticket select() { return select(0); }

    private synchronized Ticket select(long round) {
        var trace = budget.traceAlgorithms();
        if (trace == null) return lease(round);
        long start = System.nanoTime();
        Ticket next = lease(round);
        trace.selection(start);
        return next;
    }

    private Ticket lease(long round) {
        Ticket best = null;
        long lanes = 0;
        double other = Double.POSITIVE_INFINITY;
        double minimum = Double.POSITIVE_INFINITY;
        for (Ticket t : tasks) {
            if (!t.ready) continue;
            minimum = Math.min(minimum, t.service);
            if (!variants) lanes += t.lanes;
            if (t.leased || round != 0 && t.cohort != round) continue;
            if (best == null || t.precedes(best)) {
                if (best != null) other = best.service;
                best = t;
            } else other = Math.min(other, t.service);
        }
        if (best == null) return null;
        // Taking a second lease is not work. In particular it cannot push
        // new arrivals past an earlier, still unpaid lease.
        floor = Math.max(floor, minimum);
        admission = Math.max(admission, floor);
        best.leased = true;
        best.cohort = 0;
        best.returning = false;
        best.rivals = variants ? 0 : lanes - best.lanes;
        best.hasPeer = Double.isFinite(other);
        best.competitor = other;
        // Catch up to the next live peer. At equality give one observed
        // unit of service, initially a single operation. Always yield at a
        // continuation boundary, never abort a cursor to enforce fairness.
        best.quantum = best.hasPeer ? Math.max(best.cost, (long) Math.ceil(other - best.service)) : best.cost;
        return best;
    }

    final class Ticket {
        private final Object key;
        private volatile AlgorithmTrace.Probe probe;
        private String deferredName;
        private final boolean sized;
        private double service = floor, correction, pendingCap;
        // Outstanding service held back by the local minimum. Equivalent
        // views have no minimum to forward, so each keeps the outstanding
        // spread of its own children instead.
        private double deferred;
        private long order = sequence++, cost = 1, quantum, cohort;
        private volatile boolean ready;
        private boolean leased, active, done, progress, settling;
        private boolean hasPeer;
        private double competitor = Double.POSITIVE_INFINITY;
        // Last observed independent leaves, never the number of wrappers
        // or the number of workers executing the same continuation. An
        // unvisited registration has not demonstrated any activity yet.
        private long lanes, rivals;

        private Ticket(Object key, String algorithm, boolean sized, boolean ready) {
            this.key = key;
            this.ready = ready;
            if (algorithm != null && budget.tracingAlgorithms()) {
                if (ready) probe = budget.traceAlgorithms().register(algorithm);
                else deferredName = algorithm;
            }
            this.sized = sized;
        }

        private Turn receive(Route route, long ticks) {
            return new Turn(this, ticks, route);
        }

        private void retainBatch() {
            synchronized (AnytimeQueue.this) { receipts++; }
        }

        private void releaseBatch() { settled(); }

        Object key() { return key; }
        AlgorithmTrace.Probe probe() { return probe; }

        /** Attribute completed child work from another worker, exactly once.
         * The worker has already paid the request ledger. */
        void account(long paidTicks) {
            if (paidTicks < 0) throw new IllegalArgumentException("Negative service");
            synchronized (AnytimeQueue.this) {
                if (ready) settle(paidTicks, active ? competitor : Double.POSITIVE_INFINITY);
                else credit(paidTicks);
            }
        }

        // Preserve sub-tick preferences through every relay. Rounding a
        // fraction on each view (or clearing its remainder on a weight
        // change) would give a family extra service. Compensate additions
        // so short visits still advance a long-lived cursor.
        private void credit(double ticks) {
            if (probe != null) probe.service(ticks);
            double delta = ticks - correction;
            double next = service + delta;
            correction = (next - service) - delta;
            service = next;
        }

        // A preference is a cap on the cost of the whole family. A
        // slow child can pay up front while a faster sibling advances the
        // minimum a little at a time. Keep the unspent part of that payment
        // only up to the outstanding spread of the active service clocks.
        private double price(double advance, long paid, long focus, double spread) {
            if (paid == 0 && advance == 0) return 0;
            if (focus == 0) {
                pendingCap = 0;
                return advance;
            }
            double cap = pendingCap + (double) paid / focus;
            pendingCap = Math.max(0, Math.min(spread, cap - advance));
            return Math.min(cap, advance);
        }

        private void settle(double ticks, double competitor) {
            credit(ticks);
            // A wake can precede the next selection, even after one large
            // operation. Bound its starting point by actual payment and by
            // the peers ready at issue and at settlement. A delayed receipt
            // cannot turn an earlier competitor into an idle beneficiary.
            if (ticks <= 0 || service <= admission || competitor <= admission) return;
            double earned = Math.min(competitor, Math.min(service, admission + ticks));
            for (Ticket t : tasks) if (t != this && t.ready && !t.leased)
                earned = Math.min(earned, t.service);
            admission = Math.max(admission, earned);
        }

        // Called under this queue's lock for both local and remote work.
        // Relay the exact increment on a transparent path without
        // subtracting two large timestamps. Never acquire the parent lock.
        private double forward(double ticks, long siblings, double competitor, Turn receipt) {
            // A pending donation has no observation yet.
            if (receipt.lanes > 0) lanes = receipt.lanes;
            double advance = ticks;
            if (!variants) {
                if (receipt.lanes > 0) receipt.lanes += siblings;
                double high = ticks;
                boolean competing = false;
                for (Ticket t : tasks) if (t != this && (t.ready || t.settling) && !t.leased) {
                    advance = Math.min(advance, t.service - service);
                    high = Math.max(high, t.service - service);
                    competing = true;
                }
                // Pass through an unopposed wrapper. A real competition
                // replaces the inner spread instead of accumulating it.
                if (competing) receipt.spread = high - advance;
                // Account for a delayed receipt or a minimum still held
                // back by a sibling. Removing that sibling can expose a
                // gap, but cannot charge more than the current visit.
                double covered = Math.max(-deferred, forwardedThrough - service);
                if (advance > covered) forwardedThrough = service + advance;
                deferred = Math.max(0, ticks - Math.max(advance, covered));
                advance = Math.min(ticks, advance - covered);
            } else if (receipt.lanes > 0) {
                // Equivalent views share one width. Their unfinished payments
                // are independent: rotating to a view with a smaller spread
                // must not erase service already paid by another active view.
                deferred = receipt.spread;
                for (Ticket t : tasks) if (t != this && (t.ready || t.settling)) {
                    receipt.lanes = Math.max(receipt.lanes, t.lanes);
                    receipt.spread += t.deferred;
                }
            }
            settle(ticks, competitor);
            return Math.max(0, advance);
        }

        private double receiveService(double advance, long siblings, long paid, long focus, long quantum,
                                      double competitor, Turn receipt) {
            synchronized (AnytimeQueue.this) {
                long measured = paid - receipt.transitions;
                if (measured > quantum && measured > cost) cost += (measured - cost) / 2;
                return forward(receipt.priceAt(this, advance, paid, focus), siblings, competitor, receipt);
            }
        }

        // Only a staged, owner-only handoff can overtake another visit.
        // The next lease clears this bit before normal service resumes.
        private boolean returning;

        void returnToOwner() {
            synchronized (AnytimeQueue.this) {
                if (!active) throw new IllegalStateException("No service to return");
                returning = true;
            }
        }

        private boolean precedes(Ticket other) {
            if (returning != other.returning) return returning;
            if (service != other.service) return service < other.service;
            if (progress != other.progress) return progress;
            return order < other.order;
        }

        void ready(boolean value) {
            // Readiness is volatile. Reasserting the same state cannot change
            // admission or wake a peer. Tracing also tracks active intervals.
            if (value == ready && probe == null) return;
            synchronized (AnytimeQueue.this) {
                if (value && !ready && service < admission) {
                    service = admission;
                    correction = deferred = pendingCap = 0;
                }
                if (value && !done && deferredName != null) {
                    probe = budget.traceAlgorithms().register(deferredName);
                    deferredName = null;
                }
                ready = value && !done;
                if (probe != null) probe.pending(!active && !done, ready);
            }
        }

        void finish() {
            synchronized (AnytimeQueue.this) {
                if (done) return;
                retire();
                tasks.remove(this);
            }
        }

        private void retire() {
            done = true;
            ready = false;
            if (probe != null) probe.pending(false, false);
        }

        private boolean reacquire() {
            synchronized (AnytimeQueue.this) {
                if (leased || !ready || returning) return false;
                leased = true;
                return true;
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
                receipts++;
                if (probe != null) probe.pending(false, false);
            }
            return new Turn(this, quantum, null);
        }
    }

    /**
     * A donation is a receipt address, never a thread clock or an
     * invitation to lease another cursor. All workers of a fork reuse
     * the same immutable route, even after the dispatch turn returns.
     */
    record Route(Ticket ticket, Route parent, long grant, long focus, long rivals, double competitor) {
        Route(Ticket ticket, Route parent) {
            this(ticket, parent, parent == null ? Long.MAX_VALUE : parent.grant, 0, 0, ticket.competitor);
        }

        // Hold the pricing context once per wave. A worker may first enter
        // after the coordinator lease has returned and its scope has retired.
        // Only the private drain barrier has authority to release this hold.
        CompletableFuture<Void> settleAfter(CompletableFuture<Void> drained) {
            for (var at = this; at != null; at = at.parent) at.ticket.retainBatch();
            return drained.whenComplete((ignored, failure) -> {
                for (var at = this; at != null; at = at.parent) at.ticket.releaseBatch();
            });
        }

        Turn enter(long ticks) {
            if (ticks <= 0) throw new IllegalArgumentException("Empty worker slice");
            // An issued partition owes one safe cursor transition even if
            // preparation took the rest of the grant. It cannot start a run.
            return ticket.receive(this, Math.min(ticks, Math.max(1, grant)));
        }
    }

    final class Turn implements AutoCloseable {
        private final Ticket ticket;
        private final long quantum;
        private final Route remote;
        private final long start = budget.turnTicks();
        private final Turn outer;
        private final AlgorithmTrace.Scope observation;
        private final boolean transparent;
        private boolean progress, closed, relay, donated;
        private final long rivals;
        private long children, focus, lanes, separate;
        // Unmetered leaf transitions consume virtual service through the
        // entire route. They never change the work ledger or visit estimate.
        private long transitions;
        private double forwarded, spread;

        private Turn(Ticket ticket, long quantum, Route remote) {
            this.ticket = ticket;
            this.remote = remote;
            outer = budget.enterTurn(this);
            rivals = remote != null ? remote.rivals : ticket.rivals + (outer == null ? 0 : outer.rivals);
            // A default, unopposed wrapper that has not done any work
            // cannot impose its one-tick discovery visit on a real cursor.
            boolean pass = outer == null || outer.transparent && outer.start == start && outer.transitions == 0;
            transparent = pass && remote == null && (!ticket.hasPeer || variants) && !ticket.sized;
            if (pass) {
                this.quantum = quantum;
            } else {
                long left = outer.remaining(start, outer.quantum);
                // Alternate encodings use their family's existing visit.
                // Only an independent rival can shorten a nested grant.
                this.quantum = remote == null && (!ticket.hasPeer || variants) ? left : Math.min(quantum, left);
            }
            var probe = ticket.probe;
            // A donated unit can cross unnamed wrappers. Charge the closest
            // labelled owner, without creating a second local lease.
            if (probe == null && remote != null && budget.tracingAlgorithms())
                for (Route r = remote.parent; probe == null && r != null; r = r.parent) probe = r.ticket.probe;
            observation = probe == null ? null : budget.traceAlgorithms().enter(probe);
        }

        private long remaining(long now, long limit) {
            long used = now - start;
            return Long.compareUnsigned(used, limit) >= 0 ? 0 : Math.max(0, limit - used - transitions);
        }

        long forkRoom(long now) {
            if (remote != null) return remaining(now, quantum);
            long grant = outer == null ? Long.MAX_VALUE : outer.forkRoom(now);
            return constrainGrant(now, grant);
        }

        private long constrainGrant(long now, long grant) {
            if (!ticket.hasPeer || variants) return grant;
            return Math.min(grant, remaining(now, quantum));
        }

        Route route() {
            // Even an empty dispatch will be paid by the worker receipt.
            // Do not charge a synthetic transition on each ancestor too.
            donated = relay = true;
            if (remote != null)
                return new Route(ticket, remote.parent, remaining(budget.turnTicks(), quantum),
                        Math.max(focus, remote.focus), rivals, remote.competitor);
            Route parent = outer == null ? null : outer.route();
            long grant = parent == null ? Long.MAX_VALUE : parent.grant;
            // A fork gets a new worker visit, not a new turn against
            // waiting competitors. Capture a duration, never a worker mark.
            grant = constrainGrant(budget.turnTicks(), grant);
            return new Route(ticket, parent, grant, focus, rivals, ticket.competitor);
        }

        boolean yielded() { return budget.yieldRequested(this); }

        // A private cursor can keep a completely uncontested admission.
        // Its initial cost is an estimate for choosing between peers, not
        // a reason to unwind the entire stack after every operation.
        boolean continuePrivate() {
            var visit = budget.measuredWorker().visit;
            return transparent && !variants && visit != null && !visit.shouldYield();
        }

        boolean spent(long now) { return remainingService(now) == 0; }

        long remainingService(long now) {
            long room = remaining(now, quantum);
            if (room == 0) return 0;
            // A local owner can park while a child holds the worker. A
            // migrated route does not borrow its sender's mutable lease.
            for (Turn t = this; t != null; t = t.outer)
                if (t.remote == null && !t.ticket.ready) return 0;
            return room;
        }

        void progress() { progress = true; }

        // Give a focused cursor one vote of its own plus the observed
        // competition, with one challenger during discovery. Count leaves,
        // not the number of siblings visible at the current queue level.
        void focus() { focus(1); }

        void focus(long decisions) {
            if (decisions > 0) focus = Math.max(focus, Math.max(1 + Math.max(1, rivals), decisions));
        }

        private void receive(long paid, long unmetered, double advance, long leaves, double gap) {
            relay = true;
            lanes = leaves;
            spread = gap;
            transitions += Math.min(Long.MAX_VALUE - transitions, unmetered);
            children += Math.min(Long.MAX_VALUE - children, paid);
            forwarded += advance;
        }

        private double advance(long paid) {
            return forwarded + Math.max(0, paid - children);
        }

        // Called with the receiving queue locked. The first hop can mix
        // local work with child receipts. Only a pure relay may propagate
        // its child's outstanding spread through to the next hop.
        private double priceAt(Ticket owner, double advance, long paid, long preference) {
            double service = owner.price(advance, paid, preference, spread);
            if (owner == ticket && paid != children) spread = 0;
            return service;
        }

        @Override
        public void close() {
            if (closed) return;
            if (observation != null) observation.close();
            budget.leaveTurn(this, outer);
            closed = true;
            long used = budget.turnTicks() - start - separate;
            if (used < 0) used = Long.MAX_VALUE;
            if (!relay) {
                lanes = 1;
                var meter = budget.measuredWorker().management;
                meter.leaves++;
                if (used == 0 && separate == 0) {
                    meter.empty++;
                    transitions = 1;
                }
            }
            long paid = used + Math.min(Long.MAX_VALUE - used, transitions);
            if (remote != null) {
                // The immutable route owns this interval, even when a
                // later lease of the same ticket happens to run inline.
                // Exclude it once from all enclosing local clock deltas.
                for (Turn t = outer; t != null; t = t.outer) t.separate += used;
                double advance = advance(paid);
                for (var r = remote; r != null; r = r.parent()) {
                    long siblings = r.parent == null ? 0 : r.rivals - r.parent.rivals;
                    advance = r.ticket.receiveService(advance, siblings, paid,
                            r == remote ? Math.max(focus, r.focus) : r.focus, quantum, r.competitor, this);
                }
                return;
            }
            synchronized (AnytimeQueue.this) {
                // A zero-work dependency transition yields its place, but
                // never debits the search account. Estimate the next atomic
                // visit only from overshoots, not from a whole catch-up run.
                if (!donated && used > 0) {
                    if (quantum == ticket.cost) ticket.cost += (used - ticket.cost) / 2;
                    else if (used > quantum) ticket.cost += (used - quantum) / 2;
                }
                // Only local work adds a new charge. A relay can advance
                // by zero when a sibling is still on the same service.
                double service = priceAt(ticket, advance(paid), paid, focus);
                // Inside a delegated request, settle internal competitors
                // locally. The lending turn already meters the worker delta.
                // Do not forward a second discount, focus or new lanes.
                if (outer == null || outer == budget.measuredWorker().requestTurn) {
                    if (outer != null) outer.transitions += Math.min(Long.MAX_VALUE - outer.transitions, transitions);
                    if (lanes > 0) ticket.lanes = lanes;
                    ticket.settle(service, ticket.competitor);
                } else {
                    double forwardedService = ticket.forward(service, ticket.rivals, ticket.competitor, this);
                    outer.receive(paid, transitions, forwardedService, lanes, spread);
                }
                // A view can still owe the end of a tournament round.
                // Rotating at every intermediate zero would open one
                // unpaid round per equivalent encoding before any settles.
                if (!variants || service > 0 || paid == 0) ticket.order = sequence++;
                ticket.progress = progress && used > 0;
                ticket.active = ticket.leased = false;
                settled();
                if (ticket.probe != null) ticket.probe.pending(!ticket.done, ticket.ready);
            }
        }
    }
}
