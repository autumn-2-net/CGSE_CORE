// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedProof.Claim.*;

/**
 * Optional continuation, owned by one frozen FULL request and one word.
 * The physical result is visible before this starts. Each successful claim
 * can be committed independently of more expensive or interrupted rounds.
 */
final class CapturedCertification<K> implements AutoCloseable {
    private enum Phase { READ, STOCK, TYPES, UNITS, SEEDS, SEED_UNITS, PRICE, SEARCH, CHECK, INVOICE, DONE }

    // Only facts observable on a checked physical word can shape a proof.
    // Archived words have the same data and need no compiler or continuation.
    private record Word<K>(Map<K, BigInteger> initial, Map<K, Long> seeds, boolean preserve,
                           Map<String, GraphRecipe<K>> recipes) {
        static <K> Word<K> from(GraphPlan<K> plan) {
            return PlanRetention.usable(plan)
                    ? new Word<>(plan.initialExact(), plan.seeds(), plan.preserveSeeds(), plan.recipes()) : null;
        }
    }

    private final CapturedBounds.Order<K> order;
    private GraphPlan<K> live;
    private Word<K> word;
    private boolean early;
    private Map<K, BigInteger> bill;
    private final PlanningBudget budget;
    private final int sourceSize;
    private final java.util.function.IntFunction<CapturedBounds.Rule<K>> source;
    private final List<CapturedBounds.Rule<K>> rules = new ArrayList<>();
    private final CapturedBounds<K> bounds;
    private final EnumSet<CapturedProof.Claim> claims = EnumSet.noneOf(CapturedProof.Claim.class);
    private CapturedBounds.Facts<K> paid = CapturedBounds.Facts.empty();
    private CapturedBounds.Price<K> price = CapturedBounds.Price.empty();
    private AlgorithmTrace.Probe priceSource;
    private int inheritedClaims;
    private Set<K> protectedKeys;
    private Iterator<K> keys;
    private Iterator<CapturedBounds.Price<K>> priorPrices;
    private Phase phase = Phase.READ;
    private Phase afterSeeds;
    private boolean checkedStartup;
    // A stronger quantity bound need not imply a previously certified
    // support bound. Never replace a cut that another obligation used.
    private final List<CapturedBounds.Price<K>> checked = new ArrayList<>();
    // Each bound is independent. Replacing the latest price must not
    // forget keys justified by a different price on the same invoice.
    private final Set<K> needed = new HashSet<>(), tight = new HashSet<>();
    private final Set<K> triedType = new HashSet<>(), triedUnit = new HashSet<>();
    private record Margin<K>(CapturedBounds.LotCut<K> cut, BigInteger excess) {}
    private final List<Margin<K>> margins = new ArrayList<>();
    private CapturedBounds.LotCut<K> cut;
    private BigInteger linear;
    private CapturedBounds.Floor<K> floor;
    private CapturedBounds<K>.Units.Lots lots;
    private CapturedBounds<K>.Units units;
    private boolean direct, triedDirect, triedSupport, residual, propagated, pricedStacks;
    private final Set<K> materials = new HashSet<>();
    private long memory, pendingPriceBytes;
    private int at;

    CapturedCertification(List<CapturedCatalog.Entry<K>> entries, CapturedBounds.Order<K> order,
                          GraphPlan<K> plan, PlanningBudget budget) {
        this(order, budget, entries.size(), index -> {
            var recipe = entries.get(index).recipe();
            return recipe.captureBounded() ? null : new CapturedBounds.Rule<>(recipe);
        });
        early = plan == null;
        bind(plan);
    }

    // A loan of the delivery key changes the stock coordinate fixed by
    // both objectives. Keep its physical preview with the publisher, but
    // give the proof search just the original-stock query, as on resume.
    private void bind(GraphPlan<K> plan) {
        bill = plan == null ? Map.of() : CapturedProof.refillBill(plan.missingExact(), order.target());
        live = plan != null && (plan.status().executable() || !bill.isEmpty()) ? plan : null;
        word = Word.from(live);
    }

