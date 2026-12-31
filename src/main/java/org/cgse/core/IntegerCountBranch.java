// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import static org.cgse.core.CountConflict.bound;

import java.math.BigInteger;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** One owned, resumable subtree. No mutable solver state is shared between workers. */
final class IntegerCountBranch<K> implements AutoCloseable {

    enum State {
        OPEN,
        SPLIT,
        DEAD,
        UNRESOLVED,
        FOUND,
        PRUNED
    }

    final RecipeCountModel<K> model;
    final CountExecution<K> execution;
    final K target;
    final long amount, started;
    final Map<K, Long> stock, seeds;
    final Set<K> external;
    final boolean preserve, force;
    private long partitionMemory;
    private boolean linearCoordinates, finiteLinear;
    private boolean sampled, sampling;
    // Park only an exact fractional result. The numerical matrix has
    // already been released or transferred into an optional hint.
    private ExactLinearProgram deferred;
    private CountSparseRelaxation.Snapshot inheritedHint, sharedHint;
    final PlanningBudget budget;
    final List<ExactLinearProgram.Constraint> current;
    final List<List<ExactLinearProgram.Constraint>> children = new ArrayList<>();
    final Set<ExactLinearProgram.Constraint> learnedMaterials = new LinkedHashSet<>();
    final Set<ExactLinearProgram.Constraint> usedMaterials = new LinkedHashSet<>();
    final List<CountGuard> supportConflicts = new ArrayList<>();
    CountGuard usedSupport;
    private List<CountGuard> knownSupport = List.of();
    /** Newly proved original-coordinate clauses awaiting coordinator publication. */
    final Set<CountConflict> learnedChoices = new LinkedHashSet<>();
    private long pendingConflictMemory;
    private CountMapping.Archive reducedTransfers;
    private List<CountConflict> knownChoices = List.of();
    private List<ExactLinearProgram.Constraint> knownMaterials = List.of();
    List<ExactLinearProgram.Constraint> linearConstraints;
    CountBounds propagating;
    CountBounds.Seed inheritedBounds, sharedBounds;
    CountReduction reduction;
    private CountRatioForest.Proposal ratioProposal;
    private CountParameterSearch finiteParameters;
    private int ratioRow;
    boolean compiled, reducedLinear;
    CountNetwork network;
    BigInteger[] componentPartial;
    CountGroups groups;
    CountConditioning conditioning;
    private CountRecovery<K> recovery;
    boolean splitWitness;
    boolean companionsOnly;
    CountCongruence congruence;
    CountProbing probing;
    boolean probed;
    CountCoverCuts covering;
    CountCliques cliques;
    CountRoundingCuts rounding;
    boolean roundingTried;
    CountZeroHalfCuts zeroHalf;
    CountRowBalance rowBalance;
    private BitSet tightRows, mirrored;
    boolean rowBalanceAttempted;
    ExactRational[] coverPoint, coverFallback;
    final List<ExactLinearProgram.Constraint> relaxationCuts = new ArrayList<>();
    boolean compileRecovery = true;
    ExactRational[] uncutRepairPoint;
    private boolean repairExhausted;
    boolean earlyBinary, triedBinary;
    CountDomainSearch cdcl;
    CountModelViews modelViews;
    CountViewSearch viewSearch;
    // The physical owner borrows exactly one continuation. A proposal
    // cannot simultaneously be a split probe, a reduced view and a word
    // reconstructed after a restart. Retire its coordinates with that loan.
    private sealed interface OnReject {}
    private enum Return implements OnReject { ORDINARY, RECOVERY, FAILURE, NETWORK, DOMAIN, CDCL }
    private record Probe(ExactRational[] point, int chosen) implements OnReject {}
    private record Ratio(int[] free) implements OnReject {}
    private record Fractional(ExactRational[] point, List<ExactLinearProgram.Constraint> cuts) implements OnReject {}
    enum AfterView implements OnReject {
        NONE, PREPARE, REDUCE, CONGRUENCE, DIAGRAM, YIELD, PORTFOLIO
    }
    AfterView viewStage = AfterView.NONE;
    private OnReject onReject = Return.ORDINARY;
    CountLcg auxiliaryLcg;
    CountBranchRole role = CountBranchRole.PRIMARY;
    long auxiliaryWork;
    boolean auxiliaryCompared, auxiliaryLive;
    boolean proofContradiction, assumptionsClosed;
    boolean deferredVisit;
    CountDecisionDiagram diagram;
    CountObbt obbt;
    private CountGomory gomory;
    private boolean gomoryTried, gomoryAfterRepair;
    Boolean feedbackRegion;
    boolean obbtTried;
    ExactRational[] obbtPoint;
    boolean triedCdcl;
    CountNeighborhood neighborhood;
    CountNeighborhood failureNeighborhood;
    boolean failureNeighborhoodTried;
    BigInteger[] incumbentCounts;
    boolean incumbentTried;
    ExactRational[] neighborhoodPoint;
    CountBranchProbe branchProbe;
    CountBranchHistory branchHistory;
    ExactRational[] branchProbePoint;
    ExactLinearProgram linear;
    ExactLinearProgram.Basis inheritedBasis, sharedBasis;
    boolean inheritedBasisOriginal, sharedBasisOriginal;
    CountReduction.Coordinates inheritedCoordinates;
    CountSchedule<K> scheduling;
    private CountSchedule<K> witnessSchedule;
    private CountScheduleContinuations<K> scheduleContinuations;
    private boolean sharedSchedules;
    private PlanPreference<K> feedbackIncumbent;
    private CountPortfolioPolicy.Mode portfolioMode = CountPortfolioPolicy.Mode.FIRST_WITNESS;
    long commonCompilationWork;
    CountSupportSearch<K> supportSearch;
    private CountStartup<K> startup;
    CountProgram<K> program;
    CountWitnessReplay<K> replay;
    BigInteger[] counts, lower, upper;
    GraphPlan<K> plan;
    PlanPreference<K> preference, lowerCost;
    BigInteger witnessExecutions;
    State state = State.OPEN;
    PlanningBudget.Exhausted limit;
    boolean initialized, partitioned, rescue, choicePruned, needsRepair;
    boolean executionRefined;
    private boolean candidateOnly;
    boolean autonomousSchedule;
    boolean repairAssist;
    // Workers publish completed facts only. The coordinator still owns the
    // queues, conflict exchange, incumbent pricing and workspace transfers.
    IntegerCountSearch<K> publisher;
    boolean ownsPartition;
    private BigInteger[] partitionCursor, rejectedCounts;
    boolean cursorClosed;

    // A partitioned parent may still owe the feasibility check of the
    // exact vector omitted by its children. Only redundant work can be
    // abandoned without leaving a hole in the partition.
    boolean owesCoverage() {
        return role.primary() && !splitWitness && !candidateOnly &&
                !autonomousSchedule && !repairAssist && !cursorClosed;
    }
    private CountViewSearch.CandidateOrigin candidateOrigin;
    private long candidateStarted, runStarted, observedWork;
    private boolean measuringRun;
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();
    private String measuredStrategy, proposalSource;
    private long unmergedTicks, unmergedServiceTicks;
    long memory, work;
    private long workspace;

    private boolean admitWorkspace() {
        if (state != State.OPEN) return false;
        if (workspace != 0) return true;
        long bytes = CountBranchWorkspace.model(model, current.size());
        if (!budget.tryReserve(bytes)) {
            state = State.UNRESOLVED;
            return false;
        }
        workspace = bytes;
        return true;
    }

    /** Only the owner of a completed wave can consume this outbox. */
    long drainServiceTicks() {
        long ticks = unmergedServiceTicks;
        unmergedServiceTicks = 0;
        return ticks;
    }

    long drainWorkTicks() {
        long ticks = unmergedTicks;
        unmergedTicks = work = 0;
        return ticks;
    }
    int globalRows, checkedChoices;
    final Set<CountConflict> usedChoices = new LinkedHashSet<>();

    IntegerCountBranch(RecipeCountModel<K> model, CountExecution<K> execution, K target, long amount, Map<K, Long> stock,
                       Map<K, Long> seeds, Set<K> external, boolean preserve, boolean force,
                       PlanningBudget budget, long started, List<ExactLinearProgram.Constraint> current) {
        this.model = model;
        this.execution = execution;
        this.target = target;
        this.amount = amount;
        this.stock = stock;
        this.seeds = seeds;
        this.external = external;
        this.preserve = preserve;
        this.force = force;
        this.budget = budget;
        scheduleContinuations = new CountScheduleContinuations<>(model, budget);
        this.started = started;
        this.current = List.copyOf(current);
        long bytes = 512L + current.stream().mapToLong(row -> 192L + 48L * row.terms().size()).sum();
        if (budget.tryReserve(bytes)) memory = bytes;
        else state = State.UNRESOLVED;
    }

    void prepareCompanion(CountBranchRole companion) {
        if (initialized || !current.isEmpty() || !role.primary() || companion.primary())
            throw new IllegalArgumentException("Invalid root companion");
        role = companion;
        partitioned = true;
    }

    void run(List<ExactLinearProgram.Constraint> materials, List<CountGuard> support, List<CountConflict> choices,
             PlanPreference<K> incumbent, BooleanSupplier stopped) {
        run(materials, support, choices, incumbent, incumbent == null ? CountPortfolioPolicy.Mode.FIRST_WITNESS :
                CountPortfolioPolicy.Mode.IMPROVEMENT, stopped);
    }

