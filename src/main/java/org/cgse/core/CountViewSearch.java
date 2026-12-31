// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.CountViewCursor.Engine;

/**
 * Fair, deterministic slices over equivalent representations. Search states
 * survive local handoffs; only a checked witness or a full-domain contradiction
 * is conclusive. No cutoff or view-local clause is exported as a global proof.
 */
final class CountViewSearch implements AutoCloseable, PlanningBudget.Reclaimable, CountViewDiscovery.Registry {

    private final CountModelViews models;
    private final PlanningBudget budget;
    private final List<Search> searches = new ArrayList<>();
    // Preparing a view and offering an LCG cursor are different operations.
    // Otherwise disabling LCG makes an exhausted view appear ready forever.
    private final List<CountModelViews.View> prepared = new ArrayList<>();
    private final CountViewDiscovery discovery;
    private final AnytimeQueue queue;
    private AnytimeQueue.Ticket discoveries;
    private final EnumMap<Engine, Family> families = new EnumMap<>(Engine.class);

    // A new coordinate system is another way to run an existing
    // algorithm. Compiling it must not multiply that algorithm's vote.
    // Both clocks follow the frontiers across outer turns and workers.
    private final class Family {
        final AnytimeQueue variants = AnytimeQueue.variants(budget);
        final AnytimeQueue.Ticket ticket;
        int live;

        Family(Engine engine, long estimate) { ticket = queue.add(engine, estimate, 0); }
    }

    private CountPortfolioPolicy.Mode mode = CountPortfolioPolicy.Mode.FIRST_WITNESS;
    private Search paymentSource;
    // Packing discovery selects one view. Keep its single pending transfer
    // on the population ticket, with no runnable vote while memory is held.
    private Search deferredPopulation;
    private CountPackingCore.Seed populationSeed;

    private void dropPopulationSeed() {
        if (populationSeed != null) budget.release(populationSeed.bytes());
        populationSeed = null;
        deferredPopulation = null;
    }

    private void attachPopulation(Search child, CountPackingPopulation population) {
        child.attach(population);
        if (child.view.inverse() == null) paymentSource = child;
    }

    CountPackingPopulation paymentSource() {
        return paymentSource != null && !paymentSource.done &&
                paymentSource.cursor() instanceof CountPackingPopulation population &&
                population.canOfferParent() ? population : null;
    }

    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();
    private final PlanningBudget.Charges shared = new PlanningBudget.Charges();
    private long work;
    private boolean infeasible;
    private BigInteger[] counts;
    private long candidateSequence;
    private CandidateOrigin candidateOrigin;
    private Search candidateSource;
    private AnytimeQueue.Ticket packingCompile;
    private long commonWork, reportedCommonWork, restorationWork;
    private CountPortfolioPolicy.Mode candidateMode;

    /** A starting vector in a single owner's coordinates, never a candidate or bound. */
    private CountViewCursor.LpPoint jumpStart;

    private void dropJumpStart() {
        if (jumpStart != null) budget.release(jumpStart.bytes());
        jumpStart = null;
    }

    void mode(CountPortfolioPolicy.Mode next) {
        if (next == mode) return;
        mode = next;
        if (mode == CountPortfolioPolicy.Mode.PROOF) dropJumpStart();
        else for (var view : models.available())
            if (searches.stream().anyMatch(search -> search.view == view) && binary(view)) addSearch(view, Engine.JUMP);
        for (var search : searches) if (!search.done) search.ticket.ready(search.eligible());
        families.forEach((engine, family) ->
                family.ticket.ready((family.live > 0 || family.ticket == packingCompile) && eligible(engine)));
    }

    void commonSince(long started) { commonWork(shared.add(budget, started)); }

    void commonWork(long work) {
        if (work < 0) throw new IllegalArgumentException("Negative common work");
        commonWork = work > Long.MAX_VALUE - commonWork ? Long.MAX_VALUE : commonWork + work;
    }

    record CandidateOrigin(long id, String view, String engine, String algorithm) {}