    // The caller has replayed this immutable certificate against an independent target.
    static CapturedCertification<Integer> resume(CapturedProof.Admission input, PlanningBudget budget) {
        var base = input.proof();
        var req = base.request();
        var patterns = base.snapshot().patterns();
        var order = new CapturedBounds.Order<>(req.target(), req.amount(), req.stock(), req.external(),
                req.requiredSeeds(), req.forceCraft());
        var continuation = new CapturedCertification<>(order, budget, patterns.size(), i -> {
            var pattern = patterns.get(i);
            return pattern.complete() ? new CapturedBounds.Rule<>(pattern.inputs(), pattern.outputs(), pattern.external()) : null;
        });
        var prior = base.evidence();
        continuation.bill = CapturedProof.refillBill(prior.bill(), req.target());
        continuation.claims.addAll(prior.claims());
        continuation.inheritedClaims = prior.claims().size();
        // A target loan admits only a stock query. Do not treat this
        // conditional execution as a funded word when its bill is hidden.
        if (prior.conditional() != null && continuation.bill.isEmpty()) return continuation;
        var witness = base.witness() != null ? base.witness() : prior.conditional();
        if (witness != null)
            continuation.word = new Word<>(witness.initial(), witness.seeds(), req.preserve(), witness.recipes());
        continuation.checkedStartup = input.accounted();
        // Admission has already checked all inequalities. A bound can
        // separate a whole set of purchases without forcing a single key.
        // Defer this optional inference to the continuation's own budget.
        if (prior.bill().size() > 1 && !prior.valuations().isEmpty() && !prior.claims().contains(REFILL_TYPES))
            continuation.priorPrices = prior.valuations().stream().map(CapturedProof.Valuation::price).iterator();
        if (prior.claims().contains(ORIGINAL_INFEASIBLE) && CapturedBounds.unitBill(continuation.bill) &&
                !prior.projections().isEmpty() &&
                prior.projections().get(0).claim() == ORIGINAL_INFEASIBLE && !prior.claims().contains(REFILL_PARETO))
            continuation.stockRows = prior.projections().get(0);
        continuation.needed.addAll(input.needed());
        continuation.tight.addAll(input.tight());
        return continuation;
    }

    private CapturedCertification(CapturedBounds.Order<K> order, PlanningBudget budget, int sourceSize,
                                  java.util.function.IntFunction<CapturedBounds.Rule<K>> source) {
        this.source = source;
        this.sourceSize = sourceSize;
        this.order = order;
        this.budget = budget;
        bounds = new CapturedBounds<>(rules, order, () -> budget.charge(1), n -> {
            if (n.bitLength() > Long.SIZE) budget.charge((n.bitLength() - 1L) / Long.SIZE);
        });
    }

    CapturedBounds.Facts<K> paid() { return paid; }

    // The full index is borrowed between the stock proof and attachment
    // to a physical word. An opening-only proof may lack this index.
    private boolean indexedStock() {
        return early && rules.size() == sourceSize && paid.has(ORIGINAL_INFEASIBLE);
    }

    /** Reject just this purchase box, never the unbounded refill problem. */
    boolean excludes(Map<K, BigInteger> caps) {
        return indexedStock() && bounds.blocked(caps, null, null);
    }

    // A positive exact price at equality, or a failed optimistic closure
    // after removing one unit, proves tightness for this single-key bill.
    private Map<K, BigInteger> tightBill;
    boolean tightSingle(Map<K, BigInteger> payment) {
        if (payment.size() != 1 || !indexedStock()) return false;
        var key = payment.keySet().iterator().next();
        if (order.target().equals(key) || order.external().contains(key)) return false;
        var floor = paid.floor();
        if (floor != null) budget.charge(1);
        if ((floor == null || !floor.lower().equals(floor.debit(key, payment.get(key)))) &&
                !bounds.blocked(payment, key, null)) return false;
        tightBill = payment;
        return true;
    }

    Set<K> startupKeys() {
        return checkedStartup && protectedKeys != null && bounds.requiredSeedsCovered(word.seeds()) ? protectedKeys : null;
    }

    // A checked original-stock cut precedes the bill. Its slope can certify
    // quantities on the later physical word without repeating compilation.
    void attach(GraphPlan<K> verified, CapturedBounds.Facts<K> facts) {
        if (!early || !paid.has(ORIGINAL_INFEASIBLE) || verified.status().executable())
            throw new PlanChannel.Conflict();
        paid = facts;
        claims.addAll(facts.claims());
        early = false;
        bind(verified);
        if (bill.isEmpty()) { phase = Phase.DONE; return; }
        if (tightBill != null && tightBill.equals(bill)) tight.addAll(bill.keySet());
        keys = bill.keySet().iterator();
        phase = price.present() ? Phase.INVOICE : Phase.TYPES;
    }