    void run(List<ExactLinearProgram.Constraint> materials, List<CountGuard> support, List<CountConflict> choices,
             PlanPreference<K> incumbent, CountPortfolioPolicy.Mode goal, BooleanSupplier stopped) {
        Objects.requireNonNull(goal);
        if (goal == CountPortfolioPolicy.Mode.IMPROVEMENT && incumbent == null)
            throw new IllegalArgumentException("Plan improvement requires an executable incumbent");
        long before = budget.threadTicks();
        long turn = budget.turnTicks();
        runStarted = before;
        measuringRun = true;
        try (var node = budget.algorithm(role.id);
             var scope = budget.retained(scheduleContinuations);
             var tables = peers == null || peers.repair() == null ? null : budget.retained(peers.repair());
             var scores = viewSearch == null ? null : budget.retained(viewSearch)) {
            if (state != State.OPEN || stopped.getAsBoolean()) return;
            if (role.proofOnly() && incumbent != null) {
                // The original-domain feasibility question is already settled.
                // Preserve witnesses completed by other members of the wave.
                state = State.PRUNED;
                return;
            }
            feedbackIncumbent = incumbent;
            // Learned clauses describe pruning progress, not a change in what
            // this task is seeking. Only the caller's explicit goal may select
            // proof-only feedback; ordinary orders still seek their first plan.
            portfolioMode = goal;
            if (viewSearch != null) viewSearch.mode(portfolioMode);
            if (!knownChoices.equals(choices)) checkedChoices = 0;
            knownChoices = choices;
            knownMaterials = materials;
            knownSupport = support;
            if (!initialized && rejectsChoices()) {
                choicePruned = true;
                closeContradiction();
                return;
            }
            if (!admitWorkspace()) return;
            if (!initialized) {
                initialized = true;
                linearConstraints = new ArrayList<>(model.constraints);
                for (int i = 0; i < model.recipes.size(); i++) {
                    var recipe = model.recipes.get(i);
                    budget.check();
                    // A deterministic identity firing leaves the marking
                    // unchanged. Delete it from any witness without changing
                    // the enabledness of the surrounding program. Canonicalize
                    // its count to zero so no-good partitioning cannot spend
                    // branches adding arbitrarily many useless firings.
                    if (recipe.configurationInputs().isEmpty() && recipe.reusableInputs().isEmpty() &&
                            recipe.inputs().equals(recipe.outputs()))
                        linearConstraints.add(bound(i, BigInteger.ZERO, false));
                }
                globalRows = linearConstraints.size();
                linearConstraints.addAll(current);
                propagating = new CountBounds(model.recipes.size(), linearConstraints, budget, globalRows, inheritedBounds);
                if (propagating.blocked()) {
                    acceptConflict();
                    return;
                }
                propagating.learnGlobal(materials);
                if (role.primary() && current.isEmpty()) {
                    propagating.enableCandidates();
                    propagating.deferFiniteSearch(cursor -> finiteParameters = cursor);
                }
                if (inheritedBounds != null) {
                    inheritedBounds.close();
                    inheritedBounds = null;
                }
            }
            if (propagating != null) propagating.learn(choices);
            do {
                // Queued work checked the owner before setup. Poll again
                // after charged setup and each visit, never twice at entry.
                long visit = budget.turnTicks();
                if (visit != turn && stopped.getAsBoolean()) return;
                budget.checkpoint();
                if (incumbent != null && lowerCost != null && lowerCost.cannotImprove(incumbent)) {
                    state = State.PRUNED;
                    return;
                }
                if (budget.metricsEnabled() || budget.tracingAlgorithms()) measuredAdvance(stopped);
                else advance(stopped);
                // Leave the productive first pass attached. Once a schedule
                // needs alternatives, yield its cursor with the branch turn.
                // A finite support boundary can take many turns, or no such
                // boundary may exist. Let the other count vectors proceed
                // while this branch continues the physical proof.
                if (supportSearch != null && !partitioned && owesCoverage() && rejectedCounts != null &&
                        budget.yieldRequested()) {
                    partitionCounts();
                    closeRejectedCursor();
                    return;
                }
                if (scheduling != null && scheduling.reconsiderOrder() && !scheduling.checkingOrder() &&
                        budget.yieldRequested() && !forcedMultiset()) {
                    if (speculativeCandidate() && (!(onReject instanceof Ratio ratio) || ratio.free.length != 0)) {
                        rejectSpeculativeCandidate(true);
                        return;
                    }
                    if (!partitioned) {
                        partitionCounts();
                        return;
                    }
                }
                // A pure state transition passes control back once. A productive
                // child has already paid for this step, including any dispatches.
                if (budget.turnTicks() == visit) break;
            } while (state == State.OPEN && budget.continueTurn());
        } catch (ExactRational.PrecisionLimit precision) {
            if (state == State.OPEN) state = State.UNRESOLVED;
        } catch (PlanningBudget.Exhausted exhausted) {
            limit = exhausted;
            if (state == State.OPEN) state = State.UNRESOLVED;
        } finally {
            long ticks = budget.threadTicks() - before;
            unmergedTicks += ticks;
            // A completed visit yields a place even on a control-only
            // transition. Never add virtual service to search diagnostics.
            unmergedServiceTicks += Math.max(1, budget.turnTicks() - turn);
            long spent = charges.addTicks(ticks);
            work += spent;
            observedWork += spent;
            measuringRun = false;
            knownMaterials = List.of();
            knownSupport = List.of();
            if (!role.primary()) auxiliaryWork += spent;
        }
    }

    // Record the proof before the coordinator can run out of work. Only
    // unconditional contradictions cover the entire original count domain.
    // Closing a split's remaining cursor by itself does not establish this.
    private void closeContradiction() {
        closeContradiction(current.isEmpty());
    }

    private void closeContradiction(boolean independent) {
        assumptionsClosed = true;
        proofContradiction = independent;
        state = State.DEAD;
        if (!candidateOnly && independent) budget.algorithmEvent(AlgorithmEvent.PROOF);
        if (publisher != null && !candidateOnly) publisher.publishContradiction(this);
    }

    // Even a child can establish an assumption-free proof for this
    // RecipeCountModel. This never by itself exports a portable count cut:
    // e.g. an unreachable execution can still balance all material rows.
    private void closeModel() {
        closeContradiction(true);
    }

    private void learnContradiction() {
        closeContradiction();
        budget.algorithmEvent(AlgorithmEvent.CONFLICT);
        learnedChoices.add(new CountConflict(current));
    }

    private void measuredAdvance(BooleanSupplier stopped) {
        boolean legacy = budget.metricsEnabled();
        long ticks = legacy ? budget.threadTicks() : 0;
        long nanos = legacy ? System.nanoTime() : 0;
        measuredStrategy = activeStrategy();
        try (var leaf = budget.algorithm(measuredStrategy)) {
            advance(stopped);
        } finally {
            if (legacy) budget.strategyTicks(measuredStrategy, budget.threadTicks() - ticks, System.nanoTime() - nanos);
        }
    }

    private void advance(BooleanSupplier stopped) {
        if (upper != null) while (checkedChoices < knownChoices.size()) {
            var conflict = knownChoices.get(checkedChoices++);
            if (conflict.impliedBy(lower, upper, budget)) {
                usedChoices.add(conflict);
                choicePruned = true;
                closeContradiction();
                return;
            }
        }
        if (startup != null) {
            if (!startup.step()) return;
            var cut = startup.cut();
            startup.close();
            startup = null;
            if (cut == null) beginScheduling();
            else branch(cut);
            return;
        }
        if (replay != null) {
            if (replay.advance() != TaskState.FINISHED) return;
            switch (replay.result()) {
                case VERIFIED -> {
                    plan = replay.plan();
                    acceptWitness();
                }
                case REJECTED, OUT_OF_RANGE -> {
                    if (retryScheduleOrder()) return;
                    candidateFeedback(CountViewSearch.CandidateOutcome.REJECTED);
                    unresolved();
                }
                // A workspace refusal has no bearing on this word or domain.
                case NO_WORKSPACE -> state = State.UNRESOLVED;
            }
            return;
        }
        if (program != null) {
            if (!program.step()) return;
            if (!program.available()) {
                state = State.UNRESOLVED;
                return;
            }
            beginAssembly(program.program());
            program.close();
            program = null;
            return;
        }
        if (scheduling != null) {
            try {
                if (!scheduling.step()) return;
            } finally {
                // The physical scheduler can disprove a whole branch only if
                // its exact multiset is forced. Drain even on a diagnostic or
                // cleanup failure after the terminal transition.
                if (scheduling.result() == CountSchedule.Result.DEAD && !candidateOnly && forcedMultiset())
                    closeContradiction();
            }
            CountSchedule.Result status = scheduling.result();
            if (assumptionsClosed) {
                candidateFeedback(CountViewSearch.CandidateOutcome.SCHEDULE_DEAD);
                scheduling.close();
                scheduling = null;
                return;
            }
            if (status == CountSchedule.Result.DEAD && owesCoverage() && !speculativeCandidate()) {
                rejectedCounts = counts;
                closeRejectedCursor();
            }
            candidateFeedback(switch (status) {
                case WITNESS -> CountViewSearch.CandidateOutcome.SCHEDULE_WITNESS;
                case DEAD -> CountViewSearch.CandidateOutcome.SCHEDULE_DEAD;
                case UNKNOWN -> CountViewSearch.CandidateOutcome.SCHEDULE_UNKNOWN;
            });
            if (autonomousSchedule && status != CountSchedule.Result.WITNESS) {
                // This is a positive-only continuation, not a subtree of the
                // count domain. It cannot close that domain or publish a cut.
                state = State.UNRESOLVED;
                return;
            }
            if (cursorClosed && publisher != null && publisher.partitionComplete()) {
                scheduling.close();
                scheduling = null;
                state = State.DEAD;
                return;
            }
            // A speculative vector and a main-branch vector use the same
            // original-count exclusion. UNKNOWN never yields a clause.
            long retained = scheduling.publishConflict(learnedChoices);
            pendingConflictMemory += retained;
            if (retained != 0) budget.note("count_execution_conflict", "exact_original_multiset; speculative=" + speculativeCandidate());
            if (speculativeCandidate() && status != CountSchedule.Result.WITNESS) {
                // Failure to schedule a local-search candidate must leave the
                // original count domain and all the other strategies available.
                // DEAD also exposes a physical bottleneck to the root's
                // independent reachability search. It only excludes this
                // exact multiset. UNKNOWN carries no such evidence.
                if (status == CountSchedule.Result.DEAD) executionRefined = true;
                rejectSpeculativeCandidate();
                return;
            }
            if (status == CountSchedule.Result.WITNESS) {
                witnessSchedule = scheduling;
                scheduling = null;
                beginAssembly(witnessSchedule.witness());
            } else scheduling.close();
            scheduling = null;
            if (status == CountSchedule.Result.DEAD) {
                executionRefined = true;
                supportSearch = new CountSupportSearch<>(model, counts, budget);
                needsRepair = supportSearch.result() == null && !supportSearch.allSources();
            } else if (status == CountSchedule.Result.UNKNOWN) unresolved();
            return;
        }
        if (supportSearch != null) {
            if (!supportSearch.step()) {
                execution.refine(model);
                return;
            }
            var status = supportSearch.result();
            // One more shared separation turn can help another candidate.
            // Partitioning this rejected vector never requires exhausting
            // the antichain of possible material sets.
            if (status == CountSupportSearch.Result.UNKNOWN) execution.refine(model);
            if (status == CountSupportSearch.Result.WITNESS) {
                // This witness may use different counts than the dead candidate.
                // It is checked against the immutable order, not accepted as a
                // solution of this branch's incidental count assumptions.
                counts = supportSearch.counts();
                lowerCost = null;
                beginAssembly(supportSearch.witness());
            } else if (status == CountSupportSearch.Result.CLOSED) {
                var cut = supportSearch.cut();
                if (cut.terms().isEmpty() && cut.upper().signum() < 0) {
                    // The original recipe arcs have no exit from a checked set
                    // containing the initial stock and excluding every goal.
                    // This closes execution, not the algebraic balance model.
                    closeModel();
                } else {
                    learnedMaterials.add(cut);
                    // All remaining solutions use an outside source.
                    if (cursorClosed) state = State.DEAD;
                    else {
                        enqueue(current, cut);
                        partitioned = true;
                        state = State.SPLIT;
                    }
                }
            } else {
                partitionCounts();
                closeRejectedCursor();
                // A declined partition leaves unexplored count vectors.
                state = owesCoverage() ? State.UNRESOLVED : State.DEAD;
            }
            supportSearch.close();
            supportSearch = null;
            return;
        }
        if (rescue) {
            program = new CountProgram<>(model.recipes, counts, budget);
            return;
        }
        if (viewStage != AfterView.NONE) {
            advanceView();
            return;
        }
        if (peers != null) advancePortfolio(stopped);
        else advancePrimary(stopped);
    }

    private void advanceView() {
        var outcome = viewSearch.advance();
        if (outcome == TaskState.RUNNABLE) return;
        AfterView continuation = viewStage;
        viewStage = AfterView.NONE;
        acceptView(continuation, outcome);
    }

