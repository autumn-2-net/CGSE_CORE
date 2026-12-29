// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.function.Consumer;

/**
 * Purchase decisions for the physical count portfolio. Each visit advances one
 * resumable strategy. The first word and later offers share an order, request
 * domain and paid archive. The archive never starts a solver.
 */
final class CountPayments<K> implements AutoCloseable {
    private enum Task { PREFIX, SEEDS, MIX, LOAN, SOURCES, BALANCE, PRUNE, PERIOD, TRANSFER, FUND, OPENINGS, ENTRY, MASKS, FRESH, ORDER }

    private final GraphCompiler<K> compiler;
    private final CountPrefix<K> prefix;
    private final GraphPlan<K> request;
    private final Map<K, Long> stock;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean force, ignoreTarget;
    private final PlanningBudget budget;
    private final AnytimeQueue queue;
    private final Set<Trial> trials = new LinkedHashSet<>();
    private Trial awaiting;
    private Iterator<K> orderGaps;
    private boolean cyclic, terminal, raw;
    private GraphPlan<K> priced;
    private Iterator<K> outstanding;
    private Map<K, Long> mandatory, held;
    private PaymentBook<K> book;
    private SeedPortfolio<K> seeds;
    private GraphPlan<K> carry, consumed;
    private boolean seedScheduled;
    private RefillProducerOrder<K> order;
    private boolean ownOrder, ranked, initial, imported, active, closed;
    private boolean minimum, replace = true, feedback, defer, unchanged, unitMinimum;
    private boolean exploreAllocations;
    private RefillBoundaryDiagnostics<K> diagnostics;
    private GraphPlan<K> last, finished, initialResult;
    private Consumer<GraphPlan<K>> publish;
    private long memory;

    private CountPrefix<K> mixture, loan, fresh;
    private CountSourceMoves<K> sources;
    private CountOpenings<K> openings;
    private CountFunding<K> entry, funding;
    private BalanceTrial<K> balance;

    CountPayments(GraphCompiler<K> compiler, GraphPlan<K> previous, Map<K, Long> stock,
                  Set<K> external, Set<String> excluded, boolean force, boolean ignoreTarget, PlanningBudget budget) {
        this(compiler, new CountPrefix<>(compiler, previous, stock, external, excluded, force, ignoreTarget, budget),
                stock, external, excluded, force, ignoreTarget, budget);
    }

    private CountPayments(GraphCompiler<K> compiler, CountPrefix<K> prefix, Map<K, Long> stock,
                          Set<K> external, Set<String> excluded, boolean force, boolean ignoreTarget, PlanningBudget budget) {
        this.compiler = compiler;
        this.prefix = prefix;
        this.request = prefix.suffix();
        this.stock = stock;
        this.external = external;
        this.excluded = excluded;
        this.force = force;
        this.ignoreTarget = ignoreTarget;
        this.budget = budget;
        mandatory = request.seeds();
        queue = new AnytimeQueue(budget);
        feedback = compiler.mode() == GraphMode.FULL;
    }

    static <K> CountPayments<K> fromRequest(GraphCompiler<K> compiler, K target, long amount,
            Map<K, Long> stock, Set<K> external, Map<K, Long> seeds, Set<String> excluded,
            boolean preserve, boolean force, PlanningBudget budget) {
        var prefix = CountPrefix.fromRequest(compiler, target, amount, stock, external, seeds, excluded, preserve, force, budget);
        return new CountPayments<>(compiler, prefix, stock, external, excluded, force, false, budget);
    }

    static <K> boolean needed(GraphCompiler<K> compiler, GraphPlan<K> plan, boolean sources) {
        if (plan.feasible() || plan.missingExact().isEmpty()) return false;
        return !(plan.steps() instanceof PlanStep.Batch) || sources && compiler.producers(plan.target()).size() > 1 ||
                CountPrefix.hasProducibleMissing(compiler, plan);
    }

    CountPayments<K> requestedSeeds(Map<K, Long> seeds) {
        mandatory = seeds;
        prefix.requestedSeeds(seeds);
        return this;
    }