    private boolean reserve(long bytes) {
        if (bytes < 0 || !budget.tryReserve(bytes)) return false;
        memory += bytes;
        return true;
    }

    // The proof model borrows immutable candidate lists. Maps and wide
    // amounts are allocated by key; only sparse incidence needs edge space.
    private boolean admit(K key) {
        if (materials.contains(key)) return true;
        if (!reserve(896)) return false;
        materials.add(key);
        return true;
    }

    // Share only the primary word whose prefix was inspected. An archive
    // substitution or a different bill cannot inherit this evidence.
    void startup(GraphPlan<K> accounted) {
        checkedStartup = PlanRetention.sameWitness(accounted, live);
    }

    // Even an attached word whose quantity bounds follow from an earlier
    // inventory separator can have independent seed obligations.
    private Phase seedsThen(Phase next) {
        if (afterSeeds != null || word == null || !word.preserve() ||
                claims.contains(SEED_TYPES) && claims.contains(SEED_PARETO)) return next;
        afterSeeds = next;
        return Phase.SEEDS;
    }

    static final String WORD_PRICE = "capture.word_price";
    static final String PROJECTION = "capture.projection";
    static final String PRICE_LP = "capture.price_lp";

    private final List<CapturedProof.Projection<K>> proved = new ArrayList<>();
    private CapturedProof.Projection<K> stockRows;
    private TaskGroup searches;

    private boolean settled() {
        return claims.contains(ORIGINAL_INFEASIBLE) &&
                (bill.isEmpty() || claims.contains(REFILL_TYPES) && claims.contains(REFILL_PARETO));
    }

    // The two boxes coincide. Export both scope labels over one immutable
    // row trace so independent replay still checks each claim separately.
    private void priceUnit() {
        var stock = stockRows;
        stockRows = null;
        if (!reserve(64)) return;
        var key = bill.keySet().iterator().next();
        proved.add(new CapturedProof.Projection<>(REFILL_PARETO, key, stock.rows(), stock.pooled()));
        tight.add(key);
        claims.add(REFILL_PARETO);
    }

    boolean step() {
        if (phase == Phase.SEARCH) {
            boolean finished = searches.step() == TaskState.FINISHED;
            // A price is a proposal. The order checks it against every rule
            // before any solver can use its margins or publish a claim.
            if (phase == Phase.CHECK) return false;
            if (!finished && !settled()) return false;
            searches.close();
            return true;
        }
        if (!ordinaryStep()) return false;
        // Never spend search work on the early stock gate or a partial index.
        if (early || phase == Phase.READ || rules.size() != sourceSize ||
                word != null && bill.isEmpty() || settled()) return true;
        // A direct bound can leave a support question for the integer model.
        // If a solver submitted the price, resume its unfinished peers.
        schedule(false);
        return false;
    }

    private void schedule(boolean prices) {
        if (searches == null) {
            searches = new TaskGroup(budget, this);
            if (prices && word != null && !bill.isEmpty() && units.alternatives() &&
                    !claims.contains(ORIGINAL_INFEASIBLE))
                searches.add(WORD_PRICE, new WordQuote());
            searches.add(PROJECTION, new Projection());
            if (prices) searches.add(PRICE_LP, new Separation());
        }
        phase = Phase.SEARCH;
    }

    // Only complete obligations enter the shared evidence. A price may be
    // checked between two projection steps, including partway through a
    // multi-key cut. Its publication must not expose that unfinished trace.
    private final class Projection implements TaskGroup.Task {
        private CapturedCountProjection<K> counts;
        private CapturedCountProjection<K>.Check question;
        private CapturedProof.Claim checking;
        private K subject;
        private Iterator<K> remaining;
        private final ArrayList<Integer> derivation = new ArrayList<>();
        private final List<CapturedProof.Projection<K>> pending = new ArrayList<>();
        private int rule;
        private boolean rowReserved;
        private long storage, rows;

        private boolean keep(long bytes) {
            if (!reserve(bytes)) return false;
            storage += bytes;
            return true;
        }

        @Override public TaskState step(TaskGroup.Cursor cursor) {
            return advance() ? TaskState.FINISHED : TaskState.YIELDED;
        }