    enum CandidateOutcome {
        SCHEDULE_WITNESS,
        SCHEDULE_DEAD,
        SCHEDULE_UNKNOWN,
        VERIFIED,
        REJECTED,
        UNRESOLVED
    }

    private boolean eligible(Engine engine) {
        return engine.enabled(budget) && (mode != CountPortfolioPolicy.Mode.PROOF || engine.provesInfeasibility());
    }

    private final class Search extends CountViewCursor {
        final Family family;
        final String service;
        final AnytimeQueue.Ticket ticket;
        final PlanningBudget.Charges charges = new PlanningBudget.Charges();
        long progress, work, candidates, verified, dead, unknown, downstreamWork;
        boolean done;

        Search(CountModelViews.View view, Engine engine, String service) {
            super(view, engine);
            this.service = service;
            // Start from the actual size of the indexed domain. The first
            // slice is an estimate, not a local limit or an admission test.
            long pass = CountLcg.rootVisit(view.lower().length, view.rows().size(), view.shape().terms());
            // Include full-coordinate restoration in the service estimate.
            // Only actually performed operations are charged to the model.
            var original = models.original();
            pass += original.lower().length + original.shape().terms();
            long estimate = Math.max(view.shape().cost(), pass * PlanningBudget.WORK_SCALE);
            // A shared LP is input, not a shared cursor. Only alternative
            // coordinates of the same engine compete as one family.
            family = families.computeIfAbsent(engine, key -> new Family(key, estimate));
            ticket = family.variants.add(this, service, estimate, 0);
            boolean ready = eligible();
            if (!ready) ticket.ready(false);
            if (family.live++ == 0) family.ticket.ready(ready);
        }

        boolean eligible() {
            return !done && CountViewSearch.this.eligible(engine) &&
                    (this != deferredPopulation || budget.availableBytes() >= populationSeed.needed());
        }

        void close() {
            if (done) return;
            done = true;
            ticket.finish();
            if (--family.live == 0) family.ticket.ready(false);
            release(budget);
        }
    }

    CountViewSearch(CountModelViews models, PlanningBudget budget) {
        this.models = models;
        this.budget = budget;
        queue = new AnytimeQueue(budget);
        discovery = new CountViewDiscovery(models, budget, this);
    }

    private CountParameterSearch parameters;

    void parameters(CountParameterSearch cursor) { parameters = cursor; }

    // A grouped face often disappears under substitution. Offer the
    // original coordinates once while the reduction is still resumable.
    boolean startAllocation() {
        return discovery.groupedPartition(mode == CountPortfolioPolicy.Mode.PROOF);
    }

    /** Start the original resource relaxation without waiting for reduction. */
    boolean startResourceFlow() {
        var view = models.original();
        if (!Engine.RESOURCE_FLOW.enabled(budget) || budget.proofJournal() != null || !view.shape().singleResource()) return false;
        addSearch(view, Engine.RESOURCE_FLOW);
        return true;
    }

    /** Narrow the original matrix to a flow, then repair every omitted row.
     * All visits use the normal portfolio service and parent deadline. */
    boolean startTransport() {
        var view = models.original();
        if (!Engine.TRANSPORT.enabled(budget) || !searches.isEmpty() || !view.shape().transport() ||
                budget.proofJournal() != null ||
                mode != CountPortfolioPolicy.Mode.FIRST_WITNESS) return false;
        addSearch(view, Engine.TRANSPORT);
        return true;
    }

    boolean startPricedSearch(BitSet tight, BitSet mirrored) {
        var view = models.original();
        var shape = view.shape();
        if (counts != null || mode != CountPortfolioPolicy.Mode.FIRST_WITNESS) return false;
        // One visit per strategy. A finished table must still yield
        // the tight rows to a different solver. If a frontier is merely
        // parked it already belongs to the general portfolio.
        boolean table = shape.pricedTables() || mirrored != null;
        for (var s : searches) {
            if (!s.done) return false;
            if (s.engine == Engine.PRICED_TABLE) table = false;
            else if (s.engine != Engine.TRANSPORT) return false;
        }
        return discovery.priced(table, tight, mirrored);
    }