    // Nested bootstrap requests expose the first loan without recursively
    // exploring fresh production domains. Restricted graphs never run cycles.
    CountPayments<K> bootstrap() { replace = feedback = false; return this; }
    CountPayments<K> atMinimum() { minimum = true; return this; }
    CountPayments<K> exploreAllocations(boolean enabled) { exploreAllocations = enabled; return this; }
    CountPayments<K> publishTo(Consumer<GraphPlan<K>> subscriber) { publish = subscriber; return this; }
    CountPayments<K> deferDiagnostics() { defer = true; return this; }

    // Only a verified word for this request can enter the seed portfolio.
    // Its optimization is a peer of count, source and ordering moves. A
    // seed lower bound is local to its funding assumptions.
    void optimizeSeeds() {
        if (prefix.goalConstruction() || ignoreTarget) throw new IllegalStateException("Unpriced request");
        seeds = new SeedPortfolio<>(compiler, request, stock, mandatory, external, excluded, force, budget);
        seeds.publishTo(this::receiveSeeds);
    }

    void inherit(GraphPlan<K> previous) {
        if (previous != null && !done && !closed && diagnostics == null && !ignoreTarget && carry == null)
            carry = previous;
    }

    private void receiveSeeds(GraphPlan<K> plan) {
        if (plan != null && (PlanRetention.sameWitness(plan, request) || seeds.productionVerifiedResult(plan))) {
            book.offer(plan, true);
        }
    }

    boolean incorporated(GraphPlan<K> plan) {
        return consumed != null && !book.busy() && PlanRetention.sameArchive(consumed, plan);
    }

    void retainUnchanged(boolean originalInfeasible) {
        unchanged = !prefix.goalConstruction() && !ignoreTarget;
        if (!unchanged) return;
        prefix.retainUnchanged();
        unitMinimum = originalInfeasible && prefix.terminalOriginal() &&
                request.netProductionVerified() && PlanRetention.unitBill(request);
    }

    CountPayments<K> reuseSuffix(GraphPlan<K> paid, SequenceSummary<K> summary) {
        prefix.reuseSuffix(paid, summary);
        return this;
    }

    boolean step() {
        if (done) return true;
        budget.checkpoint();
        try (var retained = book == null || diagnostics != null ? null : budget.retained(book)) {
            if (book == null) {
                held = ignoreTarget && stock.containsKey(request.target()) ?
                        PlanningInventory.withAmount(stock, request.target(), java.math.BigInteger.ZERO) : stock;
                book = new PaymentBook<>(compiler, request, held, external, mandatory, excluded, force, this::produced, budget);
            }
            if (book.complete()) return finish(book.result());
            if (book.busy()) { book.step(); return false; }
            if (initial && order != null && !ranked && !(ranked = order.step())) return false;
            if (initial && !priceBoundary()) return false;
            if (awaiting != null) {
                var origin = awaiting;
                var checked = book.receipt();
                if (checked != null && !PlanRetention.sameWitness(checked, origin.base)) {
                    if (origin.kind == Task.SOURCES || origin.kind == Task.TRANSFER) {
                        if (!changedAllocation(origin, checked)) return false;
                    } else adjust(checked, origin.kind);
                }
                if (origin.transfers != null) origin.transfers.reviewed(checked);
                awaiting = null;
                orderGaps = null;
                return false;
            }
            if (!imported) {
                imported = true;
                if (!prefix.goalConstruction()) {
                    if (unchanged) book.restore();
                    else book.offer(request, false);
                    return false;
                }
            }
            if (carry != null) {
                book.offer(carry, true);
                consumed = carry;
                carry = null;
                return false;
            }
            if (!initial && seeds == null) return start();
            if (seeds != null && !seedScheduled) {
                add(Task.PREFIX, request);
                add(Task.SEEDS, request);
                seedScheduled = true;
            }
            if (initial && !active) {
                var paid = book.result();
                if (paid == null) return finish(null);
                schedule(paid);
                active = true;
            }
            var task = queue.select();
            if (task != null) {
                try (var turn = task.begin()) {
                    @SuppressWarnings("unchecked") var trial = (Trial) task.key();
                    var before = book.result();
                    if (trial.satisfied() || trial.advance()) {
                        task.finish();
                        if (trial.kind == Task.ORDER) {
                            trials.remove(trial);
                            trial.close();
                            budget.release(256);
                            memory -= 256;
                        }
                    }
                    if (book.result() != before) turn.progress();
                }
                return false;
            }
            return describe();
        } finally {
            var paid = result();
            if (publish != null && paid != null && paid != last && (finished != null || book != null && book.result() != null)) {
                last = paid;
                publish.accept(paid);
            }
        }
    }