        private boolean advance() {
            if (counts == null) {
                if (!keep(1024)) return true;
                counts = new CapturedCountProjection<>(order, budget::charge, this::keep, true);
            }
            if (rule < rules.size()) return !counts.add(rules.get(rule++));
            if (checking == null) {
                counts.seal();
                counts.index();
                if (claims.contains(ORIGINAL_INFEASIBLE)) return nextChallenge();
                checking = ORIGINAL_INFEASIBLE;
                question = counts.new Check(Map.of(), null, null);
                return false;
            }
            if (claims.contains(checking)) {
                discard();
                return nextChallenge();
            }
            if (checking == REFILL_PARETO && stockRows != null) priceUnit();
            if (question == null) {
                subject = remaining.next();
                boolean support = checking == REFILL_TYPES;
                if (!covers(subject, support))
                    question = support ? counts.new Check(Map.of(), null, subject) : counts.new Check(bill, subject, null);
                else if (!remaining.hasNext()) return commit();
                return false;
            }
            // Reserve the trace row before discovering a contradiction.
            if (!rowReserved && !reserve(64)) return true;
            rowReserved = true;
            boolean finished = question.step();
            if (question.blocked || question.tightening) {
                rowReserved = false;
                rows += 64;
                derivation.add(question.rowIndex);
            }
            if (!finished) return false;
            boolean blocked = question.blocked;
            question = null;
            if (blocked) {
                pending.add(new CapturedProof.Projection<>(checking, subject, derivation, counts.pooled()));
                derivation.clear();
                if (checking == ORIGINAL_INFEASIBLE || !remaining.hasNext()) return commit();
                return false;
            }
            if (checking != REFILL_TYPES) return true;
            discard();
            return nextChallenge();
        }

        private boolean commit() {
            proved.addAll(pending);
            if (checking == ORIGINAL_INFEASIBLE && CapturedBounds.unitBill(bill))
                stockRows = pending.get(0);
            pending.clear();
            rows = 0; // The receipt now owns the paid rows.
            claims.add(checking);
            publish();
            return nextChallenge();
        }

        private boolean nextChallenge() {
            if (bill.isEmpty() || checking == REFILL_PARETO) return true;
            if (checking != REFILL_TYPES && !claims.contains(REFILL_TYPES)) checking = REFILL_TYPES;
            else if (!claims.contains(REFILL_PARETO)) checking = REFILL_PARETO;
            else return true;
            remaining = bill.keySet().iterator();
            return false;
        }

        private void discard() {
            budget.release(rows);
            memory -= rows;
            rows = 0;
            pending.clear();
            derivation.clear();
            question = null;
        }

        @Override public void close() {
            discard();
            if (rowReserved) storage += 64;
            rowReserved = false;
            budget.release(storage);
            memory -= storage;
            storage = 0;
        }
    }

    private final class WordQuote implements TaskGroup.Task {
        private CapturedWordPrice<K> quote;
        private long reserved;

        @Override public TaskState step(TaskGroup.Cursor cursor) {
            if (quote == null) {
                long bytes = 512L + 512L * materials.size();
                if (!reserve(bytes)) return TaskState.FINISHED;
                reserved = bytes;
                quote = new CapturedWordPrice<>(rules, word.recipes().values(), units, budget);
            }
            if (!quote.step()) return TaskState.YIELDED;
            var candidate = quote.result();
            if (!candidate.present() || checked.contains(candidate)) return TaskState.FINISHED;
            linear = bounds.deficit(candidate);
            var gap = units.gap(candidate, linear);
            if (gap.signum() <= 0) {
                long bytes = 1024L + 1024L * units.rawKeys().size();
                if (!budget.tryReserveSpare(bytes)) return TaskState.FINISHED;
                memory += bytes;
                reserved += bytes;
                lots = units.new Lots();
            }
            cut = new CapturedBounds.LotCut<>(candidate, gap, Map.of());
            pendingPriceBytes = reserved;
            reserved = 0;
            offer(candidate, true);
            return TaskState.FINISHED;
        }

        @Override public void close() {
            if (quote != null) quote.close();
            budget.release(reserved);
            memory -= reserved;
            reserved = 0;
        }
    }

    private final class Separation implements TaskGroup.Task {
        private CapturedPriceSearch<K> model;