    @Override
    public void trim(long request, PlanningBudget.Pressure level) {
        if (level != PlanningBudget.Pressure.CACHE) return;
        models.trimReceipts(request);
        if (candidateSource != null) for (var search : searches) {
            if (budget.shortage(request) == 0) return;
            if (search.cursor() instanceof CountPackingCore core) core.makeRoom(request);
        }
        for (var search : searches) if (search.engine == Engine.LOCKS) {
            if (budget.shortage(request) == 0) return;
            search.trimLocks(request, level);
        }
    }

    void resume() {
        if (infeasible) throw new IllegalStateException("Closed view search");
        if (candidateSource != null) return;
        // A consumed proposal must not masquerade as the next frontier.
        // Keep unacknowledged words stable for their physical owner.
        counts = null;
        long before = budget.threadTicks();
        try { prepareViews(); }
        finally { commonSince(before); }
    }

    private void prepareViews() {
        models.resumeInitialBounds();
        if (parameters != null) {
            if (Engine.RATIO_PARAMETERS.enabled(budget)) register(models.original(), Engine.RATIO_PARAMETERS).attach(parameters);
            else parameters.close();
            parameters = null;
        }
        // An adopted specialist must not suppress the proving engines' first
        // visit. Once those exist, do not rescan domains at every handoff.
        for (var view : models.available()) if (unprepared(view)) {
            boolean binary = binary(view);
            if (budget.proofJournal() == null && view.shape().resourceRow() >= 0 &&
                    view == models.original())
                addSearch(view, Engine.RESOURCE_FLOW);
            addSearch(view, Engine.LCG);
            // The weighted Boolean engine has different propagation, phase
            // saving and conflicts. Retain that complementary search too;
            // repeatedly restarting a short PB attempt discards its learning.
            if (binary) {
                addSearch(view, Engine.PB);
                addSearch(view, Engine.LOCKS);
                if (mode != CountPortfolioPolicy.Mode.PROOF) addSearch(view, Engine.JUMP);
            }
            prepared.add(view);
        }
        if (mode != CountPortfolioPolicy.Mode.PROOF) {
            discovery.addStrideScout();
            discovery.groupedPartition(false);
        }
    }

    private boolean stepLp(Search scout) {
        var view = scout.view;
        var domains = scout.probeDomains;
        try (var result = scout.probe.pending() ? scout.probe.resume() :
                scout.probe.solve(view.rows(), domains.lower(), domains.upper(), scout.lpFocus, budget)) {
            if (result == null) return !scout.probe.pending();
            if (mode != CountPortfolioPolicy.Mode.PROOF) {
                var point = scout.assessPoint(result.integerPoint, budget, Engine.JUMP.enabled(budget) && jumpStart == null && !offered(Engine.JUMP));
                if (point != null) {
                    if (point.satisfiesRows()) {
                        scout.proposal = point;
                        budget.note("count_integer_lp_scout", "checked_point; candidate_only; view=" + view.name());
                        return true;
                    }
                    jumpStart = point;
                }
            }
            if (result.cut != null && !view.rows().contains(result.cut.row())) {
                if (Engine.INTEGER_LP.enabled(budget)) register(view, Engine.INTEGER_LP).lpFocus = scout.lpFocus;
                budget.algorithmEvent(AlgorithmEvent.CONSTRAINT);
                models.publishCuts(view, List.of(result.cut), 0, this);
            }
            return true;
        }
    }

    /** Reduced finite searches and stride tables take turns in one
     * family. An owned continuation retains both paid service and
     * its proof scope. Never rebase it onto a different projected box. */
    boolean adopt(CountReduction reduction, CountContinuation.WithProof frontier) {
        if (!Engine.FINITE.enabled(budget)) return false;
        var view = models.reduced();
        if (view == null) {
            models.addReduced(reduction);
            view = models.reduced();
        }
        if (view == null || !frontier.matches(view.rows(), view.lower(), view.upper())) return false;
        Engine engine = Engine.FINITE;
        for (Search search : searches) if (search.view == view && search.engine == engine) return false;
        Search search = register(view, engine);
        search.attach(frontier);
        // matches() established identical rows and intervals. The continuation
        // still decides whether it completed an exact proof or only a trial.
        search.covering = true;
        search.progress = frontier.progress();
        search.work = frontier.work();
        long ticks = Math.min(Long.MAX_VALUE / PlanningBudget.WORK_SCALE, frontier.work()) * PlanningBudget.WORK_SCALE;
        search.ticket.account(ticks);
        search.family.ticket.account(ticks);
        budget.note("count_continuation", "adopted; engine=" + engine.name().toLowerCase(Locale.ROOT) +
                "; work=" + frontier.work() + "; same_model_and_domains");
        return true;
    }