    private boolean produced(K key) {
        if (order != null && ranked && order.get(key) != null) return order.produces(key);
        return !compiler.producers(key).isEmpty();
    }

    // Each paid primary has one support boundary, shared by all price
    // generators. Never rescan it just because its option list changed.
    private boolean priceBoundary() {
        var primary = book.result();
        if (primary == null || PlanRetention.sameWitness(priced, primary)) return true;
        if (outstanding == null) {
            raw = true;
            outstanding = primary.missingExact().keySet().iterator();
        }
        while (outstanding.hasNext()) {
            budget.check();
            var item = outstanding.next();
            if (produced(item)) {
                raw = false;
                terminal = false;
                priced = RefillFrontier.flat(primary);
                outstanding = null;
                return true;
            }
            raw &= compiler.producers(item).isEmpty();
            if (!budget.continueTurn()) return false;
        }
        terminal = true;
        priced = RefillFrontier.flat(primary);
        outstanding = null;
        return true;
    }

    private boolean start() {
        if (minimum) {
            initialResult = request;
        } else {
            if (!prefix.step()) return false;
            initialResult = prefix.result();
            order = prefix.order();
            ranked = order != null;
            if (initialResult != null && (initialResult != request || !prefix.terminalOriginal())) {
                boolean trusted = prefix.summary() != null && (prefix.goalConstruction() || unchanged);
                book.offer(initialResult, trusted);
            }
        }
        initial = true;
        if (initialResult == null) {
            if (seeds == null) return finish(book.result());
            initialResult = request;
        }
        if (order == null && (minimum || !prefix.terminalOriginal())) {
            order = new RefillProducerOrder<>(compiler, initialResult.missingExact().keySet(), external, excluded, budget);
            ownOrder = true;
            order.manufacture(request.target());
        }
        return false;
    }

    private void schedule(GraphPlan<K> paid) {
        cyclic = order != null && order.hasCycles() && compiler.mode() == GraphMode.FULL;
        if (minimum) {
            if (cyclic && paid.recipes().size() > 1) add(Task.PERIOD, paid);
            if (replace) add(Task.SOURCES, paid);
            return;
        }
        if (prefix.pendingLoan()) add(Task.LOAN, initialResult);
        if (prefix.mixtureOpportunity()) add(Task.MIX, initialResult);
        if (replace) add(Task.SOURCES, paid);
        if (unchanged && !PlanRetention.sameWitness(request, paid)) reorder(request);
        adjust(paid, null);
        if (replace && order != null) add(Task.OPENINGS, paid);
    }