        // Tight prices must exclude EVERY one-unit decrement. The checked
        // word leaves at least its seeds at delivery. On a billed key above
        // the mandatory reserve we can remove one purchased unit
        // without changing any counts. The startup row for that key must
        // still be covered, even ignoring credits from ungated recipes.
        // This only rules out a separator, never a physical startup need.
        private boolean canSeparateBill(CapturedActivation<K> activation) {
            if (bill.isEmpty()) return false;
            var deficits = activation.deficits();
            if (fractionalSaving && deficits.isEmpty()) return false;
            if (word != null) for (var seed : word.seeds().entrySet()) {
                budget.charge(1);
                K key = seed.getKey();
                if (seed.getValue() > order.required().getOrDefault(key, 0L) &&
                        bill.getOrDefault(key, BigInteger.ZERO).compareTo(deficits.getOrDefault(key, BigInteger.ZERO)) > 0)
                    return false;
            }
            return true;
        }

        private Iterator<String> bindings;
        private Map<K, Long> firstDebit;
        private boolean fractionalSaving;
        private long bindingBytes;

        private void releaseDebits() {
            firstDebit = null;
            bindings = null;
            budget.release(bindingBytes);
            memory -= bindingBytes;
            bindingBytes = 0;
        }

        // This pass can skip optional separations, never establish a cut.
        // Only the live, checked word can supply this optional index.
        private boolean inspectDebits() {
            if (firstDebit == null) {
                var support = live.activeBindings();
                long bytes = 512L + 192L * bill.size();
                if (support == null || !budget.tryReserveSpare(bytes)) return true;
                memory += bytes;
                bindingBytes = bytes;
                firstDebit = new HashMap<>();
                bindings = support.iterator();
            }
            if (!bindings.hasNext() || fractionalSaving && triedUnit.size() == bill.size()) return true;
            budget.charge(1);
            var recipe = word.recipes().get(bindings.next());
            long q = 0;
            for (var input : recipe.inputs().entrySet()) {
                budget.charge(1);
                K key = input.getKey();
                if (!bill.containsKey(key)) continue;
                long debit = input.getValue() - recipe.configurationInputs().getOrDefault(key, 0L);
                if (debit <= 0) continue;
                q = Math.max(q, debit);
                // Closure caps each rule separately. Different fixed raw
                // debits prove that neither rule spends the entire supply.
                // Skip only that gate test, retaining the integer challenge.
                if (!units.alternatives() && units.rawKeys().contains(key)) {
                    var prior = firstDebit.putIfAbsent(key, debit);
                    if (prior != null && prior != debit) triedUnit.add(key);
                }
            }
            // Without startup prices the final LP must exclude EVERY one-unit
            // cut. Reducing this firing by 1/q saves a unit, with untouched
            // stock covering all lost outputs. This settles no integer claim.
            if (fractionalSaving || q == 0 || recipe.outputs().containsKey(order.target())) return false;
            for (var output : recipe.executionOutputs().entrySet()) {
                budget.charge(1);
                K key = output.getKey();
                if (order.external().contains(key)) continue;
                long lost = 1 + (output.getValue() - 1) / q;
                var initial = word.initial().getOrDefault(key, BigInteger.ZERO);
                if (PlanningInventory.exactAmount(order.stock(), key).compareTo(initial.add(BigInteger.valueOf(lost))) < 0)
                    return false;
            }
            fractionalSaving = true;
            return false;
        }

        @Override public TaskState step(TaskGroup.Cursor cursor) {
            boolean stock = !claims.contains(ORIGINAL_INFEASIBLE);
            if (!stock && (bill.isEmpty() || claims.contains(REFILL_PARETO))) return TaskState.FINISHED;
            if (model == null) {
                if (!bill.isEmpty() && live != null && word != null) {
                    if (!inspectDebits()) return TaskState.YIELDED;
                    releaseDebits();
                }
                var activation = bounds.activation();
                boolean tight = canSeparateBill(activation);
                if (!stock && !tight) return TaskState.FINISHED;
                model = new CapturedPriceSearch<>(rules, order, bill, stock, budget, activation, units);
                if (!tight) model.stockOnly();
            }
            if (!model.step(stock)) return TaskState.YIELDED;
            var candidate = model.price();
            if (candidate.present() && !checked.contains(candidate)) offer(candidate, false);
            return TaskState.FINISHED;
        }