    private void addSearch(CountModelViews.View view, Engine engine) {
        if (engine.enabled(budget) && searches.stream().noneMatch(search -> search.view == view && search.engine == engine))
            register(view, engine);
    }

    @Override
    public Search register(CountModelViews.View view, Engine engine) {
        return register(view, engine, engine.id);
    }

    @Override
    public Search register(CountModelViews.View view, Engine engine, String service) {
        if (!budget.algorithmEnabled(service) || !engine.id.equals(service) && !engine.enabled(budget))
            throw new IllegalStateException("Disabled service " + service);
        var cursor = new Search(view, engine, service);
        searches.add(cursor);
        return cursor;
    }

    @Override
    public boolean offered(Engine engine) {
        return searches.stream().anyMatch(task -> task.engine == engine);
    }

    boolean ownsJump(CountReduction reduction) {
        var view = models.reduced();
        if (view == null || view.rows() != reduction.rows() || !eligible(Engine.JUMP)) return false;
        for (var search : searches)
            if (search.view == view && search.cursor() instanceof CountJump jump &&
                    jump.ownsStart(view.rows(), view.lower(), view.upper()))
                return true;
        return false;
    }

    boolean ownsDomainSearch() {
        // A solver can retire before the physical owner accepts its point.
        if (candidateSource != null || infeasible) return true;
        for (var search : searches) {
            if (search.done || search.view.semantics() != CountModelViews.Semantics.EQUIVALENT) continue;
            switch (search.engine) {
                case PB, LCG, LOCKS, INTEGER_LP -> { if (search.eligible()) return true; }
                default -> {}
            }
        }
        return false;
    }

    private boolean binary(CountModelViews.View view) {
        return view.shape().binary() &&
                CountCdcl.supportsShape(view.lower().length, view.rows().size(), view.shape().terms());
    }

    /** One safe service visit. The only outer handoff is the owning
     * branch's turn. No time mark or lease follows a worker migration. */
    boolean step() { return advance() != TaskState.RUNNABLE; }