    private void acceptView(AfterView continuation, TaskState outcome) {
        if (outcome == TaskState.WAITING) {
            counts = viewSearch.counts();
            candidateOrigin = viewSearch.candidateOrigin();
            candidateStarted = measuredWork();
            offer(continuation);
        } else if (outcome == TaskState.FINISHED && viewSearch.infeasible()) learnContradiction();
        else afterViewSearch(continuation);
    }

    private void advancePrimary(BooleanSupplier stopped) {
        if (congruence != null) {
            if (!congruence.step()) return;
            boolean impossible = congruence.infeasible();
            congruence.close();
            congruence = null;
            if (impossible) {
                learnContradiction();
            } else {
                peers().startEquation();
            }
            return;
        }
        if (peers != null && peers.equationPending) {
            peers.equationPending = false;
            if (current.isEmpty()) afterStructure();
            else dispatchCompiledStrategies();
            return;
        }
        if (gomory != null) {
            if (!gomory.step()) return;
            var cut = gomory.cut();
            gomory.close();
            gomory = null;
            if (cut != null) acceptCuts(List.of(cut));
            else if (gomoryAfterRepair) {
                var point = coverPoint;
                coverPoint = null;
                branchPoint(point);
            } else acceptCuts(List.of());
            return;
        }
        if (covering != null) {
            if (!covering.step()) return;
            var cuts = covering.cuts();
            covering.close();
            covering = null;
            if (cuts.isEmpty() && !roundingTried) {
                ExactRational[] local = reducedLinear ? Arrays.stream(reduction.representatives()).mapToObj(i -> coverPoint[i]).toArray(ExactRational[]::new) : coverPoint;
                cliques = new CountCliques(relaxationRows(), reducedLinear ? reduction.lower() : lower,
                        reducedLinear ? reduction.upper() : upper, local, budget);
            } else acceptCuts(cuts);
            return;
        }
        if (cliques != null) {
            if (!cliques.step()) return;
            var cuts = cliques.cuts();
            cliques.close();
            cliques = null;
            if (cuts.isEmpty() && !roundingTried) {
                roundingTried = true;
                ExactRational[] local = reducedLinear ? Arrays.stream(reduction.representatives()).mapToObj(i -> coverPoint[i]).toArray(ExactRational[]::new) : coverPoint;
                rounding = new CountRoundingCuts(relaxationRows(), reducedLinear ? reduction.lower() : lower, local, budget);
            } else acceptCuts(cuts);
            return;
        }
        if (rounding != null) {
            if (!rounding.step()) return;
            var cuts = rounding.cuts();
            rounding.close();
            rounding = null;
            acceptCuts(cuts);
            return;
        }
        if (rowBalance != null) {
            if (!rowBalance.step()) return;
            try (var found = rowBalance) {
                rowBalance = null;
                if (found.prices() != null && found.right().signum() < 0 && acceptBalancedRows(found.prices())) return;
                if (found.prices() != null && found.right().signum() == 0) {
                    var capacityProof = found.tightCapacities();
                    if (capacityProof != null) peers().startCapacities(capacityProof);
                    // Row indices refer to the immutable prefix of the original
                    // view. No equality is imposed on the covering search.
                    var prices = found.prices();
                    var direction = found.reflected();
                    long bytes = 64L + (prices.length + 7L) / 8;
                    if (direction != null) bytes += 64L + (model.recipes.size() + 7L) / 8;
                    if (budget.tryReserve(bytes)) {
                        workspace += bytes;
                        budget.wordOperations(0,prices.length);
                        mirrored = direction;
                        tightRows = new BitSet(prices.length);
                        for (int i = 0; i < prices.length; i++) if (prices[i].signum() > 0) tightRows.set(i);
                    }
                }
            }
            afterBounds();
            return;
        }
        if (zeroHalf != null) {
            if (!zeroHalf.step()) return;
            var cuts = zeroHalf.cuts();
            workspace += zeroHalf.transferBytes();
            zeroHalf.close();
            zeroHalf = null;
            if (!cuts.isEmpty()) {
                linearConstraints.addAll(cuts);
                learnedMaterials.addAll(cuts);
            }
            beginReduction();
            return;
        }
        if (neighborhood != null) {
            if (!neighborhood.step()) return;
            counts = reduction.expand(neighborhood.counts());
            neighborhood.close();
            neighborhood = null;
            var point = neighborhoodPoint;
            neighborhoodPoint = null;
            if (counts != null) offer(new Fractional(point, List.of()));
            else branchPoint(point);
            return;
        }
        if (branchProbe != null) {
            if (!branchProbe.step()) return;
            boolean impossible = branchProbe.infeasible();
            int chosen = reduction.representatives()[branchProbe.chosen()];
            counts = reduction.expand(branchProbe.counts());
            branchProbe.close();
            branchProbe = null;
            var point = branchProbePoint;
            branchProbePoint = null;
            if (impossible) learnContradiction();
            else if (counts != null) offer(new Probe(point, chosen));
            else splitPoint(point, chosen);
            return;
        }
        if (probing != null) {
            if (!probing.step()) return;
            var cuts = probing.cuts();
            boolean impossible = probing.infeasible();
            if (!impossible && !importReducedConflicts(probing, probing::learnedConflicts)) return;
            probing.close();
            probing = null;
            if (impossible) {
                learnContradiction();
            } else if (!cuts.isEmpty() && budget.tryReserve(256L * cuts.size())) {
                workspace += 256L * cuts.size();
                var mapping = CountMapping.representatives(reduction.representatives());
                for (var cut : cuts) {
                    var row = mapping.row(cut, budget);
                    linearConstraints.add(row);
                    var term = row.terms().entrySet().iterator().next();
                    int id = term.getKey();
                    if (term.getValue().signum() < 0) lower[id] = lower[id].max(row.upper().negate());
                    else upper[id] = upper[id] == null ? row.upper() : upper[id].min(row.upper());
                }
                // The tightened model gets its own reduction, view portfolio and
                // sample. probed prevents an immediate repeat of the early LP visit.
                closeViews();
                // A new inverse map can change both the dimension and the
                // finite/binary shape of the relaxation. Recompute them.
                linearCoordinates = false;
                sampled = false;
                closeCompanions();
                if (recovery != null) peers();
                reduction.close();
                beginReduction();
                compiled = false;
                triedBinary = false;
                triedCdcl = false;
            } else dispatchCompiledStrategies();
            return;
        }
        if (groups != null) {
            if (!groups.step()) return;
            counts = reduction.expand(groups.counts());
            boolean impossible = groups.infeasible();
            if (counts == null && !impossible && !importReducedConflicts(groups, groups::learnedConflicts)) return;
            groups.close();
            groups = null;
            if (counts != null) {
                refineSupport();
            } else if (impossible) {
                learnContradiction();
            } else {
                beginNetwork();
            }
            return;
        }
        if (network != null) {
            if (!network.step()) return;
            counts = reduction.expand(network.counts());
            boolean impossible = network.infeasible();
            network.close();
            network = null;
            if (counts != null) {
                offer(Return.NETWORK);
            } else if (impossible) {
                learnContradiction();
            } else {
                beginConditioning();
            }
            return;
        }
        if (conditioning != null) {
            if (!conditioning.step()) return;
            counts = reduction.expand(conditioning.counts());
            boolean impossible = conditioning.infeasible();
            conditioning.close();
            conditioning = null;
            if (impossible) learnContradiction();
            else if (counts != null) {
                refineSupport();
            } else {
                afterConditioning();
            }
            return;
        }
        if (auxiliaryLcg != null) {
            // Keep the current worker slice inside the same owned LCG. Its
            // atomic steps retain their work/cancellation checks; only repeated
            // outer dispatch, incumbent checks and timing samples are avoided.
            while (!auxiliaryLcg.step()) {
                auxiliaryLive = true;
                if (stopped.getAsBoolean() || !budget.continueTurn()) return;
            }
            counts = reduction.expand(auxiliaryLcg.counts());
            boolean impossible = auxiliaryLcg.infeasible();
            if (counts == null && !impossible && !importReducedConflicts(auxiliaryLcg, auxiliaryLcg::learnedConflicts)) return;
            auxiliaryLcg.close();
            auxiliaryLcg = null;
            auxiliaryLive = false;
            if (counts != null) {
                offer(Return.DOMAIN);
            } else if (impossible) {
                learnContradiction();
            } else state = State.UNRESOLVED;
            return;
        }
        if (cdcl != null) {
            if (!cdcl.step()) return;
            counts = reduction.expand(cdcl.counts());
            boolean impossible = cdcl.infeasible();
            if (counts == null && !impossible && !importReducedConflicts(cdcl, cdcl::learnedConflicts)) return;
            cdcl.close();
            cdcl = null;
            if (counts != null) {
                offer(Return.CDCL);
            } else if (impossible) {
                learnContradiction();
            } else if (!role.primary()) state = State.UNRESOLVED;
            else beginDiagram();
            return;
        }
        if (obbt != null) {
            if (!obbt.step()) return;
            boolean impossible = obbt.infeasible();
            var cuts = obbt.cuts();
            counts = reduction.expand(obbt.counts());
            obbt.close();
            obbt = null;
            var point = obbtPoint;
            obbtPoint = null;
            if (impossible) learnContradiction();
            else if (counts != null) offer(new Fractional(point, cuts));
            else afterFractional(point, cuts);
            return;
        }
        if (diagram != null) {
            if (!diagram.step()) return;
            counts = reduction.expand(diagram.counts());
            boolean impossible = diagram.infeasible();
            diagram.close();
            diagram = null;
            if (counts != null) {
                offer(Return.DOMAIN);
            } else if (impossible) {
                learnContradiction();
            } else afterBoolean();
            return;
        }
        if (ratioProposal != null) {
            checkRatioPoint();
            return;
        }
        if (propagating != null) {
            if (!propagating.step()) return;
            if (propagating.blocked()) {
                acceptConflict();
                return;
            }
            if (role.primary() && current.isEmpty())
                ratioProposal = propagating.proposal();
            lower = propagating.lowerBounds();
            upper = propagating.upperBounds();
            usedChoices.addAll(propagating.usedConflicts());
            if (publisher != null && !role.proofOnly()) sharedBounds = propagating.snapshot(publisher.checkpoints);
            linearConstraints.addAll(propagating.tightened());
            propagating.close();
            propagating = null;
            if (ratioProposal == null) afterBounds();
            return;
        }
        if (!compiled) {
            long reductionStarted = budget.threadTicks();
            boolean reduced = reduction.step();
            if (viewSearch != null) viewSearch.commonSince(reductionStarted);
            if (!reduced) return;
            if (reduction.infeasible()) {
                learnContradiction();
                return;
            }
            compiled = true;
            if (!role.proofOnly()) lowerCost = PlanPreference.compiledLowerBound(model, reduction, lower, seeds, budget);
            if (role.proofOnly()) {
                modelViews = CountModelViews.create(linearConstraints, lower, upper, budget);
                if (modelViews == null) {
                    state = State.UNRESOLVED;
                    return;
                }
                modelViews.compileLight();
                modelViews.retainTemplates(model);
                modelViews.addReduced(reduction);
                viewSearch = new CountViewSearch(modelViews, budget);
                viewSearch.mode(CountPortfolioPolicy.Mode.PROOF);
                // This task owns its root propagation/reduction; charge that
                // cost once rather than recharging order-wide compilation.
                viewSearch.commonWork(measuredWork());
                viewSearch.resume();
                viewStage = AfterView.YIELD;
            } else if (role == CountBranchRole.LEARNING_RATE) cdcl = new CountDomainSearch(reduction.rows(), reduction.lower(), reduction.upper(), budget, CountCdcl.Branching.LEARNING_RATE);
            else if (role.lcg()) {
                int anchor = role == CountBranchRole.INTEGER_RELAXATION ? CountIntegerLpLearning.support(reduction.rows(),
                    reduction.lower(), reduction.upper(), budget) : -1;
                if (role == CountBranchRole.INTEGER_RELAXATION && anchor < 0) {
                    state = State.UNRESOLVED;
                    return;
                }
                auxiliaryLcg = new CountLcg(reduction.rows(), reduction.lower(), reduction.upper(), budget)
                        .minimizeIntegerConflicts();
                // Root witness arms own longer retained slices. Give bounded
                // integer LP proposals an owned frontier rather
                // than restarting a numerical probe in every short view visit.
                // Preserve the ordinary LCG too: numerical phases complement
                // its decision order, and cannot safely replace it.
                if (role == CountBranchRole.INTEGER_RELAXATION) {
                    auxiliaryLcg.integerRelaxation(anchor);
                    if (auxiliaryLcg.learnedRelaxationEnabled())
                        budget.note("count_integer_lp_auxiliary", "bounded_integer_support; retained_root_witness; shared_request_budget");
                }
            }
            else beginCompiledPortfolio();
            return;
        }
        if (!linear.step()) return;
        var status = linear.result();
        if (sampling) {
            sampling = false;
            if (status == ExactLinearProgram.Result.OPTIMAL) {
                BigInteger[] candidate = ExactLinearProgram.integralPoint(linear.point());
                if (candidate != null) {
                    counts = reducedLinear ? reduction.expand(candidate) : candidate;
                    linear.close();
                    linear = null;
                    offer(AfterView.PORTFOLIO);
                    return;
                }
                deferred = linear;
            }
            if (status != ExactLinearProgram.Result.INFEASIBLE) {
                if (deferred == null) linear.close();
                linear = null;
                beginCompiledPortfolio();
                return;
            }
        }
        if (linear.probing() && status == ExactLinearProgram.Result.UNKNOWN) {
            linear.close();
                ordinaryLinear();
            return;
        }
        ExactRational[] point = reducedLinear ? reduction.expand(linear.point()) : linear.point();
        if (status == ExactLinearProgram.Result.INFEASIBLE && !current.isEmpty() &&
                !reducedLinear && !linear.hot() && relaxationCuts.isEmpty()) {
            try {
                learnMaterialConflict(linear.certificate());
            } catch (PlanningBudget.Exhausted exhausted) {
                // This row can only accelerate siblings. The exact LP has
                // already certified the contradiction under our own guard.
                limit = exhausted;
            } catch (RuntimeException fault) {
                PlanRetention.secondaryFailure(budget, "count_material_cache", fault);
            }
        }
        if (sharedBasis != null) sharedBasis.close();
        sharedBasis = linear.takeBasis();
        gomoryTried = false;
        if (sharedHint != null) sharedHint.close();
        sharedHint = linear.takeHint();
        sharedBasisOriginal = !reducedLinear;
        linear.close();
        linear = null;
        if (status == ExactLinearProgram.Result.INFEASIBLE) {
            learnContradiction();
            return;
        }
        if (status != ExactLinearProgram.Result.OPTIMAL) {
            if (coverFallback != null) {
                var previous = coverFallback;
                coverFallback = null;
                useRelaxation(previous);
            } else finishCountSearch();
            return;
        }
        coverFallback = null;
        // A fresh exact optimum can expose another violated binary face.
        // A retained cut rules out this point on the next relaxation.
        if (current.isEmpty() && fractionalChoice(point) >= 0) {
            ExactRational[] local = reducedLinear ? Arrays.stream(reduction.representatives()).mapToObj(i -> point[i]).toArray(ExactRational[]::new) : point;
            covering = new CountCoverCuts(relaxationRows(), reducedLinear ? reduction.lower() : lower,
                    reducedLinear ? reduction.upper() : upper, local, budget);
            coverPoint = point;
            return;
        }
        useRelaxation(point);
    }