        @Override public void close() {
            if (bindingBytes != 0) releaseDebits();
            if (model != null) model.close();
        }
    }

    private void offer(CapturedBounds.Price<K> candidate, boolean simple) {
        price = candidate;
        direct = simple;
        at = 0;
        phase = Phase.CHECK;
        if (budget.tracingAlgorithms()) priceSource = budget.traceAlgorithms().currentProbe();
        budget.algorithmEvent(AlgorithmEvent.CANDIDATE);
    }

    // A price, a first-use bound and an integer projection may justify
    // different entries of the same invoice. After the first gap, resume
    // from the untested keys. A failed stock closure stays failed for this
    // key, but a later price can still cover it.
    private boolean covers(K key, boolean support) {
        var covered = support ? needed : tight;
        if (covered.contains(key)) return true;
        for (var m : margins) {
            if (support ? bounds.forces(m.cut().price(), key) :
                    units.marginal(m.cut(), key, bill).compareTo(m.excess()) > 0)
                return covered.add(key);
        }
        if (!(support ? triedType : triedUnit).add(key)) return false;
        if (!(support ? bounds.blocked(Map.of(), null, key) : bounds.blocked(bill, key, null))) return false;
        return covered.add(key);
    }

    // When the full model does not fit, its partial index proves nothing.
    // Reuse the base workspace to check all original gates with zero output.
    // Never attach another word or infer objective bounds from a partial index.
    private CapturedBounds<K>.Opening opening;

    private boolean declineIndex() {
        if (early || word != null || !bill.isEmpty() || !claims.isEmpty()) return true;
        var zero = bounds.new Opening();
        if (!zero.shortfall()) return true;
        opening = zero;
        at = 0;
        return false;
    }