    // Payment changes, count changes and timetable changes are different
    // events. Start consumers from the verified word that generated the
    // event, even if it trades one input for another and isn't the leader.
    // An ordering never starts another source search or orders itself.
    private boolean feed, surplus;
    private boolean changedAllocation(Trial origin, GraphPlan<K> paid) {
        if (!feedback || paid.feasible()) return true;
        var transfer = origin.transfers;
        var summary = transfer == null ? sources.offeredSummary() : transfer.proposal().summary;
        if (summary == null) return true;
        if (orderGaps == null) {
            feed = surplus = false;
            orderGaps = paid.missingExact().keySet().iterator();
        }
        do {
            if (!orderGaps.hasNext()) {
                if (transfer == null) {
                    if (surplus && paid.recipes().size() > 1) add(Task.ORDER, paid);
                } else if (feed) {
                    // Exchanging carriers can expose a new upstream payment.
                    // Reuse the prefix generator on this word, not on the leader.
                    add(Task.FUND, paid);
                } else {
                    // Even with no surplus a different count vector may work.
                    reorder(paid);
                    if (surplus && paid.recipes().size() > 1) add(Task.PERIOD, paid);
                }
                return true;
            }
            budget.check();
            var key = orderGaps.next();
            var node = order == null ? null : order.get(key);
            feed |= node != null && !node.cycle && !node.sources.isEmpty();
            var floor = java.math.BigInteger.valueOf(mandatory.getOrDefault(key, 0L));
            if (key.equals(paid.target())) floor = floor.add(java.math.BigInteger.valueOf(paid.amount()));
            surplus |= summary.delta(key).add(paid.initialExact().get(key)).compareTo(floor) > 0;
        } while (budget.continueTurn());
        return false;
    }

    private void adjust(GraphPlan<K> paid, Task origin) {
        if (minimum || paid.feasible()) return;
        if (origin == Task.MASKS || origin == Task.ENTRY || origin == Task.BALANCE ||
                origin == null || origin == Task.FRESH || origin == Task.MIX) {
            add(Task.PRUNE, paid);
        } else if (origin != Task.PRUNE) return;
        reorder(paid);
        if (!cyclic || !feedback || terminal) return;
        add(Task.TRANSFER, paid);
        if (paid.recipes().size() > 1) add(Task.PERIOD, paid);
    }

    private void reorder(GraphPlan<K> plan) {
        // A producer outside the chosen support can give every material a
        // finite rank. The selected word may still borrow before it returns.
        if (feedback && !plan.feasible() && plan.recipes().size() > 1 &&
                CountPrefix.hasProducibleMissing(compiler, plan)) add(Task.ORDER, plan);
    }

    private void add(Task key, GraphPlan<K> plan) {
        budget.reserve(256);
        memory += 256;
        var trial = new Trial(key, plan);
        trials.add(trial);
        queue.add(trial);
    }

    private final class Trial implements AutoCloseable {
        private final Task kind;
        private final GraphPlan<K> base;
        private GraphPlan<K> offered;
        private RefillWordPruning<K> prune;
        private CountTransfers<K> transfers;
        private CountPrefix<K> refill;
        private CountPeriodOrder<K> period;
        private AllocationSearch.Candidate<K> packet;
        private CountReordering<K> schedule;

        Trial(Task kind, GraphPlan<K> base) {
            this.kind = kind;
            this.base = RefillFrontier.flat(base);
        }

        // These searches repair an existing intermediate shortage. A
        // competing source or startup payment can discharge it entirely.
        // Retain independent count reductions of the surviving word.
        boolean satisfied() {
            return terminal && switch (kind) {
                case OPENINGS, ENTRY, MASKS, TRANSFER, PERIOD -> true;
                case PRUNE -> !PlanRetention.sameWitness(priced, base);
                default -> false;
            };
        }

        private boolean offer(GraphPlan<K> plan, boolean done) {
            if (plan == null || plan == base || plan == offered) return done;
            offered = plan;
            book.offer(plan, false);
            awaiting = this;
            return done;
        }