    private String activeStrategy() {
        // Match the dispatch precedence in advance(), including parked tools.
        if (replay != null) return replay.service();
        if (program != null) return "count_program";
        if (startup != null) return "count_startup";
        if (scheduling != null) return "count_schedule";
        if (supportSearch != null) return "count_support";
        if (rescue) return "count_assemble";
        if (viewStage != AfterView.NONE) return CountAlgorithm.VIEWS.id;
        return peers != null ? "count_dispatch" : primaryStrategy();
    }

    private String primaryStrategy() {
        if (congruence != null) return "count_congruence";
        if (rowBalance != null) return "count_row_balance";
        if (covering != null) return "count_cover_cuts";
        if (cliques != null) return "count_clique_cuts";
        if (rounding != null) return "count_rounding_cuts";
        if (zeroHalf != null) return "count_zero_half";
        if (gomory != null) return "count_gomory";
        if (neighborhood != null) return "count_neighborhood";
        if (branchProbe != null) return "count_branch_probe";
        if (probing != null) return "count_probing";
        if (groups != null) return "count_groups";
        if (network != null) return "count_network";
        if (conditioning != null) return "count_conditioning";
        if (auxiliaryLcg != null || cdcl != null && !role.primary()) return role.id;
        if (cdcl != null) return "count_cdcl";
        if (obbt != null) return "count_obbt";
        if (diagram != null) return "count_diagram";
        if (propagating != null) return "count_bounds";
        if (linear != null) return linear.probing() ? "count_lp_probe" : CountAlgorithm.EXACT.id;
        return "count_compile";
    }

    private void useRelaxation(ExactRational[] point) {
        ExactRational operations = ExactRational.ZERO;
        for (ExactRational value : point) operations = operations.add(value);
        lowerCost = PlanPreference.lowerBound(model, lower, seeds, operations.ceil(), budget);
        if (refineMaterials(point)) {
            state = State.SPLIT;
            return;
        }
        for (CountGuard conflict : knownSupport) {
            try {
                if (!conflict.violated(point, budget)) continue;
            } catch (ExactRational.PrecisionLimit wide) {
                // No optional separation. This never certifies the point.
                continue;
            }
            usedSupport = conflict;
            branch(conflict);
            state = State.SPLIT;
            return;
        }
        // All branches share the same inventory and original recipe indices.
        // Separate one violated condition directly instead of copying every
        // use x source row into each branch after a dead schedule.
        CountGuard bound = execution.refinedViolation(point);
        if (bound != null) {
            branch(bound);
            state = State.SPLIT;
            return;
        }
        if (current.isEmpty() && !repairExhausted && fractionalChoice(point) >= 0) {
            beginRepair(point);
            return;
        }
        branchPoint(point);
    }

    private void beginGomory(ExactRational[] point, boolean afterRepair) {
        // A failed separation has visited this basis as completely as a
        // successful one. Only a new optimum can supply a fresh tableau.
        gomoryTried = true;
        gomoryAfterRepair = afterRepair;
        coverPoint = point;
        var local = reducedLinear ? Arrays.stream(reduction.representatives())
                .mapToObj(i -> point[i]).toArray(ExactRational[]::new) : point;
        gomory = new CountGomory(sharedBasis, local, budget);
    }

    private void acceptCuts(List<ExactLinearProgram.Constraint> cuts) {
        // Let the first uncut point reach repair before trying another
        // tableau. An unresolved basis keeps its cursor on the primary arm.
        if (cuts.isEmpty() && !gomoryTried && sharedBasis != null && current.isEmpty() &&
                finiteLinear && !repairExhausted && uncutRepairPoint == null) {
            beginGomory(coverPoint, false);
            return;
        }
        long bytes = cuts.stream().mapToLong(row -> 192L + 128L * row.terms().size()).sum();
        if (cuts.isEmpty() || !budget.tryReserve(bytes)) {
            var point = coverPoint;
            coverPoint = null;
            useRelaxation(point);
        } else {
            workspace += bytes;
            if (!repairExhausted && uncutRepairPoint == null) uncutRepairPoint = coverPoint;
            relaxationCuts.addAll(cuts);
            CountMapping mapping = CountMapping.representatives(reduction.representatives());
            for (var cut : cuts) learnedMaterials.add(reducedLinear ? mapping.row(cut, budget) : cut);
            coverFallback = coverPoint;
            coverPoint = null;
            if (inheritedBasis != null) inheritedBasis.close();
            inheritedBasis = sharedBasis == null ? null : sharedBasis.retain();
            inheritedBasisOriginal = sharedBasisOriginal;
            inheritedCoordinates = reduction.coordinates();
            inheritHint(this);
            beginLinear();
        }
    }

    private void afterBoolean() {
        if (earlyBinary) {
            if (!probed) beginProbing();
            else beginCompiledStrategies();
        } else beginLinear();
        earlyBinary = false;
    }

    private void afterFractional(ExactRational[] point, List<ExactLinearProgram.Constraint> cuts) {
        if (cuts.isEmpty()) {
            branchPoint(point);
            return;
        }
        if (!reducedLinear) {
            var mapping = CountMapping.representatives(reduction.representatives());
            cuts = cuts.stream().map(c -> mapping.row(c, budget)).toList();
        }
        coverPoint = point;
        acceptCuts(cuts);
    }

    private void beginRepair(ExactRational[] point) {
        int[] columns = reduction.representatives();
        var reduced = Arrays.stream(columns).mapToObj(i -> point[i]).toArray(ExactRational[]::new);
        var alternative = uncutRepairPoint == null ? null :
                Arrays.stream(columns).mapToObj(i -> uncutRepairPoint[i]).toArray(ExactRational[]::new);
        var low = reduction.lower();
        var high = reduction.upper();
        peers().startRepair(reduced, alternative);
        uncutRepairPoint = null;
        repairExhausted = true;
        // Rounding is only a proposal. Keep the unrounded relaxation and
        // the ordinary branch available even if the residue table is wide.
        if (budget.algorithmEnabled("count_neighborhood")) {
            neighborhoodPoint = point;
            neighborhood = new CountNeighborhood(reduction.rows(), low, high, reduced, budget);
        } else branchPoint(point);
    }

    /**
     * A projected endpoint is only a candidate. Recheck the complete original
     * model and the subsequently tightened intervals, one row per visit.
     */
    private void acceptConflict() {
        var conflict = propagating.conflictingAssumptions();
        // A missing explanation is not an empty explanation.
        if (conflict != null && conflict.isEmpty()) closeModel();
        else closeContradiction();
        usedChoices.addAll(propagating.usedConflicts());
        if (role.proofOnly() && current.isEmpty()) learnedChoices.add(new CountConflict(List.of()));
        else if (conflict != null) {
            List<ExactLinearProgram.Constraint> used = new ArrayList<>();
            for (int i = conflict.nextSetBit(0); i >= 0; i = conflict.nextSetBit(i + 1)) used.add(current.get(i));
            learnedChoices.add(new CountConflict(used));
        }
        propagating.close();
        propagating = null;
    }