    private boolean ordinaryStep() {
        switch (phase) {
            case READ -> {
                if (opening == null && rules.isEmpty()) {
                    if (!reserve(1024 + 192L * (bill.size() + order.required().size() + (word == null ? 0L : word.seeds().size())))) return true;
                    for (K key : bill.keySet()) {
                        budget.charge(1);
                        if (order.target().equals(key) || order.external().contains(key)) return true;
                    }
                }
                int index = opening == null ? rules.size() : at;
                if (index < sourceSize) {
                    if (index < rules.size()) {
                        if (!opening.blocked(rules.get(index))) return true;
                        at++;
                        break;
                    }
                    // Admit immutable inputs to the proof index under the
                    // catalogue account. The mathematical closure, including
                    // an opening-only check, still pays for its own arithmetic.
                    var recipe = source.apply(index);
                    if (recipe == null) return true;
                    if (opening == null && !reserve(640 + 48L * CapturedRecipe.structuralSize(
                            recipe.inputs(), recipe.outputs()))) return declineIndex();
                    budget.compilationCharge(1);
                    for (var input : recipe.inputs()) {
                        budget.compilationCharge(1);
                        if (input.multiplier() <= 0) return true;
                        for (var c : input.candidates()) {
                            budget.compilationCharge(1);
                            if (c.stack().amount() <= 0 || c.reusable() && !c.configuration()) return true;
                            if (opening == null && (!admit(c.stack().what()) ||
                                    c.remaining() != null && !admit(c.remaining()))) return declineIndex();
                        }
                    }
                    for (var output : recipe.outputs()) {
                        budget.compilationCharge(1);
                        if (output.amount() < 0) return true;
                        if (opening == null && !admit(output.what())) return declineIndex();
                    }
                    if (opening == null) rules.add(recipe);
                    else {
                        if (!opening.blocked(recipe)) return true;
                        at++;
                    }
                    break;
                }
                if (opening != null) {
                    claims.add(ORIGINAL_INFEASIBLE);
                    phase = Phase.DONE;
                } else if (word != null && bill.isEmpty()) phase = seedsThen(Phase.DONE);
                else if (!claims.contains(ORIGINAL_INFEASIBLE)) phase = Phase.STOCK;
                else if (bill.isEmpty()) phase = Phase.DONE;
                else {
                    keys = bill.keySet().iterator();
                    phase = !claims.contains(REFILL_TYPES) ? Phase.TYPES :
                            !claims.contains(REFILL_PARETO) ? Phase.UNITS : seedsThen(Phase.DONE);
                }
            }
            case STOCK -> {
                var result = bounds.stockBound(bill);
                if (result == CapturedBounds.ClosureResult.TIGHT) {
                    claims.add(ORIGINAL_INFEASIBLE);
                    claims.add(REFILL_TYPES);
                    claims.add(REFILL_PARETO);
                    phase = seedsThen(Phase.DONE);
                } else if (result == CapturedBounds.ClosureResult.BLOCKED) {
                    claims.add(ORIGINAL_INFEASIBLE);
                    if (bill.isEmpty()) phase = Phase.DONE;
                    else {
                        keys = bill.keySet().iterator();
                        phase = Phase.TYPES;
                    }
                } else phase = seedsThen(Phase.PRICE);
            }
            case TYPES -> {
                if (bill.size() > 1 && !triedSupport) {
                    triedSupport = true;
                    if (units == null) units = bounds.new Units();
                    int minimum = units.distinctRawDeficits();
                    if (minimum >= bill.size()) {
                        claims.add(REFILL_TYPES);
                        phase = Phase.UNITS;
                    }
                    if (minimum + 1 != bill.size()) priorPrices = null;
                    break;
                }
                if (priorPrices != null && priorPrices.hasNext()) {
                    if (units.supportFloor(priorPrices.next()) >= bill.size()) {
                        claims.add(REFILL_TYPES);
                        phase = Phase.UNITS;
                    }
                    break;
                }
                if (bill.size() > 1 && keys.hasNext()) {
                    if (!covers(keys.next(), true)) {
                        keys = bill.keySet().iterator();
                        phase = Phase.UNITS;
                        break;
                    }
                    if (needed.size() < bill.size()) break;
                }
                claims.add(REFILL_TYPES);
                keys = bill.keySet().iterator();
                phase = Phase.UNITS;
            }
            case UNITS -> {
                if (stockRows != null) priceUnit();
                if (keys.hasNext()) {
                    if (!covers(keys.next(), false)) {
                        phase = seedsThen(price.present() && !direct ? Phase.DONE : Phase.PRICE);
                        direct = false;
                        at = 0;
                        break;
                    }
                    if (tight.size() < bill.size()) break;
                }
                claims.add(REFILL_PARETO);
                phase = seedsThen(Phase.DONE);
            }
            case SEEDS -> {
                phase = afterSeeds;
                if (checkedStartup || returnsCovered()) {
                    protectedKeys = bounds.catalysts();
                    // Checked startup already counted every nondecreasing
                    // prefix loan. Extra parallel funding is not a seed.
                    if (!(checkedStartup ? bounds.requiredSeedsCovered(word.seeds()) :
                            bounds.coversSeeds(protectedKeys, word.seeds(), word.initial()))) break;
                    if (bounds.smallerSupportBlocked(protectedKeys, word.seeds())) claims.add(SEED_TYPES);
                    keys = word.seeds().keySet().iterator();
                    phase = Phase.SEED_UNITS;
                }
            }
            case SEED_UNITS -> {
                if (keys.hasNext()) {
                    K key = keys.next();
                    if (word.seeds().get(key) > order.required().getOrDefault(key, 0L)
                            && !bounds.needsSeed(protectedKeys, word.seeds(), key, null)) {
                        phase = afterSeeds;
                        break;
                    }
                    if (keys.hasNext()) break;
                }
                claims.add(SEED_PARETO);
                phase = afterSeeds;
            }
            case PRICE -> {
                if (!triedDirect) {
                    triedDirect = true;
                    if (units == null) units = bounds.new Units();
                    price = units.direct(bill);
                    if (price.present()) {
                        direct = true;
                        phase = Phase.CHECK;
                        break;
                    }
                }
                if (!residual && triedSupport && !claims.contains(REFILL_TYPES) &&
                        units.distinctRawDeficits() == bill.size() - 1) {
                    residual = true;
                    price = units.propagate(true);
                    if (price.present() && !checked.contains(price)) {
                        direct = true;
                        phase = Phase.CHECK;
                        break;
                    }
                }
                if (!propagated && (sourceSize > 1 || !bill.isEmpty() && units.alternatives() &&
                        !claims.contains(ORIGINAL_INFEASIBLE))) {
                    propagated = true;
                    price = units.propagate();
                    if (price.present() && !checked.contains(price)) {
                        direct = true;
                        phase = Phase.CHECK;
                        break;
                    }
                }
                // A direct price can miss whole rows not touching this bill.
                // Try all raw roots before challenging the invoice by counts.
                if (!pricedStacks && !bill.isEmpty() && units.alternatives() &&
                        !claims.contains(ORIGINAL_INFEASIBLE)) {
                    pricedStacks = true;
                    long extra = 512L + 512L * materials.size();
                    if (reserve(extra)) {
                        pendingPriceBytes = extra;
                        price = units.cheapestStacks();
                        if (price.present()) {
                            direct = true;
                            phase = Phase.CHECK;
                            break;
                        }
                        releasePendingPrice();
                    }
                }
                if (early) return true;
                schedule(true);
            }
            case CHECK -> {
                if (at < rules.size()) {
                    if (!bounds.admits(price, rules.get(at), lots)) return declinePrice();
                    at++;
                    break;
                }
                if (cut == null) {
                    linear = bounds.deficit(price);
                    cut = new CapturedBounds.LotCut<>(price, units.gap(price, linear), Map.of());
                }
                if (lots != null) {
                    cut = lots.finish(price, cut.gap());
                    lots = null;
                }
                if (cut.gap().signum() <= 0) return declinePrice();
                // This cut already separates the original stock. Publish it
                // before even inspecting a possibly very large invoice.
                if (checked.isEmpty() && linear.signum() > 0) floor = new CapturedBounds.Floor<>(price, linear);
                if (!checked.contains(price)) checked.add(price);
                pendingPriceBytes = 0; // The accepted valuation stays with this proof.
                claims.add(ORIGINAL_INFEASIBLE);
                phase = bill.isEmpty() ? Phase.DONE : Phase.INVOICE;
            }
            case INVOICE -> {
                var excess = units.excess(cut, bill);
                if (excess.signum() < 0) throw new PlanChannel.Conflict();
                margins.add(new Margin<>(cut, excess));
                cut = null;
                if (bill.size() > 1 && !claims.contains(REFILL_TYPES) && units.supportFloor(price) >= bill.size())
                    claims.add(REFILL_TYPES);
                keys = bill.keySet().iterator();
                phase = claims.contains(REFILL_TYPES) ? Phase.UNITS : Phase.TYPES;
            }
            case DONE -> { return true; }
        }
        publish();
        return phase == Phase.DONE;
    }