        boolean advance() {
            boolean done;
            switch (kind) {
                case PREFIX -> {
                    start();
                    return initial;
                }
                case SEEDS -> { return seeds.step(); }
                case SOURCES -> {
                    boolean atPriceBound = minimum || unitMinimum && retainsTerminal(base);
                            if (sources == null) {
                        sources = new CountSourceMoves<>(compiler, base, stock, external, excluded, force, ignoreTarget,
                                budget, order != null && order.get(request.target()) != null ? order : null);
                        if (atPriceBound && PlanRetention.unitBill(base)) sources.exchangeUnits();
                        if (exploreAllocations) sources.exploreAllocations();
                    }
                    done = sources.step();
                    if (sources.offered() != null) book.borrow(sources.completedOrder());
                    if (done) {
                        if (order == null) order = sources.completedOrder();
                        if (!atPriceBound && sources.coupled() && feedback && force && excluded.isEmpty())
                            add(Task.BALANCE, sources.result());
                    }
                    return offer(sources.offered(), done);
                }
                case BALANCE -> {
                    if (balance == null) {
                        balance = new BalanceTrial<>(compiler, base.target(), base.amount(), held, external,
                                base.preserveSeeds(), true, budget, System.nanoTime());
                        balance.improve(base, mandatory);
                    }
                    if (!balance.step()) return false;
                    return offer(balance.result(), true);
                }
                case MIX -> {
                    if (mixture == null) mixture = prefix.mixture();
                    return mixture.step() && offer(mixture.result(), true);
                }
                case LOAN -> {
                    if (loan == null) loan = prefix.restart();
                    return loan.step() && offer(loan.result(), true);
                }
                case PRUNE -> {
                    if (prune == null) {
                        var catalogue = compiler.mode() == GraphMode.FULL ? compiler.verificationCatalog() : compiler.catalog();
                        prune = new RefillWordPruning<>(base, stock, external, force, ignoreTarget, budget,
                                base == prefix.result() ? prefix.summary() : null)
                                .startupCatalog(catalogue, excluded).graphMode(compiler.mode());
                    }
                    done = prune.step();
                    return offer(prune.result(), done);
                }
                case PERIOD -> {
                    if (packet == null) {
                        if (period == null) period = new CountPeriodOrder<>(order, base.steps(), base.recipes(),
                                base.knownPatternTimes(), base.target(), held, base.missingExact().keySet(), budget);
                        if (!period.step()) return false;
                        if (period.result() == null) return true;
                        packet = new AllocationSearch.Candidate<>(period.result(), base.recipes(), base.target(),
                                base.amount(), held, mandatory, external, base.preserveSeeds(), force, true, budget,
                                System.nanoTime(), compiler.mode()).countContract(compiler, excluded, mandatory, null);
                        return false;
                    }
                    if (!packet.step()) return false;
                    offer(packet.plan, true);
                    book.borrow(packet);
                    return true;
                }
                case FUND -> {
                    if (refill == null)
                        refill = CountPrefix.alternative(compiler, base, held, external, excluded, force, false, budget, order);
                    return refill.step() && offer(refill.result(), true);
                }
                case TRANSFER -> {
                    if (transfers == null) transfers = new CountTransfers<>(compiler, base, order,
                            held, mandatory, external, excluded, force, exploreAllocations, budget);
                    if (transfers.step()) return true;
                    var assembly = transfers.proposal();
                    if (assembly != null) {
                        offer(assembly.plan, false);
                        book.borrow(assembly);
                    }
                    return false;
                }
                case ORDER -> {
                    if (schedule == null) {
                        schedule = new CountReordering<>(compiler, base, held, external, mandatory, excluded, force, budget);
                        if (PlanRetention.sameWitness(base, prefix.result())) schedule.summary(prefix.summary());
                    }
                    done = schedule.step();
                    offer(schedule.offered(), done);
                    if (schedule.offered() != null) book.borrow(schedule);
                    return done;
                }
                case OPENINGS -> {
                    if (openings == null) openings = new CountOpenings<>(order, base, external, budget);
                    if (!openings.index()) return false;
                    if (openings.produced()) add(Task.MASKS, base);
                    if (feedback && openings.hasCycles()) {
                        if (!prefix.goalConstruction()) add(Task.FRESH, base);
                        if (openings.allInCycles(base) && !held.containsKey(request.target()) && !external.contains(request.target()))
                            add(Task.ENTRY, base);
                    }
                    return true;
                }
                case ENTRY -> {
                    if (entry == null) {
                        var routes = compiler.producers(request.target());
                        if (routes.size() != 1 || excluded.contains(routes.get(0).id())) return true;
                        entry = CountFunding.entry(compiler, base, routes.get(0), held, external, mandatory, excluded, force, budget);
                    }
                    return entry.step() && offer(entry.result(), true);
                }
                case MASKS -> {
                    if (funding == null) {
                        if (!openings.next(book.result())) return false;
                        if (!openings.ready()) return true;
                        var cell = openings.coordinate();
                        funding = cell == null ?
                                CountFunding.terminals(compiler, book.result(), held, mandatory, external, openings.domain(),
                                        excluded, force, budget) :
                                CountFunding.prefix(compiler, book.result(), cell, held, mandatory, external, openings.domain(),
                                        excluded, force, budget);
                    }
                    if (!funding.step()) return false;
                    var plan = funding.result();
                    if (plan != null) memory += funding.takeCharge();
                    funding.close(); funding = null;
                    openings.release();
                    return offer(plan, false);
                }
                case FRESH -> {
                    if (fresh == null) {
                        fresh = CountPrefix.fromRequest(compiler, base.target(), base.amount(), held, external,
                                mandatory, excluded, base.preserveSeeds(), force, budget);
                        if (order.get(base.target()) != null) fresh.borrow(order);
                    }
                    if (!fresh.step()) return false;
                    var replacement = fresh.result();
                    if (replacement == null) return true;
                    return offer(replacement, true);
                }
            }
            throw new IllegalStateException("Unknown payment proposal");
        }