    private void checkRatioPoint() {
        var point = ratioProposal.counts();
        if (ratioRow < linearConstraints.size()) {
            if (!CountBounds.holds(linearConstraints.get(ratioRow), point, budget)) {
                ratioProposal = null;
                afterBounds();
                return;
            }
            if (++ratioRow < linearConstraints.size()) return;
        }
        counts = point;
        int[] roots = ratioProposal.independent();
        int[] free = Arrays.stream(roots).filter(i -> !lower[i].equals(upper[i])).toArray();
        ratioProposal = null;
        budget.note("count_ratio_point", "checked; free_coordinates=" + free.length);
        offer(new Ratio(free));
    }

    // The offer is independent of any local cuts or propagated domains.
    // Replay on the unmodified count matrix before publishing a contradiction.
    private boolean acceptBalancedRows(BigInteger[] prices) {
        var rows = model.constraints;
        int n = model.recipes.size();
        long terms = 0;
        budget.wordOperations(0, rows.size());
        for (var row : rows) terms += row.terms().size();
        long bytes = 512L * n + 512L * rows.size() + 192L * terms + 8192L;
        if (!budget.tryReserve(bytes)) return false;
        try {
            budget.charge(rows.size()+terms);
            var weights = Arrays.stream(prices).map(ExactRational::of).toArray(ExactRational[]::new);
            var cert = CountProof.certificate("row_balance", n, rows, List.of(), weights, true);
            if (CountProof.replay(cert, budget, CountProof::verify) != CountProof.Verdict.VERIFIED)
                return false;
            closeModel();
            budget.exportProof(sink -> sink.addCertificate("row_balance", n, rows, List.of(), weights, true,
                    List.of(), CountModelViews.source(model, lower, budget)));
            return true;
        } finally { budget.release(bytes); }
    }

    private static boolean preferBoolean(List<ExactLinearProgram.Constraint> rows, BigInteger[] low,
                                         BigInteger[] high, PlanningBudget budget) {
        return CountAlgorithm.BOOLEAN.enabled(budget) && CountBoolean.preferred(rows, low, high, budget);
    }

    private void afterBounds() {
        if (!rowBalanceAttempted && current.isEmpty() && role.primary() && !candidateOnly) {
            rowBalanceAttempted = true;
            // Recovery reads the original rows, not a particular reduction.
            // Its private-intermediate view can already be prepared while
            // the main branch is proving or simplifying the same root.
            if (compileRecovery && CountAlgorithm.RECOVERY.enabled(budget)) {
                recovery = new CountRecovery<>(this);
                peers();
            }
            if (budget.algorithmEnabled("count_row_balance"))
                rowBalance = CountRowBalance.physical(model.constraints, model.recipes.size(), budget);
            if (rowBalance != null) return;
        }
        if (current.isEmpty() && role.primary()) {
            // Unit domains admit propagation before pair cuts or substitutions.
            // Both searches keep their own cursor and compete for service.
            if (preferBoolean(linearConstraints, lower, upper, budget)) {
                var direct = new CountBoolean(linearConstraints, lower, upper, budget);
                if (direct.admitted()) peers().originalBoolean(direct);
                else direct.close();
            }
            if (budget.algorithmEnabled("count_zero_half"))
                zeroHalf = CountZeroHalfCuts.pairs(linearConstraints, lower, upper, budget);
        }
        if (zeroHalf == null) beginReduction();
    }

    private void beginReduction() {
        reduction = new CountReduction(linearConstraints, lower, upper, budget, role.proofOnly());
        if (current.isEmpty()) reduction.strengthenCapacities();
        if (role.proofOnly()) reduction.retainStrideView();
        if (current.isEmpty() && role.primary() && CountAlgorithm.VIEWS.enabled(budget)) {
            modelViews = CountModelViews.create(linearConstraints, lower, upper, budget);
            if (modelViews != null) {
                modelViews.retainTemplates(model);
                reduction.retainStrideView();
                viewSearch = new CountViewSearch(modelViews, budget);
                viewSearch.mode(portfolioMode);
                viewSearch.commonWork(commonCompilationWork);
                if (finiteParameters != null) {
                    viewSearch.parameters(finiteParameters);
                    finiteParameters = null;
                }
                if (viewSearch.startAllocation() || viewSearch.startResourceFlow()) viewStage = AfterView.REDUCE;
                else if (!role.proofOnly() && !candidateOnly && viewSearch.startTransport()) viewStage = AfterView.PREPARE;
                else prepareDirect();
            }
        }
    }

    // A declined trial or rejected physical schedule still owes the
    // direct view its first visit. Keep its prepared state on resumption.
    private void prepareDirect() {
        if (!role.proofOnly() && !candidateOnly && viewSearch.startPricedSearch(tightRows, mirrored)) viewStage = AfterView.PREPARE;
        else if ((peers == null || !peers.hasOriginalBoolean()) && !preferBoolean(linearConstraints, lower, upper, budget)) {
            viewSearch.resume();
            viewStage = AfterView.REDUCE;
        }
    }

    private void beginCompiledStrategies() {
        if (current.isEmpty()) beginGroups();
        else beginLinear();
    }

    private void beginCompiledPortfolio() {
        if (current.isEmpty()) peers().startCompiled();
        if (!sampled && current.isEmpty() && !probed) {
            sampled = true;
            // Before the large portfolio, try an integral vertex or a
            // separator. Fractional solutions feed the regular LP turn.
            if (startProbe()) {
                sampling = true;
                return;
            }
        }
        if (modelViews != null) {
            long compilationStarted = budget.threadTicks();
            modelViews.compileLight();
            modelViews.addReduced(reduction);
            viewSearch.commonSince(compilationStarted);
            if (!preferBoolean(reduction.rows(), reduction.lower(), reduction.upper(), budget)) {
                viewSearch.resume();
                viewStage = AfterView.CONGRUENCE;
                return;
            }
        }
        beginCongruence();
    }

    private void beginCongruence() {
        if (budget.algorithmEnabled("count_congruence"))
            congruence = new CountCongruence(reduction.rows(), reduction.variables(), budget);
        else peers().startEquation();
    }

    private void afterStructure() {
        peers().startFaces();
        afterJump();
    }

    private void dispatchCompiledStrategies() {
        if (current.isEmpty() && !triedBinary && preferBoolean(reduction.rows(), reduction.lower(), reduction.upper(), budget)) {
            earlyBinary = true;
            beginBoolean();
            budget.note("count_dispatch", "unit_boolean_first; variables=" + reduction.variables());
        } else beginCompiledStrategies();
    }

    private void afterJump() {
        // Preserve the canonical Boolean search on its preferred unit rows.
        // Only probe after that cheap attempt fails: valid domain deductions can
        // otherwise change its branching order before it sees an easy witness.
        if (!probed && (triedBinary || !preferBoolean(reduction.rows(), reduction.lower(), reduction.upper(), budget))) beginProbing();
        else dispatchCompiledStrategies();
    }

    private void beginProbing() {
        probed = true;
        if (budget.algorithmEnabled("count_probing"))
            probing = new CountProbing(reduction.rows(), reduction.lower(), reduction.upper(), budget);
        else dispatchCompiledStrategies();
    }

    private void finishCountSearch() {
        if (current.isEmpty()) peers().startJump();
        state = State.UNRESOLVED;
    }

    private void beginGroups() {
        peers().startScale();
        if (budget.algorithmEnabled("count_groups"))
            groups = new CountGroups(reduction.rows(), reduction.lower(), reduction.upper(), budget);
        else beginNetwork();
    }

    private void beginNetwork() {
        peers().startDecomposition();
        if (CountAlgorithm.NETWORK.enabled(budget))
            network = new CountNetwork(reduction.rows(), reduction.lower(), reduction.upper(), budget)
                    .minimize(Arrays.stream(reduction.objective(model.objective(true)))
                            .map(BigInteger::negate).toArray(BigInteger[]::new));
        else beginConditioning();
    }

    private void beginConditioning() {
        if (budget.algorithmEnabled("count_conditioning"))
            conditioning = new CountConditioning(reduction.rows(), reduction.lower(), reduction.upper(), componentPartial, budget);
        else afterConditioning();
        componentPartial = null;
    }

    private void afterConditioning() {
        peers().startMatching();
        beginBoolean();
    }

    private void beginDiagram() {
        if (CountAlgorithm.DIAGRAM.enabled(budget))
            diagram = new CountDecisionDiagram(reduction.rows(), reduction.lower(), reduction.upper(), budget);
        else afterBoolean();
    }

    private void beginBoolean() {
        if (triedBinary) {
            beginLinear();
            return;
        }
        triedBinary = true;
        var low = reduction.lower();
        var high = reduction.upper();
        peers().startBoolean();
        // Neither a large reachable table nor a difficult SAT trail
        // should hold up the unrestricted branch or discard its state.
        if (current.isEmpty() && !triedCdcl) {
            triedCdcl = true;
            if (viewSearch != null && viewSearch.retained()) {
                viewSearch.resume();
                viewStage = AfterView.DIAGRAM;
            } else if (CountAlgorithm.DOMAINS.enabled(budget))
                cdcl = new CountDomainSearch(reduction.rows(), low, high, budget);
            else beginDiagram();
        } else afterBoolean();
    }

    private void branchPoint(ExactRational[] point) {
        if (!incumbentTried && budget.algorithmEnabled("count_neighborhood") && incumbentCounts != null && reduction != null && fractionalChoice(point) >= 0) {
            incumbentTried = true;
            neighborhoodPoint = point;
            int[] representatives = reduction.representatives();
            neighborhood = new CountNeighborhood(reduction.rows(), reduction.lower(), reduction.upper(),
                    Arrays.stream(representatives).mapToObj(i -> point[i]).toArray(ExactRational[]::new), budget)
                    .incumbent(Arrays.stream(representatives).mapToObj(i -> incumbentCounts[i]).toArray(BigInteger[]::new),
                            Arrays.stream(reduction.objective(model.objective(true))).map(BigInteger::negate).toArray(BigInteger[]::new));
            return;
        }
        int chosen = fractionalChoice(point);
        if (chosen >= 0) {
            // Retain the uncut relaxation for lattice repair and primal
            // neighborhoods first. An equally valid, stronger relaxation can
            // put those heuristics on a much harder face of the polytope.
            if (current.isEmpty() && !gomoryTried && sharedBasis != null) {
                beginGomory(point, true);
                return;
            }
            if (feedbackRegion == null) feedbackRegion = CountBranchProbe.feedback(model, budget);
            // In small recycle regions inference exposes seed competition;
            // objective probes often favor a cheaper but unstartable count
            // vector. Leave the original inference search its opportunity.
            if (current.isEmpty() && !obbtTried && !feedbackRegion && budget.algorithmEnabled("count_obbt")) {
                obbtTried = true;
                obbtPoint = point;
                ExactRational[] local = Arrays.stream(reduction.representatives()).mapToObj(i -> point[i]).toArray(ExactRational[]::new);
                obbt = new CountObbt(reduction.rows(), reduction.lower(), reduction.upper(), local, budget);
                return;
            }
            // Probe while the suggested split has no reliable history.
            // Guard count is not a depth or domain measure: a single
            // partition can import an arbitrarily wide prefix of bounds.
            if (budget.algorithmEnabled("count_branch_probe") &&
                    (current.isEmpty() || branchHistory != null && !branchHistory.reliable(chosen))) {
                int[] representatives = reduction.representatives();
                int localChoice = Arrays.binarySearch(representatives, chosen);
                if (localChoice < 0) {
                    // An uncompressed LP may violate an integer-only affine
                    // relation. Split its ORIGINAL coordinate, not a nonexistent
                    // reduced variable, and retain both integer subdomains.
                    splitPoint(point, chosen);
                    return;
                }
                ExactRational[] local = Arrays.stream(representatives).mapToObj(i -> point[i]).toArray(ExactRational[]::new);
                branchProbePoint = point;
                branchProbe = new CountBranchProbe(reduction.rows(), reduction.lower(), reduction.upper(), local, localChoice, budget,
                        feedbackRegion).history(branchHistory, representatives);
                if (!feedbackRegion) branchProbe.objective(reduction.objective(model.objective(true)));
            } else splitPoint(point, chosen);
            return;
        }
        counts = Arrays.stream(point).map(ExactRational::numerator).toArray(BigInteger[]::new);
        refineSupport();
    }