    private void publish() {
        if (claims.size() != paid.claims().size() || checked.size() != paid.prices().size()) {
            int known = Math.max(inheritedClaims, paid.claims().size());
            paid = new CapturedBounds.Facts<>(claims, checked, proved, floor).funded(bill);
            // The producer has already yielded. Its proposal earns credit
            // only after the owner checks all original inequalities. A
            // resumed certificate's imported claims were earned elsewhere.
            if (priceSource != null) {
                priceSource.event(AlgorithmEvent.CONSTRAINT);
                if (paid.claims().size() > known) priceSource.event(AlgorithmEvent.PROOF);
                priceSource = null;
            } else if (paid.claims().size() > known) budget.algorithmEvent(AlgorithmEvent.PROOF);
            claims.addAll(paid.claims());
        }
    }

    private void releasePendingPrice() {
        if (pendingPriceBytes == 0) return;
        budget.release(pendingPriceBytes);
        memory -= pendingPriceBytes;
        pendingPriceBytes = 0;
    }

    private boolean declinePrice() {
        priceSource = null;
        cut = null;
        lots = null;
        if (!direct) return true;
        releasePendingPrice();
        direct = false;
        at = 0;
        price = CapturedBounds.Price.empty();
        phase = Phase.PRICE;
        return false;
    }

    // A lower bound over the whole catalogue cannot justify omitting a
    // returned input from the chosen word. Its initial amount upper-bounds
    // the prefix need. Decline the seed claim if that test is inconclusive.
    private boolean returnsCovered() {
        for (var recipe : word.recipes().values()) for (K key : recipe.outputs().keySet()) {
            budget.charge(1);
            if (!order.external().contains(key) && word.initial().getOrDefault(key, BigInteger.ZERO)
                    .compareTo(BigInteger.valueOf(word.seeds().getOrDefault(key, 0L))) > 0) return false;
        }
        return true;
    }

    @Override
    public void close() {
        if (searches != null) searches.close();
        budget.release(memory);
        memory = 0;
    }
}