        @Override public void close() {
            if (transfers != null) transfers.close();
            if (refill != null) refill.close();
            if (packet != null) packet.close();
            if (period != null) period.close();
            if (schedule != null) schedule.close();
            if (prune != null) prune.close();
        }
    }


    private boolean describe() {
        var paid = book.result();
        if (paid == null || paid.feasible()) return finish(paid);
        if (order == null) return finish(PlanRetention.terminalResult(paid));
        // Policy comparison only needs to know whether every purchased
        // item is terminal. Do not build a source view for losing trials.
        if (defer) return finish(raw ? PlanRetention.terminalResult(paid) : paid);
        if (diagnostics == null) {
            diagnostics = new RefillBoundaryDiagnostics<>(paid, compiler, order, budget);
        }
        return diagnostics.step() && finish(diagnostics.result());
    }

    private boolean done;
    private boolean finish(GraphPlan<K> plan) {
        done = true;
        finished = plan;
        return true;
    }

    GraphPlan<K> result() {
        if (finished != null) return finished;
        if (diagnostics != null) return diagnostics.result();
        var active = book == null ? null : book.result();
        return active == null && unchanged ? request : active;
    }

    boolean retainsTerminal(GraphPlan<K> plan) {
        return prefix.terminalOriginal() && PlanRetention.sameWitness(request, plan) && PlanRetention.preview(plan);
    }

    boolean checkedOptions(GraphPlan<K> plan) {
        if (book == null || plan == null || book.result() == null) return false;
        // Only an issued bundle carries approval. Annotation may replace
        // the report objects, never the physical words or the inventory.
        return plan == finished || book.result().alternatives() == plan.alternatives()
                || diagnostics != null && plan.alternatives() == diagnostics.result().alternatives();
    }

    boolean rotatedOpening(GraphPlan<K> previous) {
        return minimum && cyclic && PlanRetention.sameWitness(request, previous)
                && result() != null && !PlanRetention.sameWitness(request, result());
    }

    boolean diagnosing() { return diagnostics != null; }

    RefillBoundaryDiagnostics.Pending<K> takeDiagnostics() {
        if (!done || !defer || order == null) return null;
        defer = false;
        return new RefillBoundaryDiagnostics.Pending<>(compiler, order, budget);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (diagnostics != null) diagnostics.close();
        if (book != null) book.close();
        if (seeds != null) seeds.close();
        if (balance != null) balance.close();
        if (entry != null) entry.close();
        if (funding != null) funding.close();
        if (openings != null) openings.close();
        if (fresh != null) fresh.close();
        trials.forEach(Trial::close);
        if (mixture != null) mixture.close();
        if (loan != null) loan.close();
        if (sources != null) sources.close();
        if (ownOrder) order.close();
        prefix.close();
        budget.release(memory);
    }
}