    TaskState advance() {
        if (candidateSource != null) return TaskState.WAITING;
        if (infeasible || counts != null) return TaskState.FINISHED;
        if (deferredPopulation != null) {
            boolean ready = deferredPopulation.eligible();
            deferredPopulation.ticket.ready(ready);
            deferredPopulation.family.ticket.ready(ready);
        }
        if (discoveries == null) discoveries = queue.dormant(CountViewSearch.class, "count_view_discovery");
        if (discoveries != null) discoveries.ready(discovery.canDiscover(mode == CountPortfolioPolicy.Mode.PROOF));
        var ticket = queue.select();
        if (ticket == null) return TaskState.FINISHED;
        long before = budget.threadTicks();
        Search search = null;
        try (var outer = ticket.begin(); var scores = budget.retained(this)) {
            if (ticket == discoveries) {
                discovery.discover(mode == CountPortfolioPolicy.Mode.PROOF);
                if (packingCompile == null && discovery.compiling()) {
                    // Compilation and numerical search share one family clock.
                    packingCompile = families.computeIfAbsent(Engine.PACKING_CORE, key -> new Family(key, 1)).ticket;
                    packingCompile.ready(true);
                }
            } else if (ticket == packingCompile) {
                outer.focus();
                try (var leaf = budget.algorithm("count_packing_compile")) {
                    discovery.compilePacking();
                }
                if (!discovery.compiling()) {
                    if (families.get(Engine.PACKING_CORE).live == 0) packingCompile.ready(false);
                    packingCompile = null;
                }
            } else {
                var variant = families.get((Engine) ticket.key()).variants.select();
                search = (Search) variant.key();
                long previous = search.progress;
                try (var turn = variant.begin()) {
                    // A live proof on the whole domain can retire every
                    // competing proposal for this view. Include its scope
                    // once, only after the cursor has made actual progress.
                    if (search.covering && search.progress > 0 && search.view.semantics().transfersProof())
                        turn.focus(search.view.lower().length);
                    else if (search.cursor() instanceof CountPackingPopulation population)
                        population.prioritize(turn);
                    else if (search.cursor() instanceof CountPackingCore core && core.pricing()) turn.focus();
                    else if (search.engine == Engine.GROUPED_PARTITION) turn.focus(search.view.lower().length);
                    if (search.cursor() instanceof CountMessageSearch messages && messages.improvingRoot())
                        turn.focus(search.view.lower().length);
                    serve(search, turn);
                }
                if (search.progress > previous) outer.progress();
            }
        } finally {
            long ticks = budget.threadTicks() - before;
            work += charges.addTicks(ticks);
            if (search == null) commonWork(shared.addTicks(ticks));
            else search.work += search.charges.addTicks(ticks);
        }
        if (infeasible) budget.note("count_candidate_cost", "mode=PROOF; solver_work=" + search.work +
                "; common_work=" + takeCommonWork() + "; outcome=PROVEN_INFEASIBLE");
        // Yield the worker as usual, but keep the first allocation pass
        // live instead of immediately starting an unrelated reduction.
        boolean initial = search != null && search.cursor() instanceof CountVectorPartition vector && vector.initial();
        if (candidateSource != null) return TaskState.WAITING;
        if (infeasible) return TaskState.FINISHED;
        return budget.yieldRequested() && !initial ? TaskState.YIELDED : TaskState.RUNNABLE;
    }

    private void serve(Search search, AnytimeQueue.Turn turn) {
        if (search == deferredPopulation) {
            var seed = populationSeed;
            var pool = CountPackingPopulation.create(seed.structure(), seed.prices(), seed.ranked(), budget);
            if (pool == null) return; // A concurrent allocation won. Keep the same ticket and seed.
            attachPopulation(search, pool);
            dropPopulationSeed();
            if (turn.yielded()) return;
        }
        var hint = search.integerJump ? jumpStart : null;
        var initial = hint != null && hint.view() == search.view ? hint.point() : null;
        var state = search.resume(models, budget, initial);
        if (hint != null) dropJumpStart();
        // A paid initialization or import may have consumed the inherited
        // grant. Leave the ready cursor attached for its next visit.
        if (state == TaskState.YIELDED) return;
        boolean finished;
        do {
            finished = search.probe != null ? stepLp(search) : search.step();
        } while (!finished && !turn.yielded());
        long progress = search.progress();
        if (progress > search.progress) turn.progress();
        search.progress = progress;
        if (finished) {
            BigInteger[] candidate = search.counts();
            infeasible = candidate == null && search.infeasible() && search.view.semantics().transfersProof();
            if (infeasible) budget.algorithmEvent(AlgorithmEvent.PROOF);
            if (candidate != null) {
                long start = budget.threadTicks();
                counts = models.restoreAndCheck(search.view, candidate);
                restorationWork = budget.workSince(start);
                if (counts != null) {
                    candidateMode = mode;
                    candidateSource = search;
                    CountCursor.produced(counts, budget, search.ticket);
                    String origin = budget.sourceOf(counts);
                    if (origin == null && search.cursor() != null) origin = search.cursor().candidateOrigin();
                    candidateOrigin = new CandidateOrigin(++candidateSequence, search.view.name(),
                            search.engine.name().toLowerCase(Locale.ROOT), origin == null ? search.service : origin);
                    search.candidates++;
                }
            }
        }
        if (counts == null && !infeasible) search.publish(models);
        if (counts == null && !infeasible && search.cursor() instanceof CountPackingCore packing &&
                mode != CountPortfolioPolicy.Mode.PROOF) {
            var frontier = packing.continuedPopulation();
            if (frontier != null) {
                attachPopulation(register(search.view, Engine.POPULATION), frontier);
            } else if (finished && deferredPopulation == null) {
                populationSeed = packing.detachPopulation();
                if (populationSeed != null) deferredPopulation = register(search.view, Engine.POPULATION);
            }
        }
        if (!finished) return;
        search.close();
        budget.note("count_view", search.view.name() + "; engine=" +
                search.engine.name().toLowerCase(Locale.ROOT) + "; witness=" + (counts != null) +
                "; proven_infeasible=" + infeasible);
    }