    private void splitPoint(ExactRational[] point, int chosen) {
        enqueue(current, bound(chosen, point[chosen].floor(), false));
        enqueue(current, bound(chosen, point[chosen].ceil(), true));
        state = State.SPLIT;
    }

    void inheritHint(IntegerCountBranch<K> parent) {
        if (inheritedHint != null) inheritedHint.close();
        inheritedHint = null;
        if (parent.sharedHint != null)
            PlanRetention.optional(budget, "lp_inherit", () -> inheritedHint = parent.sharedHint.retain());
    }

    private void selectLinearCoordinates() {
        if (linearCoordinates) return;
        // Keep Boolean allocation columns stable across sibling bound changes.
        // A retained point, its cuts and every retry share the same coordinates.
        BigInteger[] low = reduction.lower(), high = reduction.upper();
        boolean binary = true, finite = true;
        for (int i = 0; i < low.length; i++) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            if (high[i] == null) {
                binary = finite = false;
                break;
            }
            if (low[i].signum() < 0 || high[i].compareTo(BigInteger.ONE) > 0) binary = false;
        }
        finiteLinear = finite;
        reducedLinear = !binary && reduction.variables() != model.recipes.size();
        linearCoordinates = true;
    }

    private boolean startProbe() {
        if (!CountAlgorithm.EXACT.enabled(budget) || !budget.algorithmEnabled("count_lp_probe")) return false;
        selectLinearCoordinates();
        try {
            linear = ExactLinearProgram.probe(relaxationRows(),
                    reducedLinear ? reduction.objective(model.objective(true)) : model.objective(true),
                    budget, inheritedHint);
            return linear != null;
        } finally {
            if (inheritedHint != null) inheritedHint.close();
            inheritedHint = null;
        }
    }

    private void beginLinear() {
        if (!CountAlgorithm.EXACT.enabled(budget)) {
            // No split was produced. A different pending strategy may still
            // deliver a point, and this node remains explicitly unresolved.
            finishCountSearch();
            return;
        }
        if (deferred != null) {
            linear = deferred;
            deferred = null;
            return;
        }
        // A row extension has its own replay. Never repeat a failed
        // numerical visit on exactly the same root and bounds.
        if ((!sampled || !relaxationCuts.isEmpty()) && inheritedBasis == null && startProbe()) return;
        ordinaryLinear();
    }

    private void ordinaryLinear() {
        selectLinearCoordinates();
        boolean same = reducedLinear ? !inheritedBasisOriginal && reduction.coordinates().equals(inheritedCoordinates) :
                inheritedBasisOriginal;
        linear = new ExactLinearProgram(reducedLinear ? reduction.variables() : model.recipes.size(),
                relaxationRows(),
                reducedLinear ? reduction.objective(model.objective(true)) : model.objective(true), budget,
                same ? inheritedBasis : null, true);
        if (inheritedBasis != null) {
            inheritedBasis.close();
            inheritedBasis = null;
        }
    }

    // Splitting or parking the last exact point gains no coverage. A DEAD
    // schedule closes this branch even if the next optional operation fails.
    private boolean forcedMultiset() {
        return lower != null && Arrays.equals(lower, counts) && Arrays.equals(upper, counts) ||
                compiled && reduction.fixes(counts);
    }

    private boolean speculativeCandidate() { return onReject != Return.ORDINARY; }
    boolean networkProposal() { return onReject == Return.NETWORK; }
    boolean failureProposal() { return onReject == Return.FAILURE; }

    private void offer(OnReject continuation) {
        if (speculativeCandidate()) throw new IllegalStateException("Previous count proposal not settled");
        onReject = continuation;
        beginScheduling();
    }

    private void releasePendingConflicts() {
        budget.release(pendingConflictMemory);
        pendingConflictMemory = 0;
    }

    private void rejectSpeculativeCandidate() {
        rejectSpeculativeCandidate(false);
    }

    private void rejectSpeculativeCandidate(boolean retainSchedule) {
        var resume = onReject;
        if (resume != Return.RECOVERY && resume != Return.FAILURE &&
                !(resume instanceof Probe || resume instanceof Ratio)) proposeRepair();
        clearCandidate(retainSchedule);
        counts = null;
        onReject = Return.ORDINARY;
        if (resume instanceof AfterView next) afterViewSearch(next);
        else if (resume instanceof Probe split) splitPoint(split.point, split.chosen);
        else if (resume instanceof Ratio) afterBounds();
        else if (resume instanceof Fractional root) afterFractional(root.point, root.cuts);
        else switch ((Return) resume) {
            case RECOVERY -> { } // A second producer already owns continuation.
            case FAILURE -> failureNeighborhood.rejectFailureCandidate();
            case NETWORK -> beginConditioning();
            case CDCL -> {
                if (role.primary()) beginDiagram();
                else afterViewSearch(AfterView.YIELD);
            }
            case DOMAIN -> {
                if (role.primary()) afterBoolean();
                else afterViewSearch(AfterView.YIELD);
            }
            case ORDINARY -> throw new IllegalStateException("No candidate continuation");
        }
    }

    private void proposeRepair() {
        if (!failureNeighborhoodTried && CountAlgorithm.FAILURE.enabled(budget) &&
                scheduling != null && counts != null && lower != null) {
            failureNeighborhoodTried = true;
            BitSet region = scheduling.failureRegion();
            if (!region.isEmpty()) {
                var point = Arrays.stream(counts).map(ExactRational::of).toArray(ExactRational[]::new);
                // The failed word is a starting point for an optional search.
                // Give the originating producer its continuation immediately.
                failureNeighborhood = new CountNeighborhood(linearConstraints, lower, upper, point, budget)
                        .failureRegion(region);
                peers();
            }
        }
    }

    private void beginScheduling() {
        if (budget.tracingAlgorithms()) proposalSource =
                candidateOrigin == null ? budget.currentAlgorithmName() : candidateOrigin.algorithm();
        PlanStep reused = scheduleContinuations.witness(counts);
        if (reused != null) {
            beginAssembly(reused);
            return;
        }
        scheduling = scheduleContinuations.acquire(counts);
    }

    private boolean retryScheduleOrder() {
        if (witnessSchedule == null) return false;
        if (!witnessSchedule.retryAfterRejectedWitness()) {
            witnessSchedule.close();
            witnessSchedule = null;
            return false;
        }
        closeReplay();
        plan = null;
        preference = null;
        scheduling = witnessSchedule;
        witnessSchedule = null;
        return true;
    }

    IntegerCountBranch<K> shareSchedules(CountScheduleContinuations<K> pool) {
        if (initialized || sharedSchedules) throw new IllegalStateException("Late schedule pool handoff");
        scheduleContinuations.close();
        scheduleContinuations = pool;
        sharedSchedules = true;
        return this;
    }

    /** Drop only the candidate pipeline, retaining the searches that proposed it. */
    private void clearCandidate() {
        clearCandidate(false);
    }

    private void clearCandidate(boolean retainSchedule) {
        candidateFeedback(CountViewSearch.CandidateOutcome.UNRESOLVED);
        if (scheduling != null && (!retainSchedule || !scheduleContinuations.retain(scheduling))) scheduling.close();
        if (witnessSchedule != null) witnessSchedule.close();
        if (program != null) program.close();
        closeReplay();
        scheduling = null;
        witnessSchedule = null;
        proposalSource = null;
        program = null;
        plan = null;
        preference = null;
    }

    private long measuredWork() {
        // The coordinator drains work after each slice. Observations need a
        // separate lifetime clock across those handoffs, including worker moves.
        return observedWork + (measuringRun ? charges.pending(budget, runStarted) : 0);
    }

    private void candidateFeedback(CountViewSearch.CandidateOutcome outcome) {
        if (candidateOrigin == null) return;
        var origin = candidateOrigin;
        if (outcome != CountViewSearch.CandidateOutcome.SCHEDULE_WITNESS) candidateOrigin = null;
        boolean improved = feedbackIncumbent == null;
        if (outcome == CountViewSearch.CandidateOutcome.VERIFIED && !improved && preference != null) {
            try {
                improved = preference.preferredTo(feedbackIncumbent);
            } catch (RuntimeException failure) {
                PlanRetention.secondaryFailure(budget, "count_feedback_score", failure);
            }
        }
        viewSearch.feedback(origin, outcome, Math.max(0, measuredWork() - candidateStarted), improved);
    }

    private List<ExactLinearProgram.Constraint> relaxationRows() {
        var rows = new ArrayList<>(reducedLinear ? reduction.rows() : linearConstraints);
        rows.addAll(relaxationCuts);
        return rows;
    }

    private int fractionalChoice(ExactRational[] point) {
        int best = -1, bestActivity = -1;
        for (int id : reduction.representatives()) if (!point[id].integral()) {
            int activity = 0;
            int weight = knownChoices.size();
            for (var conflict : knownChoices) {
                for (var row : conflict.assumptions()) {
                    budget.check();
                    if (row.terms().containsKey(id)) activity += weight;
                }
                weight--;
            }
            if (activity > bestActivity) {
                best = id;
                bestActivity = activity;
            }
        }
        // Integer presolve may have rounded rows before discovering an
        // equality. The raw relaxation need not satisfy that equality, so
        // integral representatives alone do not certify an integer vector.
        if (best < 0) for (int id = 0; id < point.length; id++) if (!point[id].integral()) return id;
        return best;
    }

    private boolean rejectsChoices() {
        if (knownChoices.isEmpty()) return false;
        BigInteger[] low = new BigInteger[model.recipes.size()], high = new BigInteger[model.recipes.size()];
        Arrays.fill(low, BigInteger.ZERO);
        // Cheap decision bounds can reuse a learned core before rebuilding
        // propagation or simplex. General assumptions remain in the full model.
        for (var row : current) {
            budget.check();
            if (row.terms().size() != 1) continue;
            var term = row.terms().entrySet().iterator().next();
            int id = term.getKey();
            if (term.getValue().equals(BigInteger.ONE)) high[id] = high[id] == null ? row.upper() : high[id].min(row.upper());
            else if (term.getValue().equals(BigInteger.ONE.negate())) low[id] = low[id].max(row.upper().negate());
        }
        for (var conflict : knownChoices) if (conflict.impliedBy(low, high, budget)) {
            usedChoices.add(conflict);
            return true;
        }
        return false;
    }

    private void acceptWitness() {
        // Execution and representability are established. Neither pricing
        // nor optional improvement work is part of the feasibility receipt.
        state = State.FOUND;
        if (budget.tracingAlgorithms())
            budget.attribute(plan, proposalSource == null ? role.id : proposalSource);
        if (publisher != null) publisher.publishWitness(this);
        try {
            priceWitness();
        } catch (RuntimeException failure) {
            PlanRetention.secondaryFailure(budget, "count_improvement", failure);
            limit = PlanRetention.exhaustion(failure);
        }
    }

    private void priceWitness() {
        witnessExecutions = Arrays.stream(counts).reduce(BigInteger.ZERO, BigInteger::add);
        preference = PlanPreference.of(plan, replay.verifiedSummary(), witnessExecutions);
        if (lowerCost != null && lowerCost.cannotImprove(preference)) {
            partitioned = true;
            budget.note("count_cost_bound", "witness_attains_componentwise_lower_bound; no_improvement_branches");
        } else partitionCounts();
        if (witnessSchedule != null) {
            scheduleContinuations.remember(counts, witnessSchedule.witness());
            witnessSchedule.close();
            witnessSchedule = null;
        }
        candidateFeedback(CountViewSearch.CandidateOutcome.VERIFIED);
    }

    private void beginAssembly(PlanStep witness) {
        // A lifted program can arrive before this branch's first worker run.
        if (!admitWorkspace()) return;
        if (replay != null) throw new IllegalStateException("Pending witness replay");
        replay = new CountWitnessReplay<>(this);
        boolean lifted = witnessSchedule == null && counts != null && counts.length == model.recipes.size();
        replay.open(this, witness, scheduleContinuations.programs, lifted);
        if (replay.result() == CountWitnessReplay.Result.NO_WORKSPACE) state = State.UNRESOLVED;
    }

    private void closeReplay() {
        if (replay != null) replay.close();
        replay = null;
    }

    long workspace() {
        return workspace + (replay == null ? 0 : replay.reservation());
    }

    long witnessWorkspace() {
        long total = workspace();
        return plan != null && replay != null && replay.plan() == plan ? Math.min(total, replay.retained()) : total;
    }

    void transferWorkspace(long retained) {
        // The coordinator takes the receipt. Other charged storage, including
        // the suspended fold and solver, stays with this branch until close.
        memory += workspace() - retained;
        if (replay != null) replay.detachReservation();
        workspace = 0;
    }

    /** A lifted optional kernel exports a witness, never a proof or search exclusion. */
    void compiledCandidate(BigInteger[] candidate, PlanStep witness) {
        initialized = partitioned = candidateOnly = true;
        compileRecovery = false;
        counts = candidate;
        proposalSource = budget.currentAlgorithmName();
        beginAssembly(witness);
    }

    /** Continue the already paid execution search independently of its proposer. */
    void scheduledCandidate(CountSchedule<K> continuation) {
        initialized = partitioned = candidateOnly = autonomousSchedule = true;
        compileRecovery = false;
        scheduling = continuation;
        counts = continuation.counts();
        proposalSource = "count_schedule";
    }

    private void unresolved() {
        if (candidateOnly) {
            plan = null;
            state = State.UNRESOLVED;
            return;
        }
        if (speculativeCandidate()) {
            // A schedulable vector can still fail the exact force-crafting or
            // seed checks. Preserve the same continuation as scheduling failure.
            rejectSpeculativeCandidate();
            return;
        }
        plan = null;
        partitionCounts();
        state = State.UNRESOLVED;
    }

    boolean resume() {
        if (autonomousSchedule || rescue) return false;
        // A split root keeps its already-paid searches. Its children cover the
        // full domain; this continuation must never create the same children
        // again or make a local cutoff invalidate their coverage.
        if (role.proofOnly()) {
            if (limit != null || viewSearch == null || !viewSearch.resumable()) return false;
            clearCandidate();
            counts = null;
            onReject = Return.ORDINARY;
            viewSearch.resume();
            viewStage = AfterView.YIELD;
            state = State.OPEN;
            return true;
        }
        if (!role.primary()) {
            if (limit != null) return false;
            if (role == CountBranchRole.LEARNING_RATE ? cdcl == null : auxiliaryLcg == null) return false;
            state = State.OPEN;
            return true;
        }
        if (limit == null && hasCompanions()) {
            clearCandidate();
            if (failureProposal()) failureNeighborhood.rejectFailureCandidate();
            onReject = Return.ORDINARY;
            counts = null;
            companionsOnly = true;
            peers();
            state = State.OPEN;
            return true;
        }
        if (splitWitness || counts == null || memory == 0 || limit != null) return false;
        // Only the vector survives. Its former proposer and branch cursors
        // are gone. A rejected replay cannot resume or close their domains.
        releaseWorkspace();
        initialized = candidateOnly = rescue = true;
        state = State.OPEN;
        return true;
    }

    boolean retainSplitWitness() {
        if (state != State.SPLIT || !role.primary() || limit != null) return false;
        if (!hasCompanions()) return false;
        splitWitness = true;
        partitioned = true;
        budget.note("count_split_continuation", "owned_frontiers_retained; children_cover_domain");
        return resume();
    }

    boolean finiteProbing() {
        return peers != null && peers.finiteProbing();
    }

    private boolean hasCompanions() {
        return recovery != null || failureNeighborhood != null || viewSearch != null && viewSearch.resumable() ||
                peers != null && peers.active();
    }

    private CountBranchPortfolio peers;

    private CountBranchPortfolio peers() {
        if (peers == null) peers = new CountBranchPortfolio(this);
        return peers;
    }

    private void closeCompanions() {
        if (peers != null) peers.retire(reducedTransfers);
        peers = null;
        componentPartial = null;
        // The neighborhood borrows this domain's bound arrays.
        if (failureNeighborhood != null) failureNeighborhood.close();
        failureNeighborhood = null;
        failureNeighborhoodTried = companionsOnly = false;
    }

    private void repairCounts() {
        if (!failureNeighborhood.step()) return;
        counts = failureNeighborhood.counts();
        if (counts == null) {
            failureNeighborhood.close();
            failureNeighborhood = null;
        } else {
            offer(Return.FAILURE);
        }
    }

    private void advancePortfolio(BooleanSupplier stopped) {
        var ticket = peers.select(recovery != null);
        if (ticket == null) {
            state = State.UNRESOLVED;
            return;
        }
        var kind = (CountAlgorithm) ticket.key();
        try (var turn = ticket.begin()) {
            if (kind == CountAlgorithm.PRIMARY) {
                if (budget.metricsEnabled() || budget.tracingAlgorithms()) {
                    measuredStrategy = primaryStrategy();
                    try (var leaf = budget.algorithm(measuredStrategy)) { advancePrimary(stopped); }
                } else advancePrimary(stopped);
                return;
            }
            if (budget.metricsEnabled()) measuredStrategy = kind.id;
            var next = companionsOnly ? AfterView.YIELD : AfterView.REDUCE;
            switch (kind) {
                case FAILURE -> repairCounts();
                case RECOVERY -> {
                    turn.focus();
                    if (!recovery.step()) return;
                    var body = recovery.witness();
                    recovery.close();
                    recovery = null;
                    if (body != null) {
                        var used = PlanCountComputation.of(body);
                        counts = model.recipes.stream().map(r -> used.getOrDefault(r.id(), BigInteger.ZERO))
                                .toArray(BigInteger[]::new);
                        onReject = Return.RECOVERY;
                        proposalSource = CountAlgorithm.RECOVERY.id;
                        beginAssembly(body);
                    }
                }
                case VIEWS -> {
                    viewSearch.resume();
                    var outcome = viewSearch.advance();
                    if (outcome != TaskState.RUNNABLE) acceptView(next, outcome);
                }
                default -> {
                    switch (peers.step(kind, turn)) {
                        case CANDIDATE -> {
                            offer(next);
                        }
                        case CONTRADICTION -> learnContradiction();
                        case CONTINUE -> {}
                    }
                }
            }
        }
    }

    /** Same original recipe coordinates and exact domain, not just a similar matrix. */
    boolean sameAuxiliarySearch(IntegerCountBranch<K> other) {
        if (other == this || !role.lcg() || !other.role.lcg() || model != other.model ||
                auxiliaryLcg == null || other.auxiliaryLcg == null || limit != null || other.limit != null ||
                auxiliaryLcg.learnedRelaxationEnabled() != other.auxiliaryLcg.learnedRelaxationEnabled() ||
                !auxiliaryLive || !other.auxiliaryLive || memory == 0 || workspace == 0 ||
                other.memory == 0 || other.workspace == 0 || other.state != State.OPEN ||
                state != State.OPEN && state != State.UNRESOLVED ||
                !current.equals(other.current) || reduction == null || other.reduction == null ||
                reduction.variables() != other.reduction.variables())
            return false;
        var rows = reduction.rows();
        var otherRows = other.reduction.rows();
        if (rows.size() != otherRows.size()) return false;
        // Bounds accessors clone their arrays; this optional comparison owns
        // that temporary storage and declines when it does not fit.
        long bytes = 256L + 64L * reduction.variables();
        if (!budget.tryReserve(bytes)) return false;
        try {
            for (int i = 0; i < model.recipes.size(); i++) {
                budget.check();
                budget.check();
                budget.check();
            }
            if (!reduction.sameCoordinates(other.reduction)) return false;
            var low = reduction.lower();
            var high = reduction.upper();
            var otherLow = other.reduction.lower();
            var otherHigh = other.reduction.upper();
            for (int i = 0; i < low.length; i++) {
                budget.check();
                if (!low[i].equals(otherLow[i]) || !Objects.equals(high[i], otherHigh[i])) return false;
            }
            for (int r = 0; r < rows.size(); r++) {
                budget.check();
                var row = rows.get(r);
                var next = otherRows.get(r);
                if (!row.upper().equals(next.upper()) || row.terms().size() != next.terms().size()) return false;
                for (var term : row.terms().entrySet()) {
                    budget.check();
                    if (!term.getValue().equals(next.terms().get(term.getKey()))) return false;
                }
            }
            return true;
        } finally {
            budget.release(bytes);
        }
    }

    void releaseWorkspace() {
        if (reducedTransfers != null) reducedTransfers.close();
        reducedTransfers = null;
        if (!sharedSchedules) scheduleContinuations.close();
        closeViews();
        closeCompanions();
        if (linear != null) linear.close();
        if (obbt != null) obbt.close();
        obbt = null;
        if (diagram != null) diagram.close();
        diagram = null;
        if (propagating != null) propagating.close();
        if (finiteParameters != null) finiteParameters.close();
        finiteParameters = null;
        if (network != null) network.close();
        network = null;
        if (groups != null) groups.close();
        if (conditioning != null) conditioning.close();
        if (startup != null) startup.close();
        startup = null;
        if (recovery != null) recovery.close();
        if (probing != null) probing.close();
        probing = null;
        if (gomory != null) gomory.close();
        gomory = null;
        if (covering != null) covering.close();
        if (cliques != null) cliques.close();
        cliques = null;
        covering = null;
        if (rounding != null) rounding.close();
        rounding = null;
        if (rowBalance != null) rowBalance.close();
        rowBalance = null;
        if (zeroHalf != null) zeroHalf.close();
        zeroHalf = null;
        if (neighborhood != null) neighborhood.close();
        neighborhood = null;
        if (branchProbe != null) branchProbe.close();
        branchProbe = null;
        if (cdcl != null) cdcl.close();
        cdcl = null;
        branchProbePoint = neighborhoodPoint = null;
        coverPoint = coverFallback = null;
        if (congruence != null) congruence.close();
        congruence = null;
        if (scheduling != null) scheduling.close();
        if (witnessSchedule != null) witnessSchedule.close();
        if (supportSearch != null) supportSearch.close();
        if (program != null) program.close();
        closeReplay();
        onReject = Return.ORDINARY;
        linear = null;
        propagating = null;
        groups = null;
        conditioning = null;
        recovery = null;
        scheduling = null;
        witnessSchedule = null;
        supportSearch = null;
        program = null;
        tightRows = mirrored = null;
        budget.release(workspace);
        workspace = 0;
    }

    private void refineSupport() {
        var point = Arrays.stream(counts).map(ExactRational::of).toArray(ExactRational[]::new);
        if (refineMaterials(point)) {
            state = State.SPLIT;
            return;
        }
        CountGuard condition = execution.violated(point);
        if (condition == null) {
            startup = new CountStartup<>(model, counts, budget);
            return;
        }
        executionRefined = true;
        learn(condition);
        branch(condition);
        state = State.SPLIT;
    }

    private void branch(CountStartup.Cut cut) {
        executionRefined = true;
        if (!supportConflicts.contains(cut.guard())) supportConflicts.add(cut.guard());
        learnedChoices.add(cut.conflict());
        enqueue(current, cut.idle());
        if (!cut.guard().required().terms().isEmpty()) {
            var active = new ArrayList<>(current);
            active.add(cut.active());
            enqueue(active, cut.guard().required());
        }
        state = State.SPLIT;
    }

    private boolean refineMaterials(ExactRational[] point) {
        // A sibling can certify a new boundary while this LP is suspended.
        // Apply that shared proof before branching on a stale relaxation.
        for (var row : knownMaterials) {
            try {
                if (!CountGuard.exceeds(row, point, budget)) continue;
            } catch (ExactRational.PrecisionLimit wide) {
                // A sibling's cut may exceed this LP's arithmetic range.
                continue;
            }
            if (linearConstraints.contains(row)) continue;
            usedMaterials.add(row);
            enqueue(current, row);
            return true;
        }
        return false;
    }

    private void partitionCounts() {
        if (partitioned) return;
        partitioned = true;
        // Price the actual siblings and their exact prefix guards.
        // A fixed coordinate can still guard a later free one.
        int[] coordinates = onReject instanceof Ratio ratio ? ratio.free : compiled ? reduction.representatives() : null;
        int n = coordinates == null ? counts.length : coordinates.length;
        long bytes = 0;
        int last = 0;
        for (int j = 0; j < n; j++) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            int i = coordinates == null ? j : coordinates[j];
            int siblings = (counts[i].compareTo(lower[i]) > 0 ? 1 : 0) +
                    (upper[i] == null || counts[i].compareTo(upper[i]) < 0 ? 1 : 0);
            if (siblings == 0) continue;
            // Two shared prefix bounds, one bound and an immutable
            // reference array per sibling plus its construction scratch.
            long prefixSize = current.size() + 2L * j;
            if (prefixSize + 1 > Integer.MAX_VALUE - 8L) return;
            long added = 896L * (j - last) + siblings * (512L + 16L * (prefixSize + 1));
            if (added > Long.MAX_VALUE - bytes) return;
            bytes += added;
            last = j;
        }
        if (bytes != 0) {
            if (!budget.tryReserveSpare(bytes)) return;
            int previous = children.size();
            try {
                var prefix = new ArrayList<>(current);
                for (int j = 0; j <= last; j++) {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    int i = coordinates == null ? j : coordinates[j];
                    boolean below = counts[i].compareTo(lower[i]) > 0;
                    boolean above = upper[i] == null || counts[i].compareTo(upper[i]) < 0;
                    if (below) enqueue(prefix, bound(i, counts[i].subtract(BigInteger.ONE), false));
                    if (above) enqueue(prefix, bound(i, counts[i].add(BigInteger.ONE), true));
                    if (j == last) break;
                    prefix.add(bound(i, counts[i], false));
                    prefix.add(bound(i, counts[i], true));
                }
                partitionMemory = bytes;
            } finally {
                if (partitionMemory == 0) {
                    children.subList(previous, children.size()).clear();
                    budget.release(bytes);
                }
            }
        }
        // Disjoint siblings cover every OTHER vector only after the
        // entire partition exists. The retained cursor owns this vector.
        if (owesCoverage() && !speculativeCandidate() && (scheduling != null || counts == rejectedCounts))
            partitionCursor = counts;
    }

    void clearChildren() {
        children.clear();
        budget.release(partitionMemory);
        partitionMemory = 0;
    }

    private void closeRejectedCursor() {
        // The complementary vectors must have independent owners first.
        // Never publish an empty guard, even for the original root cursor.
        if (partitionCursor == null || partitionCursor != rejectedCounts || !owesCoverage()) return;
        cursorClosed = true;
        if (publisher != null && children.isEmpty()) publisher.publishContradiction(this);
    }

    private void learn(CountGuard condition) {
        if (!supportConflicts.contains(condition)) supportConflicts.add(condition);
        learnedChoices.add(condition.conflict());
    }

    // A closed domain already publishes its entire guard. Every lifted
    // child conflict would repeat that guard with extra assumptions.
    boolean importReducedConflicts(Object producer, Supplier<List<CountConflict>> source) {
        // Auxiliary branches publish only unconditional conflicts.
        if (!role.primary()) {
            if (current.isEmpty()) for (var conflict : source.get()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (conflict.assumptions().isEmpty()) {
                    learnedChoices.add(conflict);
                    break;
                }
            }
            return true;
        }
        if (reducedTransfers == null) reducedTransfers = new CountMapping.Archive(budget);
        boolean done = reducedTransfers.collect(producer, source,
                () -> CountMapping.representatives(reduction.representatives(), current));
        int before = learnedChoices.size();
        pendingConflictMemory += reducedTransfers.drain(learnedChoices);
        int added = learnedChoices.size() - before;
        if (added != 0) budget.note("count_view_conflicts", "imported=" + added + "; branch_guards=" + current.size());
        return done;
    }

    /** Drain one publication exactly once. Partial auxiliary conflicts
     * cannot establish an original-domain negative conclusion. */
    void publishChoices(CountConflictPool pool) {
        if (role.primary()) pool.add(learnedChoices);
        else pool.add(learnedChoices.stream().filter(c -> c.assumptions().isEmpty()).toList());
        pool.used(usedChoices);
        learnedChoices.clear();
        releasePendingConflicts();
        usedChoices.clear();
    }

    List<CountConflict> knownChoices() {
        return knownChoices;
    }

    private void branch(CountGuard conflict) {
        enqueue(current, bound(conflict.recipe(), BigInteger.ZERO, false));
        if (!conflict.required().terms().isEmpty()) {
            var required = new ArrayList<>(current);
            required.add(bound(conflict.recipe(), BigInteger.ONE, true));
            enqueue(required, conflict.required());
        }
    }

    private void learnMaterialConflict(ExactRational[] proof) {
        if (proof == null || proof.length < globalRows) return;
        // Combine only globally valid material rows. The other Farkas terms
        // describe this branch; dropping those terms leaves a reusable resource
        // inequality that is valid for all branches of THIS inventory snapshot.
        BigInteger scale = BigInteger.ONE;
        for (int i = 0; i < globalRows; i++) {
            scale = scale.divide(scale.gcd(proof[i].denominator())).multiply(proof[i].denominator());
            // Keep this optional LP combination within the representation
            // of the arithmetic used to separate it on sibling relaxations.
            if (scale.bitLength() > ExactRational.MAX_BITS) return;
        }
        Map<Integer, BigInteger> terms = new LinkedHashMap<>();
        BigInteger upper = BigInteger.ZERO;
        for (int i = 0; i < globalRows; i++) {
            BigInteger weight = proof[i].numerator().multiply(scale.divide(proof[i].denominator()));
            if (weight.signum() < 0) return;
            if (weight.signum() == 0) continue;
            upper = upper.add(linearConstraints.get(i).upper().multiply(weight));
            for (var term : linearConstraints.get(i).terms().entrySet()) {
                budget.check();
                terms.merge(term.getKey(), term.getValue().multiply(weight), BigInteger::add);
            }
        }
        var row = CountReduction.normalize(new ExactLinearProgram.Constraint(terms, upper));
        if (row.terms().isEmpty() || row.upper().bitLength() > ExactRational.MAX_BITS) return;
        for (var value : row.terms().values()) if (value.bitLength() > ExactRational.MAX_BITS) return;
        learnedMaterials.add(row);
    }

    private void enqueue(List<ExactLinearProgram.Constraint> prefix, ExactLinearProgram.Constraint constraint) {
        budget.wordOperations(0, prefix.size());
        var next = new ArrayList<>(prefix);
        next.add(constraint);
        children.add(List.copyOf(next));
    }

    private void afterViewSearch(AfterView continuation) {
        switch (continuation) {
            case NONE -> throw new IllegalStateException("No view continuation");
            case CONGRUENCE -> beginCongruence();
            case DIAGRAM -> beginDiagram();
            case YIELD -> {
                if (failureNeighborhood == null) state = State.UNRESOLVED;
                else companionsOnly = true;
            }
            case PORTFOLIO -> beginCompiledPortfolio();
            case PREPARE -> prepareDirect();
            case REDUCE -> { } // The owning stack is still on the branch.
        }
    }

    private void closeViews() {
        // Probing may fix a bound and replace the reduction. A result
        // from the old coordinates cannot be lifted through the new one.
        if (deferred != null) deferred.close();
        deferred = null;
        candidateFeedback(CountViewSearch.CandidateOutcome.UNRESOLVED);
        if (viewSearch != null) viewSearch.close();
        if (modelViews != null) modelViews.close();
        viewSearch = null;
        modelViews = null;
        viewStage = AfterView.NONE;
    }

    @Override
    public void close() {
        clearChildren();
        releasePendingConflicts();
        candidateFeedback(CountViewSearch.CandidateOutcome.UNRESOLVED);
        if (auxiliaryLcg != null) auxiliaryLcg.close();
        auxiliaryLcg = null;
        releaseWorkspace();
        if (inheritedBounds != null) {
            inheritedBounds.close();
            inheritedBounds = null;
        }
        if (sharedBounds != null) {
            sharedBounds.close();
            sharedBounds = null;
        }
        if (inheritedBasis != null) {
            inheritedBasis.close();
            inheritedBasis = null;
        }
        if (sharedHint != null) sharedHint.close();
        if (inheritedHint != null) inheritedHint.close();
        sharedHint = inheritedHint = null;
        if (sharedBasis != null) {
            sharedBasis.close();
            sharedBasis = null;
        }
        if (reduction != null) {
            reduction.close();
            reduction = null;
        }
        budget.release(memory);
        memory = 0;
    }
}