    long work() { return work; }

    BigInteger[] counts() {
        return CountCursor.copy(counts, budget);
    }

    CandidateOrigin candidateOrigin() {
        return candidateOrigin;
    }

    /** Request-local selection feedback; proof domains and mandatory exploration are unchanged. */
    void feedback(CandidateOrigin origin, CandidateOutcome outcome, long downstreamWork) {
        feedback(origin, outcome, downstreamWork, true);
    }

    void feedback(CandidateOrigin origin, CandidateOutcome outcome, long downstreamWork, boolean improved) {
        if (!Objects.equals(origin, candidateOrigin) || candidateSource == null) return;
        Search source = candidateSource;
        boolean terminal = outcome != CandidateOutcome.SCHEDULE_WITNESS;
        if (outcome == CandidateOutcome.VERIFIED) source.verified++;
        else if (outcome == CandidateOutcome.SCHEDULE_DEAD) source.dead++;
        else if (outcome == CandidateOutcome.SCHEDULE_UNKNOWN || outcome == CandidateOutcome.UNRESOLVED) source.unknown++;
        if (terminal) source.downstreamWork += downstreamWork;
        // Attribute each common compilation charge once. Dividing the full
        // lifetime total by successive candidate ids counted it harmonically.
        long sharedCost = terminal ? takeCommonWork() : 0;
        budget.note("count_candidate", "id=" + origin.id() + "; view=" + origin.view() + "; engine=" + origin.engine() +
                "; algorithm=" + origin.algorithm() + "; outcome=" + outcome + "; solver_work=" + source.work + "; downstream_work=" + downstreamWork +
                "; candidates=" + source.candidates + "; verified=" + source.verified + "; dead=" + source.dead +
                "; unknown=" + source.unknown + "; total_downstream_work=" + source.downstreamWork +
                "; improved=" + improved);
        if (terminal) budget.note("count_candidate_cost", "mode=" + candidateMode + "; common_work=" + sharedCost + "; restore_work=" + restorationWork + "; downstream_work=" + downstreamWork);
        if (terminal) {
            candidateOrigin = null;
            candidateSource = null;
        }
    }

    private long takeCommonWork() {
        long pending = commonWork - reportedCommonWork;
        reportedCommonWork = commonWork;
        return pending;
    }

    boolean infeasible() {
        return infeasible;
    }

    boolean resumable() {
        return !infeasible && (candidateSource != null || retained());
    }

    /** Completing an early optional arm does not consume the primary visit. */
    private boolean unprepared(CountModelViews.View view) {
        for (var existing : prepared) if (existing == view) return false;
        return true;
    }

    boolean retained() {
        // Exact arms may all have declined during the same memory shortage.
        // Only advertise the deferred scout once its next reservation fits.
        boolean proof = mode == CountPortfolioPolicy.Mode.PROOF;
        return budget.algorithmEnabled("count_view_discovery") && discovery.canDiscover(proof) ||
                !proof && (discovery.partitionCanRetry() || packingCompile != null) ||
                searches.stream().anyMatch(Search::eligible) ||
                models.available().stream().anyMatch(this::unprepared);
    }

    @Override
    public void close() {
        if (parameters != null) parameters.close();
        parameters = null;
        for (var search : searches) search.close();
        searches.clear();
        prepared.clear();
        families.clear();
        discovery.clear();
        dropJumpStart();
        dropPopulationSeed();
        queue.finish();
    }
}
