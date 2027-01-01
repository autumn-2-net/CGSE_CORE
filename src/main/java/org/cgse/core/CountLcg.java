// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CountColumns.boundKey;

/**
 * Lazy bound-literal generation for mathematical integer domains. Bounds are
 * created by propagation or a split, never by enumerating a long domain. Each
 * implication records its antecedents at that trail prefix; first-UIP analysis
 * resolves those explanations into a reusable forbidden conjunction.
 */
final class CountLcg implements CountCursor.Learning {

    private record Literal(int variable, boolean minimum, BigInteger value) {

        Literal opposite() {
            return new Literal(variable, !minimum, value.add(minimum ? BigInteger.ONE.negate() : BigInteger.ONE));
        }

        ExactLinearProgram.Constraint row() {
            return new ExactLinearProgram.Constraint(Map.of(variable, minimum ? BigInteger.ONE.negate() : BigInteger.ONE),
                    minimum ? value.negate() : value);
        }
    }

    private record LinearReason(ExactLinearProgram.Constraint row, int except, BigInteger slack, int prefix, int rowId) {}

    /** Interior deletions carry flattened, pre-update bound explanations.
     * They belong only to the private support candidate, never a proof export. */
    private record Hole(int variable, int removed, int level, List<Literal> reason, long bytes) {}

    private static final class ExplainedLiteral {

        final Literal literal;
        final int source;
        int heapIndex;

        ExplainedLiteral(Literal literal, int source, int heapIndex) {
            this.literal = literal;
            this.source = source;
            this.heapIndex = heapIndex;
        }
    }

    /** Sources are stable during one analysis; no trail change crosses this cache. */
    private final class ConflictFrontier {

        final Map<Integer, ExplainedLiteral> terms = new LinkedHashMap<>();
        final List<ExplainedLiteral> latest = new ArrayList<>();

        void addAll(Collection<Literal> literals) {
            for (Literal literal : literals) {
                charge();
                if (rootTrue(literal)) continue;
                int key = boundKey(literal.variable, literal.minimum);
                ExplainedLiteral old = terms.get(key);
                if (old != null && (literal.minimum ? literal.value.compareTo(old.literal.value) <= 0 :
                        literal.value.compareTo(old.literal.value) >= 0)) continue;
                var explained = new ExplainedLiteral(literal, source(literal), old == null ? latest.size() : old.heapIndex);
                terms.put(key, explained);
                if (old == null) latest.add(explained);
                else latest.set(old.heapIndex, explained);
                // A stronger bound can only move its earliest implication later
                // on the unchanged trail. Preserve insertion order separately
                // for the learned clause and its subsequent watched literals.
                siftUp(explained);
            }
        }

        private void siftUp(ExplainedLiteral value) {
            int position = value.heapIndex;
            while (position > 0) {
                charge();
                int parent = (position - 1) >>> 1;
                ExplainedLiteral before = latest.get(parent);
                if (before.source >= value.source) break;
                latest.set(position, before);
                before.heapIndex = position;
                position = parent;
            }
            latest.set(position, value);
            value.heapIndex = position;
        }

        int highestLevel() {
            charge();
            return latest.isEmpty() ? 0 : trail.get(latest.get(0).source).level;
        }

        boolean asserting() {
            charge();
            if (latest.size() <= 1) return true;
            int second = latest.size() > 2 && latest.get(2).source > latest.get(1).source ? 2 : 1;
            return trail.get(latest.get(second).source).level < trail.get(latest.get(0).source).level;
        }

        int removeLatest() {
            charge();
            ExplainedLiteral removed = latest.get(0);
            terms.remove(boundKey(removed.literal.variable, removed.literal.minimum));
            ExplainedLiteral value = latest.remove(latest.size() - 1);
            if (latest.isEmpty()) return removed.source;
            int position = 0;
            while (2 * position + 1 < latest.size()) {
                charge();
                int child = 2 * position + 1;
                if (child + 1 < latest.size() && latest.get(child + 1).source > latest.get(child).source) child++;
                ExplainedLiteral after = latest.get(child);
                if (value.source >= after.source) break;
                latest.set(position, after);
                after.heapIndex = position;
                position = child;
            }
            latest.set(position, value);
            value.heapIndex = position;
            return removed.source;
        }

        List<Literal> literals() {
            return terms.values().stream().map(value -> value.literal).toList();
        }
    }

    private static final class Change {

        final Literal literal;
        final BigInteger old;
        final int level;
        final LinearReason linear;
        List<Literal> reason;
        long bytes;

        Change(Literal literal, BigInteger old, int level, List<Literal> reason, LinearReason linear, long bytes) {
            this.literal = literal;
            this.old = old;
            this.level = level;
            this.reason = reason;
            this.linear = linear;
            this.bytes = bytes;
        }
    }

    private static final class Stop extends RuntimeException {

        Stop() {
            super(null, null, false, false);
        }
    }

    private static final class Nogood {

        final List<Literal> terms;
        final int lbd;
        long used;
        final Watch first = new Watch(this), second = new Watch(this);
        Nogood pendingPrevious, pendingNext;
        boolean pending;

        Nogood(List<Literal> terms, int lbd, long used) {
            this.terms = terms;
            this.lbd = lbd;
            this.used = used;
        }
    }

    /** Intrusive subscriptions avoid allocating a new list entry when a watch moves. */
    private static final class Watch {

        final Nogood clause;
        int term = -1;
        Watch previous, next;

        Watch(Nogood clause) { this.clause = clause; }
    }

    private static final class RowActivity {

        boolean valid;
        boolean finiteLong = true;

        BigInteger minimum = BigInteger.ZERO;
        // A null arbitrary-precision value denotes the exact primitive sum.
        // The row estimate already covers this scalar; no extra cache grows.
        long minimumLong;
        BigInteger maximumChange = BigInteger.ZERO;
        int infinities, infiniteXor;
        int[] booleanOrder;

        BigInteger minimum() {
            return minimum == null ? BigInteger.valueOf(minimumLong) : minimum;
        }

        void add(BigInteger coefficient, BigInteger delta) {
            if (minimum == null && (finiteLong || coefficient.bitLength() <= 63 && delta.bitLength() <= 63)) {
                // Static finite boxes already bound both operands. Rows
                // with initially open bounds need the dynamic check above.
                // The product and the accumulated sum still need checks:
                // individually small terms can overflow, including on undo.
                try {
                    long change = Math.multiplyExact(coefficient.longValue(), delta.longValue());
                    minimumLong = Math.addExact(minimumLong, change);
                    return;
                } catch (ArithmeticException overflow) {
                    // Promote before updating, retaining the exact old sum.
                }
            }
            minimum = minimum().add(coefficient.multiply(delta));
        }
    }

    private final PlanningBudget budget;
    // Borrowed only by CountSupportedSearch; its consequences never leave that
    // candidate owner as proof rows, root bounds or learned clauses.
    private CountEqualitySupport equalitySupport;
    private SupportUpdate supportUpdate;
    private int supportRow = -1, supportTrail;
    private long supportStart;
    private int[] domainMasks, domainFull;
    private Hole[][] holeReasons;
    private List<Hole> holeTrail;
    private BitSet holePending;
    private long holesRemoved, holesRestored;
    private List<ExactLinearProgram.Constraint> rows;
    private final BigInteger[] rootLow, rootHigh, low, high;
    private final BigInteger[] levelZeroLow, levelZeroHigh;
    private long rootVersion, minimizationWork, minimized;
    private CountModelViews.View rootOwner;
    private int initialized, firstInteger = -1, minimizeFrom = -1;
    private boolean minimizeRequested, minimizationEnabled;
    private final double[] activity;
    private RowActivity[] rowActivity;
    private final CountColumns incident;
    // Satisfied original inequalities at the all-lower point. Raising a
    // lower endpoint can only spoil rows with a positive incidence. Undo
    // clears the certificate before restoring any endpoints. Never used
    // for a proposed point, learned row or imported conjunction.
    private final long[] satisfied;
    private int usedWords;
    private final List<List<Integer>> boundTrail = new ArrayList<>();
    private final Deque<Integer> queue = new ArrayDeque<>();
    private final BitSet queued = new BitSet();
    private final List<Change> trail = new ArrayList<>();
    private final List<Nogood> clauses = new ArrayList<>();
    private final Watch[] watches;
    private Nogood pendingClause, lastPendingClause;
    private final List<CountConflict> learned = new ArrayList<>(), proofSteps = new ArrayList<>();
    private final Set<CountConflict> imported = new LinkedHashSet<>();
    private final Set<ExactLinearProgram.Constraint> importedRows = new LinkedHashSet<>();
    private final List<CountLpLearning.Cut> sharedRows = new ArrayList<>();
    private boolean shareRows;
    private final boolean admissionMemoryLimited;
    private List<Literal> conflict;
    private BigInteger[] counts;
    private PointCheck checking;
    private Selection selection;
    // Between conflicts domains only shrink and the activity vector is
    // constant. The previous winner bounds the best remaining score.
    private int fixedPrefix;
    private double activityCeiling = Double.POSITIVE_INFINITY;
    private int level, decisions, conflicts, jumps, restarts, nextRestart = 64;
    private long work, workTicks, memory, rootProgress, learnedProgress, relaxedReasons, lazyReasons, explainedReasons;
    private double increment = 1;
    private boolean complete, infeasible, indexingStarted, skipDifferences;
    private int indexed;
    private Iterator<Map.Entry<Integer, BigInteger>> indexing;
    private ExactLinearProgram.Constraint indexingRow;
    private CountDifference differences;
    private AnytimeQueue peers;
    private AnytimeQueue.Ticket differenceTicket, treeTicket;
    private final boolean retainProof, ownCertificate;
    private CountProof.Source proofSource;
    private CountProof.Certificate certificate;
    private CountProof.Certificate differenceProof;
    private boolean lockBranching;
    private int lowFirstStart, lowFirstColumns;
    private int zeroCursor, zeroEnd;
    private boolean flowBranching;
    private int deficitRow = -1;
    private List<Integer> zeroPreferences = List.of();
    private int nextPreference;
    private boolean cycleRestart;
    private CountLockBranch lockScores;
    private BigInteger[] savedValues;
    private boolean finiteHintTried;
    private double[] finiteHint;
    private CountLpHint.Session finiteHintSession;
    private int hintColumn;
    private boolean integerHint;
    private CountLpHint.Result hintResult;
    private Rounding hintRounding;
    private long hintWorkspace;
    private int fixedPeak;
    private boolean learnedRelaxation;
    private boolean integerRelaxation;
    private int relaxationFocus = -1;
    private int originalRows, relaxationDecisions = -1, relaxationConflicts = -1;
    private long relaxationCalls, relaxationCuts, relaxationMisses, relaxationNumericalWork;
    private boolean awaitingRelaxation;
    private double[] relaxationPoint;
    private ExactLinearProgram.Constraint relaxationPreference;
    // Equal or colliding wide premises need no full equality check just to
    // enter this index. Compare exact rows only when a cut is proposed.
    private record Known(ExactLinearProgram.Constraint row, Known next) {}
    private Map<Integer, Known> relaxationKnown;
    private final List<CountProof.Combination> derivedRows = new ArrayList<>();
    private final Set<ExactLinearProgram.Constraint> cycleRows = new HashSet<>();
    private CountCycleElimination cycling;
    private AnytimeQueue.Ticket cycleTicket;
    private long cycleWork;
    private int cycleFirst, cycleNext, cycleStart;
    private int repeatDecision = -1, repeatConflict = -1, splitVariable = -1;
    private boolean splitUp;
    private CountLpLearning.Session lpSession;
    private CountIntegerLpLearning integerLpSession;
    private CountLcgReliability reliability;
    private CountLcgRowPool rowPool;
    private int pendingVariable = -1, pendingLevel, pendingTrail;
    private boolean pendingUp;
    private double pendingPoint;

    private void observeDecision(boolean cutoff) {
        if (reliability == null || pendingVariable < 0) return;
        if (pendingLevel == level) reliability.observe(pendingVariable, pendingUp, pendingPoint,
                Math.max(0, trail.size() - pendingTrail - 1), cutoff);
        pendingVariable = -1;
    }

    private void wakeRow(int id) {
        invalidateRow(id);
        enqueue(id);
    }

    private void invalidateRow(int id) {
        if (rowActivity[id] != null) rowActivity[id].valid = false;
    }

    /** Opt-in Boolean LP explanations; ordinary lazy-bound searches retain their old path. */
    CountLcg learnedRelaxation() {
        try {
            return enableLearnedRelaxation(false);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    CountLcg integerRelaxation() {
        return integerRelaxation(-1);
    }

    CountLcg integerRelaxation(int focus) {
        if (!learnedRelaxation) relaxationFocus = focus;
        try {
            return enableLearnedRelaxation(true);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private CountLcg enableLearnedRelaxation(boolean integers) {
        if (learnedRelaxation || !importedRows.isEmpty() || !cycleRows.isEmpty() || complete || low.length < 2) return this;
        for (int i = 0; !integers && i < low.length; i++) {
            charge();
            if (!IntegerBounds.binary(low[i], high[i])) return this;
        }
        long bytes = 256L + 16L * low.length + 80L * rows.size();
        if (!budget.tryReserve(bytes)) return this;
        memory += bytes;
        rows = new CountBranchRows.Relaxation(rows);
        // Late activation keeps the exact linear lookup for its missing prefix.
        if (!indexingStarted) relaxationKnown = new HashMap<>();
        originalRows = rows.size();
        learnedRelaxation = true;
        integerRelaxation = integers;
        if (integers) integerLpSession = new CountIntegerLpLearning();
        else lpSession = new CountLpLearning.Session(false);
        if (!integers) reliability = new CountLcgReliability(low.length, budget, this::charge);
        rowPool = new CountLcgRowPool(originalRows, low.length, budget, this::charge);
        return this;
    }

    boolean learnedRelaxationEnabled() {
        return learnedRelaxation;
    }

    void shareRows() {
        shareRows = true;
    }

    List<CountLpLearning.Cut> sharedRows() {
        return prefix(sharedRows);
    }

    /** The auxiliary portfolio arm uses shorter integer clauses; other arms retain their ordering. */
    CountLcg minimizeIntegerConflicts() {
        minimizeRequested = true;
        return this;
    }

    private boolean initialize() {
        while (initialized < low.length) {
            charge();
            int i = initialized++;
            if (domainMasks != null) initializeDomain(i);
            // Only nonnegative counts can use the root catalog dictionary.
            if (proofSource != null && rootLow[i].signum() < 0) proofSource = null;
            boundTrail.add(new ArrayList<>());
            boundTrail.add(new ArrayList<>());
            if (rootHigh[i] != null && rootLow[i].compareTo(rootHigh[i]) > 0) conflict = List.of();
            if (firstInteger < 0 && (rootHigh[i] == null || !rootLow[i].equals(rootHigh[i]) &&
                    !(rootLow[i].signum() == 0 && BigInteger.ONE.equals(rootHigh[i])))) firstInteger = i;
            if (budget.yieldRequested()) return false;
        }
        if (!minimizeRequested || minimizationEnabled || firstInteger < 0) return true;
        // Only this arm needs to distinguish [a,a+1] from a wider interval.
        if (minimizeFrom < 0) minimizeFrom = firstInteger;
        while (minimizeFrom < rootLow.length && !minimizationEnabled) {
            int i = minimizeFrom++;
            if (i != firstInteger) charge();
            if (rootHigh[i] == null) minimizationEnabled = true;
            else if (!rootLow[i].equals(rootHigh[i]) && !(rootLow[i].signum() == 0 && BigInteger.ONE.equals(rootHigh[i]))) {
                integerCost(rootLow[i], BigInteger.ONE);
                minimizationEnabled = !rootLow[i].add(BigInteger.ONE).equals(rootHigh[i]);
            }
            if (budget.yieldRequested()) return false;
        }
        minimizeRequested = false;
        return true;
    }

    /** After a propagation stall, try omitting neutral conversions before
     * assigning substitutions. These are reversible decisions, never cuts. */
    void preferZeroOnStall(List<Integer> columns) {
        zeroPreferences = columns;
    }

    /** Probe omitting new payments once each. Positive credit remains
     * in the ordinary search after conflict, restart or backtracking. */
    void preferFree(int start, int end) {
        if (complete) return;
        if (start < 0 || end < start || end > low.length) throw new IllegalArgumentException("Invalid credit range");
        zeroCursor = start;
        zeroEnd = end;
    }

    /** Prefer the specified half-open column range, leaving earlier recipe
     * counts free to increase when that reduces a bounded supply credit. */
    CountLcg lowFirstRange(int start, int end) {
        if (complete) return this; // Workspace refusal retains no variable arrays.
        if (start < 0 || end < start || end > low.length) throw new IllegalArgumentException("Invalid priority column range");
        lowFirstStart = start;
        lowFirstColumns = end;
        return this;
    }

    void trimLockScores(long request, PlanningBudget.Pressure level) {
        if (lockScores != null) lockScores.trim(request, level);
    }

    /** An independent rounding arm; the default search keeps its old ordering. */
    CountLcg lockBranching() {
        if (lockBranching || complete) return this;
        long bytes = 128L + 32L * low.length;
        try {
            if (!budget.tryReserve(bytes)) return this;
            memory += bytes;
            savedValues = new BigInteger[low.length];
            // Locks already describe the active row structure. Do not count
            // the constructor's static row degrees again: redundant bounds
            // would then change this arm's initial ordering.
            if (indexingStarted) Arrays.fill(activity, 0);
            lockBranching = true;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
        return this;
    }

    CountLcg(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
             PlanningBudget budget) {
        this(rows, lower, upper, budget, false);
    }

    CountLcg(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
             PlanningBudget budget, boolean retainProof) {
        this(rows, lower, upper, budget, retainProof, Purpose.COUNT, null);
    }

    /** The owner has measured every stored coefficient, including explicit zeros. */
    CountLcg(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
             PlanningBudget budget, long terms) {
        this(rows, new CountModelViews.Domains(lower, upper, 0), budget, false, Purpose.COUNT, null, terms);
    }

    // Only the owning search may bind a covering domain. Proposals and
    // conditional subproblems keep their roots private.
    CountLcg(CountModelViews.View view, CountModelViews.Domains scope, PlanningBudget budget,
             CountProof.Source source, boolean originalVisit) {
        this(view.rows(), scope, budget, false,
                originalVisit ? Purpose.ORIGINAL : Purpose.ALTERNATIVE, source, view.shape().terms());
        if (scope.covers(view)) rootOwner = view;
    }

    static long workspaceBytes(int variables, int rows, long terms) {
        return 2112 + 552L * variables + 112L * terms + 256L * rows + 16L + 8L * words(rows);
    }

    private static int words(int rows) {
        return (rows + Long.SIZE - 1) >>> 6;
    }

    // One indexing scan, then a first root pass (queue visits, activity
    // and width products on word-sized endpoints). Admission only. Actual
    // charges include precision, revisits, explanations and final checks.
    static long rootVisit(int variables, int rows, long terms) {
        long scans = variables + 2L * rows + 2L * terms + 1;
        return PlanningBudget.units(scans * PlanningBudget.Operation.SCAN.ticks +
                2L * terms * PlanningBudget.Operation.INTEGER.ticks);
    }

    // Keep the small-domain admission rules of capturedFlow even when
    // trying the ordinary relaxation before a supplier commitment.
    void relaxBeforeSupply() {
        flowBranching = false;
    }

    // A physical proposal can contain slot restrictions or activation guards
    // that are not consequences of a count matrix. Its sole export is a
    // candidate for the independent physical verifier, never a count proof.
    private enum Purpose { COUNT, ORIGINAL, ALTERNATIVE, PROPOSAL, FLOW_PROPOSAL }

    static CountLcg proposal(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                             PlanningBudget budget, boolean flow) {
        // The owner selects every visit. There is no proposal sub-budget.
        return new CountLcg(rows, lower, upper, budget, false,
                flow ? Purpose.FLOW_PROPOSAL : Purpose.PROPOSAL, null);
    }

    static CountLcg proposal(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                             PlanningBudget budget, boolean flow, long terms) {
        return new CountLcg(rows, new CountModelViews.Domains(lower, upper, 0), budget, false,
                flow ? Purpose.FLOW_PROPOSAL : Purpose.PROPOSAL, null, terms);
    }

    private CountLcg(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                     PlanningBudget budget, boolean retainProof, Purpose purpose,
                     CountProof.Source source) {
        this(rows, new CountModelViews.Domains(lower, upper, 0), budget, retainProof, purpose, source,
                rows.stream().mapToLong(r -> r.terms().size()).sum());
    }

    private CountLcg(List<ExactLinearProgram.Constraint> rows, CountModelViews.Domains box,
                     PlanningBudget budget, boolean retainProof, Purpose purpose,
                     CountProof.Source source, long terms) {
        this.rows = rows;
        originalRows = rows.size();
        skipDifferences = !budget.algorithmEnabled("count_lcg_difference");
        this.budget = budget;
        this.flowBranching = purpose == Purpose.FLOW_PROPOSAL;
        var journal = purpose == Purpose.PROPOSAL || flowBranching ? null : budget.proofJournal();
        this.ownCertificate = retainProof;
        this.retainProof = retainProof || journal != null;
        if (source != null && source.journal() != journal) source = null;
        boolean admitted = (purpose != Purpose.PROPOSAL && !flowBranching || budget.algorithmEnabled(CountRequests.LCG))
                && CountModelViews.representable(box.size(), rows.size(), terms);
        long bytes = admitted ? workspaceBytes(box.size(), rows.size(), terms) : 0;
        admissionMemoryLimited = admitted && !budget.tryReserve(bytes);
        admitted &= !admissionMemoryLimited;
        memory = admitted ? bytes : 0;
        try {
            rootLow = admitted ? box.lower() : new BigInteger[0];
            rootHigh = admitted ? box.upper() : new BigInteger[0];
            low = rootLow.clone();
            high = rootHigh.clone();
            levelZeroLow = rootLow.clone();
            levelZeroHigh = rootHigh.clone();
            activity = new double[low.length];
            rowActivity = new RowActivity[admitted ? rows.size() : 0];
            watches = new Watch[low.length];
            incident = new CountColumns(low.length);
            satisfied = new long[words(rowActivity.length)];
            if (!admitted) {
                proofSource = null;
                complete = true;
                return;
            }
            proofSource = source;
        } catch (RuntimeException | Error failure) {
            budget.release(memory);
            memory = 0;
            throw failure;
        }
    }

    /** Indexing shares one pass across propagation and the sparse dual.
     * The cursor, including the next nonzero, is independent of worker and slice. */
    boolean index() {
        if (complete) return true;
        if (!initialize()) return false;
        if (indexed == originalRows) return true;
        indexingStarted = true;
        while (indexed < originalRows) {
            if (indexing == null) {
                charge();
                var row = indexingRow = rows.get(indexed);
                indexing = relaxationKnown == null ? row.terms().entrySet().iterator() : row.indexingTerms();
                // The public dual certificate represents at most 16384 coordinates.
                if (!skipDifferences && row.terms().size() == 2) {
                    if (differences == null) differences = new CountDifference(rootLow, rootHigh, budget);
                    long mark = nestedMark();
                    try {
                        if (!differences.index(row)) {
                            differences.close();
                            differences = null;
                            skipDifferences = true;
                        }
                    } finally { finishNested(mark); }
                }
            }
            while (indexing.hasNext()) {
                var term = indexing.next();
                charge();
                if (term.getValue().signum() != 0) {
                    int id = term.getKey();
                    incident.add(indexed, term);
                    activity[id] += 1.0 / indexingRow.terms().size();
                }
                if (budget.yieldRequested()) return false;
            }
            rememberRow(indexingRow);
            indexingRow = null;
            enqueue(indexed++);
            indexing = null;
            if (indexed < originalRows && budget.yieldRequested()) return false;
        }
        if (differences != null) {
            if (differences.ready()) {
                peers = new AnytimeQueue(budget);
                differenceTicket = peers.add(differences, "count_lcg_difference");
                treeTicket = peers.add(this, "count_lcg_tree");
            } else {
                differences.close();
                differences = null;
            }
        }
        return true;
    }

    private boolean visit() {
        if (indexed < originalRows && !index()) return false;
        indexingStarted = true;
        if (peers == null) return advance();
        // Do not let a peer inspect an intermediate trail/box. Charge the
        // continuation to the original tree, including on worker migration.
        if (undoTo >= 0) {
            long start = budget.serviceTicks();
            try (var observation = budget.algorithm("count_lcg_tree")) {
                return advance();
            } finally { treeTicket.account(budget.serviceTicks() - start); }
        }
        // A pending witness is already at a fixed point. Finish checking it
        // under the outer grant before another optional cycle probe. Account
        // that continuation to its producing tree, even on a different worker.
        if (checking != null && !checking.rejected && checking.current()) {
            long start = budget.serviceTicks();
            try (var observation = budget.algorithm("count_lcg_tree")) {
                if (!checking.advance(true) || checking.rejected) return false;
            } finally { treeTicket.account(budget.serviceTicks() - start); }
            return verifiedPoint();
        }
        var selected = peers.select();
        try (var turn = selected.begin()) {
            if (selected == treeTicket) return advance();
            if (selected == cycleTicket) {
                long before = work, mark = nestedMark();
                try {
                    advanceCycle();
                } finally {
                    finishNested(mark);
                    cycleWork += work - before;
                }
                return false;
            }
            long mark = nestedMark();
            try {
                do {
                    if (differences.step()) {
                        differenceProof = differences.proof();
                        differenceTicket.finish();
                        if (differenceProof != null) {
                            infeasible = true;
                            return finish("difference_cycle");
                        }
                        differences.close();
                        differences = null;
                        differenceTicket = null;
                        if (cycling == null) resetPeers();
                        break;
                    }
                } while (!turn.yielded());
            } finally { finishNested(mark); }
            return false;
        }
    }

    @Override public boolean step() {
        if (complete) return true;
        if (!initialize()) return false;
        // A root conflict closes the model during propagation. Publishing it
        // needs neither another service turn nor conflict-analysis workspace.
        if (!rootConflict() && visit()) return true;
        if (!rootConflict()) return false;
        conflicts++;
        infeasible = true;
        return finish("proven_infeasible");
    }

    private boolean rootConflict() {
        return conflict != null && (level == 0 || conflict.isEmpty());
    }

    private boolean advance() {
        // Yield only between atomic propagation/analysis operations. Throwing
        // from charge() used to lose a dequeued row or half of an explanation.
        // A suspended search retains its queue, trail, activities and clauses.
        try {
            if (undoTo >= 0) { resumeUndo(); return complete; }
            if (supporting()) {
                propagateSupport();
                return false;
            }
            if (checking != null) {
                if (checking.current()) return checkAndBranch();
                checking = null;
            }
            if (selection != null) {
                if (propagated()) return selectVariable();
                selection = null;
            }
            if (lockScores != null && lockScores.pending()) {
                if (propagated()) return round();
                // A peer imported a constraint while the vote was parked.
                // Propagate before making a decision on the changed box.
                lockScores.close();
            }
            if (awaitingRelaxation) {
                // A fixed point has already been checked. Rechecking it on
                // every grant can consume the entire grant indefinitely.
                // A newly learned fact must still propagate first.
                awaitingRelaxation = false;
                if (propagated()) return branch(true);
                // A new fact invalidates a partial eligibility scan or
                // integer check. The frozen LP direction remains advisory.
                hintColumn = 0;
                integerHint = false;
                hintRounding = null;
            }
            charge();
            if (conflict != null) {
                observeDecision(true);
                analyze();
                return complete;
            }
            if (holePending != null && !holePending.isEmpty()) {
                int variable = holePending.nextSetBit(0);
                holePending.clear(variable);
                trimHoles(variable);
                return false;
            }
            if (!queue.isEmpty()) {
                if (splitLongPropagation()) return false;
                int id = queue.removeFirst();
                queued.clear(id);
                if (rowPool == null || rowPool.active(id)) {
                    long before = work;
                    int beforeTrail = trail.size();
                    propagate(id);
                    if (conflict == null && equalitySupport != null) {
                        supportRow = id;
                        supportStart = before;
                        supportTrail = beforeTrail;
                        if (!budget.yieldRequested()) propagateSupport();
                    } else if (rowPool != null) rowPool.observed(id, trail.size() - beforeTrail +
                            (conflict == null ? 0 : low.length), work - before, decisions);
                }
                return false;
            }
            if (pendingClause != null) {
                Nogood clause = pendingClause;
                unschedule(clause);
                propagate(clause);
                return false;
            }
            observeDecision(false);
            // Propagation can finish a witness at a restart boundary.
            // Validate the current point before undoing the trail.
            boolean restart = conflicts >= nextRestart && level > 0;
            if (!restart && rowPool != null) {
                rowPool.maintain(decisions, this::invalidateRow, this::wakeRow);
                if (!queue.isEmpty()) return false;
            }
            checking = new PointCheck(low);
            return checkAndBranch();
        } catch (Stop stopped) {
            return finish("workspace_limit");
        }
    }

    private boolean checkAndBranch() {
        if (!checking.advance(true)) return false;
        if (!checking.rejected) return verifiedPoint();
        checking = null;
        if (conflicts >= nextRestart && level > 0) {
            backtrack(0, Resume.RESTART);
            restarts++;
            nextRestart = conflicts + Math.min(2048, 64 << Math.min(5, Integer.numberOfTrailingZeros(restarts + 1)));
            return false;
        }
        if (splitPriority()) return false;
        while (cycleRestart && nextPreference < zeroPreferences.size()) {
            charge();
            int id = zeroPreferences.get(nextPreference++);
            if (low[id].signum() != 0 || high[id] != null) continue;
            level++;
            decisions++;
            tighten(new Literal(id, false, BigInteger.ZERO), null);
            return false;
        }
        if (flowBranching && conflicts == 0 && branchSupply()) return false;
        return branch(false);
    }

    private boolean verifiedPoint() {
        checking = null;
        counts = low.clone();
        return finish("verified_witness");
    }

    private boolean propagated() {
        return !supporting() && queue.isEmpty() && conflict == null && pendingClause == null &&
                (holePending == null || holePending.isEmpty());
    }

    private boolean branch(boolean resume) {
        if (learnedRelaxation && (newRelaxation() || pendingRelaxation())) {
            if (visitRelaxation(resume)) return counts != null ? finish("verified_lp_rounding") : complete;
            if (relaxationPoint != null) {
                // Publish a usable direction before ranking the next branch.
                // Its owner may start a repair immediately at any grant size.
                awaitingRelaxation = true;
                return false;
            }
        }
        if (!finiteHint()) {
            awaitingRelaxation = true;
            return false;
        }
        if (counts != null) return finish("verified_lp_rounding");
        if (!lockBranching) return decide(null);
        if (lockScores == null) lockScores = new CountLockBranch(budget);
        lockScores.begin(rows, incident, low, high, activity);
        return round();
    }

    private boolean round() {
        long mark = nestedMark();
        try {
            if (!lockScores.step()) return false;
        } finally {
            finishNested(mark);
        }
        // Reward only a new propagation depth, never repeated restarts.
        fixedPeak = Math.max(fixedPeak, lockScores.fixed());
        return decide(lockScores.decision());
    }

    private boolean decide(CountLockBranch.Decision preferred) {
        if (preferred != null && preferred.variable() >= 0 && relaxationPoint == null)
            return split(preferred.variable(), preferred);
        selection = new Selection(preferred);
        return selectVariable();
    }

    /** The LP reliability score needs the best fractional column first.
     * Keep the tie order and defer all changes to the trail until both
     * passes are complete. */
    private final class Selection {
        final CountLockBranch.Decision preferred;
        final boolean rankActivity;
        int next, best, candidate = -1, reconsidered;
        double score = -1;

        Selection(CountLockBranch.Decision preferred) {
            this.preferred = preferred;
            best = preferred == null ? -1 : preferred.variable();
            rankActivity = best < 0;
            next = fixedPrefix;
        }

        boolean step() {
            while (next < low.length) {
                if (budget.yieldRequested()) return false;
                int i = next++;
                if (rankActivity) charge();
                if (low[i].equals(high[i])) {
                    if (i == fixedPrefix) fixedPrefix++;
                    continue;
                }
                if (rankActivity && (best < 0 || activity[i] > activity[best])) {
                    best = i;
                    // Ties favor the first live column. LP scoring still
                    // needs all fractional columns, including lower ranks.
                    if (relaxationPoint == null && activity[i] >= activityCeiling) return true;
                }
                if (relaxationPoint != null) {
                    charge();
                    double fraction = fraction(i);
                    double merit = fraction * (1 + activity[i]);
                    if (fraction > 1e-6 && merit > score) {
                        candidate = i;
                        score = merit;
                    }
                }
            }
            if (candidate < 0) {
                if (rankActivity && best >= 0) activityCeiling = activity[best];
                return true;
            }
            if (reconsidered == 0) best = candidate;
            if (reliability == null) return true;
            while (reconsidered < low.length) {
                if (budget.yieldRequested()) return false;
                int i = reconsidered++;
                if (low[i].equals(high[i])) continue;
                charge();
                double fraction = fraction(i);
                double merit = fraction * (1 + activity[i]) * reliability.factor(i, candidate, relaxationPoint);
                if (fraction > 1e-6 && merit > score) {
                    best = i;
                    score = merit;
                }
            }
            reliability.chosen(best, candidate);
            return true;
        }

        private double fraction(int i) {
            double value = relaxationPoint[i];
            return Math.min(Math.abs(value - Math.floor(value)), Math.abs(Math.ceil(value) - value));
        }
    }

    private boolean selectVariable() {
        if (!selection.step()) return false;
        var selected = selection;
        selection = null;
        return split(selected.best, selected.preferred);
    }

    private boolean split(int best, CountLockBranch.Decision preferred) {
        if (best < 0) throw new IllegalStateException("Fixed integer assignment was not propagated");
        BigInteger middle = high[best] == null ? low[best].add(low[best].abs().max(BigInteger.ONE)) :
                low[best].add(high[best].subtract(low[best]).shiftRight(1));
        if (domainMasks != null && domainMasks[best] != domainFull[best]) {
            // Split between allowed values, without visiting an excluded
            // singleton. The complementary bound remains a normal LCG
            // decision; trimming its endpoint has an explicit explanation.
            int remaining = currentMask(best);
            int skip = (Integer.bitCount(remaining) - 1) / 2;
            while (skip-- > 0) { charge(); remaining &= remaining - 1; }
            middle = rootLow[best].add(BigInteger.valueOf(Integer.numberOfTrailingZeros(remaining)));
        }
        level++;
        decisions++;
        boolean up = preferred != null && preferred.up();
        if (finiteHint != null) {
            charge();
            if (Double.isFinite(finiteHint[best]) && finiteHint[best] >= low[best].doubleValue() &&
                    (high[best] == null || finiteHint[best] <= high[best].doubleValue()))
                up = finiteHint[best] > middle.doubleValue();
        }
        if (savedValues != null && savedValues[best] != null) up = savedValues[best].compareTo(middle) > 0;
        if (relaxationPoint != null && Double.isFinite(relaxationPoint[best]))
            up = integerRelaxation ? relaxationPoint[best] > middle.doubleValue() : relaxationPoint[best] >= 0.5;
        if (reliability != null) {
            pendingVariable = best;
            pendingLevel = level;
            pendingTrail = trail.size();
            pendingUp = up;
            pendingPoint = relaxationPoint == null ? 0.5 : relaxationPoint[best];
        }
        tighten(up ? new Literal(best, true, middle.add(BigInteger.ONE)) : new Literal(best, false, middle), null);
        return false;
    }

    /**
     * A repeated implication on the same bound, at the same level, gives
     * a concrete interval of the trail to inspect. Until that happens
     * ordinary propagation has no extra portfolio or model scan to pay for.
     */
    private void observeCycle(LinearReason reason, List<Integer> history) {
        if (cycling != null || history.isEmpty() || reason.rowId >= originalRows) return;
        int previous = history.get(history.size() - 1);
        var old = trail.get(previous);
        if (old.level != level || old.linear == null || old.linear.rowId != reason.rowId) return;
        repeatDecision = decisions;
        repeatConflict = conflicts;
        if (!budget.algorithmEnabled("count_lcg_cycle") || !budget.tryReserveSpare(768)) return;
        cycling = new CountCycleElimination(budget);
        cycleFirst = previous;
        cycleNext = cycleStart = trail.size() - 1;
        if (peers == null) {
            peers = new AnytimeQueue(budget);
            treeTicket = peers.add(this, "count_lcg_tree");
        }
        cycleTicket = peers.add(cycling, "count_lcg_cycle");
    }

    private void advanceCycle() {
        if (cycleNext > cycleFirst) {
            charge();
            var change = trail.get(cycleNext--);
            if (change.linear == null || change.linear.rowId >= originalRows ||
                    cycling.add(change.literal.variable, change.linear.rowId, change.linear.row)) return;
            dropCycle();
            return;
        }
        boolean done = cycling.step();
        var cut = cycling.proposal();
        if (cut != null && !cycleRows.contains(cut.row()) && materialPropagationJump(cut.row()) && admitCycleCut(cut)) {
            dropCycle();
            return;
        }
        if (!done) return;
        // A failed proposal is not evidence of a conflict. Keep every
        // propagation and offer a normal binary split at the repeating
        // finite coordinate, with its original decision and conflict rules.
        if (!cycling.declined() && repeatDecision == decisions && repeatConflict == conflicts) {
            var changed = trail.get(cycleStart).literal;
            splitVariable = changed.variable;
            splitUp = changed.minimum;
        }
        dropCycle();
    }

    private void resetPeers() {
        treeTicket = null;
        if (peers != null) peers.finish();
        peers = null;
    }

    private void dropCycle() {
        if (cycling == null) return;
        cycleTicket.finish();
        cycleTicket = null;
        cycling.close();
        cycling = null;
        budget.release(768);
        if (differences == null) resetPeers();
    }

    // The combination is unconditional. Current endpoints decide only
    // whether it would give new information to this propagation queue.
    private boolean materialPropagationJump(ExactLinearProgram.Constraint row) {
        BigInteger minimum = BigInteger.ZERO; int infinite = 0;
        for (var term : row.terms().entrySet()) {
            charge(); BigInteger endpoint = term.getValue().signum() > 0 ? low[term.getKey()] : high[term.getKey()];
            if (endpoint == null) infinite++;
            else { integerCost(endpoint, term.getValue()); minimum = minimum.add(endpoint.multiply(term.getValue())); }
        }
        if (infinite == 0 && minimum.compareTo(row.upper()) > 0) return true;
        for (var term : row.terms().entrySet()) {
            charge(); int id = term.getKey(); BigInteger coefficient = term.getValue();
            BigInteger endpoint = coefficient.signum() > 0 ? low[id] : high[id];
            if (infinite > (endpoint == null ? 1 : 0)) continue;
            BigInteger other = endpoint == null ? minimum : minimum.subtract(endpoint.multiply(coefficient));
            if (coefficient.signum() < 0) {
                BigInteger next = IntegerBounds.floor(row.upper().subtract(other), coefficient.negate()).negate();
                if (next.compareTo(low[id]) > 0) return true;
            } else {
                BigInteger next = IntegerBounds.floor(row.upper().subtract(other), coefficient);
                if (high[id] == null || next.compareTo(high[id]) < 0) return true;
            }
        }
        return false;
    }

    // Pricing is a direction of traversal. A decision made to break
    // a propagating cycle must observe the same outstanding priorities as
    // a decision after a fixed point. Neither is an optimality proof.
    private boolean splitPriority() {
        // A monotone cursor makes the initial pass linear even when every
        // unbounded credit can be omitted. Never push a positive lower
        // bound upwards one unit at a time.
        while (zeroCursor < zeroEnd) {
            charge();
            int id = zeroCursor++;
            if (low[id].signum() != 0 || high[id] != null && high[id].signum() == 0) continue;
            level++;
            decisions++;
            tighten(new Literal(id, false, BigInteger.ZERO), null);
            return true;
        }
        for (int i = lowFirstStart; i < lowFirstColumns; i++) {
            charge();
            if (high[i] == null || low[i].equals(high[i])) continue;
            level++;
            decisions++;
            tighten(new Literal(i, false, low[i].add(high[i]).shiftRight(1)), null);
            return true;
        }
        return false;
    }

    private boolean splitLongPropagation() {
        if (splitVariable < 0) return false;
        int best = splitVariable;
        splitVariable = -1;
        if (repeatDecision != decisions || repeatConflict != conflicts) return false;
        if (level > 0 && !cycleRestart) {
            for (int id : zeroPreferences) {
                charge();
                if (high[id] != null || low[id].equals(levelZeroLow[id])) continue;
                cycleRestart = true;
                backtrack(0, Resume.CYCLE);
                restarts++;
                budget.note("count_flow_restart", "rising_conversion=" + id);
                return true;
            }
        }
        if (high[best] == null || high[best].equals(low[best])) return false;
        observeDecision(false);
        if (splitPriority()) return true;
        BigInteger middle = low[best].add(high[best].subtract(low[best]).shiftRight(1));
        level++; decisions++;
        tighten(splitUp ? new Literal(best, true, middle.add(BigInteger.ONE)) : new Literal(best, false, middle), null);
        budget.note("count_propagation_split", "variable=" + best + "; pending_rows=" + queue.size());
        return true;
    }

    private void rememberRow(ExactLinearProgram.Constraint row) {
        if (relaxationKnown == null) return;
        Integer hash = row.hashCode();
        relaxationKnown.put(hash, new Known(row, relaxationKnown.get(hash)));
    }

    private boolean known(ExactLinearProgram.Constraint row) {
        // Before indexing, a peer may already have a certified cut to send.
        if (relaxationKnown == null || indexed < originalRows) return rows.contains(row);
        for (Known entry = relaxationKnown.get(row.hashCode()); entry != null; entry = entry.next())
            if (entry.row().equals(row)) return true;
        return false;
    }

    private boolean admitCycleCut(CountLpLearning.Cut cut) {
        var row = cut.row();
        boolean wrap = cycleRows.isEmpty() && importedRows.isEmpty() && !learnedRelaxation;
        int capacity = nextRowCapacity();
        long bytes = 2048L + 1024L * row.terms().size() + (wrap ? 128L : 0) +
                8L * (capacity - rowActivity.length);
        bytes += extraMagnitudeBytes(row.upper()) + extraMagnitudeBytes(cut.divisor());
        for (var coefficient : row.terms().values()) { charge(); bytes += extraMagnitudeBytes(coefficient); }
        for (var multiplier : cut.parents().values()) { charge(); bytes += 128L + (multiplier.bitLength() + 7L) / 8; }
        if (!budget.tryReserveSpare(bytes)) return false;
        memory += bytes;
        if (wrap) rows = new CountBranchRows.Relaxation(rows);
        if (capacity != rowActivity.length) rowActivity = Arrays.copyOf(rowActivity, capacity);
        int id = rows.size();
        rows.add(row);
        cycleRows.add(row);
        rememberRow(row);
        if (rowPool != null) rowPool.added(id, decisions);
        for (var term : row.terms().entrySet()) {
            charge();
            incident.add(id, term);
        }
        if (retainProof) derivedRows.add(new CountProof.Combination(cut.parents(), cut.divisor(), CountProof.row(row)));
        if (shareRows) sharedRows.add(cut);
        enqueue(id);
        return true;
    }

    // A proposal can suggest which half of a domain to try first. It
    // cannot alter either bound or supply a conflict explanation.
    void guide(double[] estimate) {
        if (complete || estimate.length != low.length) return;
        if (finiteHintSession != null) finiteHintSession.close();
        releaseHint();
        finiteHint = estimate;
        finiteHintTried = true;
    }

    private int nextRowCapacity() {
        // Grow the activity vector only for an actual new row. The caller
        // reserves the extra references together with the row and its proof.
        return rows.size() < rowActivity.length ? rowActivity.length :
                Math.toIntExact(Math.min(Integer.MAX_VALUE - 8L, rows.size() + Math.max(1L, rows.size() / 2L)));
    }

    private boolean finiteHint() {
        if (finiteHintTried || learnedRelaxation || lockBranching || low.length < 2) return true;
        if (hintResult != null) return deliverHint();
        if (finiteHintSession == null) {
            // Boolean propagation remains independent of any concurrent learned LP.
            while (hintColumn < low.length) {
                if (budget.yieldRequested()) return false;
                charge();
                int i = hintColumn++;
                if (high[i] == null) return finiteHintTried = true;
                integerHint |= !IntegerBounds.binary(low[i], high[i]);
            }
            if (!integerHint) return finiteHintTried = true;
            if (budget.yieldRequested()) return false;
            finiteHintSession = new CountLpHint.Session();
        }
        long before = budget.threadSearchTicks(), mark = nestedMark();
        try {
            hintResult = finiteHintSession.pending() ? finiteHintSession.resume() :
                    finiteHintSession.startFrozen(prefix(rows), low, high, budget);
            // Projection and lifting may pause on the same decision. A pending
            // numerical pass can continue alongside later integer decisions.
            if (finiteHintSession.transferring()) return false;
            budget.note("finite_hint", "n=" + low.length + "; rows=" + rows.size() + "; point=" +
                    (hintResult != null) + "; work=" + budget.searchSince(before));
            if (hintResult == null) {
                finiteHintTried = !finiteHintSession.pending();
                return true;
            }
            return deliverHint();
        } finally {
            finishNested(mark);
        }
    }

    private boolean deliverHint() {
        if (hintRounding == null) {
            long bytes = 64L + 88L * low.length;
            if (hintWorkspace != 0 || budget.tryReserve(bytes)) {
                hintWorkspace = bytes;
                hintRounding = new Rounding(hintResult.point, null);
            }
        }
        if (hintRounding != null && !hintRounding.step(true)) return false;
        if (counts != null) {
            memory += hintWorkspace;
            hintWorkspace = 0;
        } else {
            budget.release(hintWorkspace);
            hintWorkspace = 0;
            long bytes = 64L + 8L * low.length;
            if (budget.tryReserve(bytes)) {
                memory += bytes;
                finiteHint = hintResult.point;
            }
        }
        releaseHint();
        return finiteHintTried = true;
    }

    private void releaseHint() {
        if (hintResult != null) hintResult.close();
        hintResult = null;
        hintRounding = null;
        budget.release(hintWorkspace);
        hintWorkspace = 0;
    }

    private boolean newRelaxation() {
        return relaxationDecisions != decisions || relaxationConflicts != conflicts;
    }

    // The root owns the initial sample. Branching or a conflict
    // starts a new relaxation, even if its last pivot has to wait.
    boolean pendingRootRelaxation() {
        return relaxationDecisions == 0 && relaxationConflicts == 0 && pendingRelaxation();
    }

    boolean pendingRelaxation() {
        return learnedRelaxation && (integerRelaxation ? integerLpSession.pending() : lpSession.pending());
    }

    private CountLpLearning.Result resumeRelaxation() {
        return integerRelaxation ? integerLpSession.resume() : lpSession.resume();
    }

    private CountLpLearning.Result startRelaxation() {
        var source = rows.subList(0, originalRows);
        return integerRelaxation ? integerLpSession.solve(source, low, high, relaxationFocus, budget) :
                lpSession.solve(source, low, high, budget);
    }

    /** A numerical result can only propose an exact row combination or a checked integer point. */
    private boolean visitRelaxation(boolean resumed) {
        relaxationDecisions = decisions;
        relaxationConflicts = conflicts;
        long mark = nestedMark();
        try (var result = resumed ? resumeRelaxation() : startRelaxation()) {
            relaxationCalls++;
            if (result == null) {
                relaxationMisses++;
                // Finish the exact same cold numerical problem on the next
                // visit before branching changes its bounds. A pause is neither
                // numerical infeasibility nor an integer-search conclusion.
                awaitingRelaxation = pendingRelaxation();
                return awaitingRelaxation;
            }
            relaxationNumericalWork += result.numericalWork;
            relaxationPoint = result.point;
            relaxationPreference = null;
            if (result.numericalInfeasible && result.cut == null) relaxationMisses++;
            if (relaxationPoint != null && acceptRounding(relaxationPoint, result.integerPoint)) return true;
            if (result.cut != null && !known(result.cut.row())) {
                var cut = result.cut.row();
                long coefficientBytes = cut.terms().values().stream().mapToLong(value -> 32L + (value.bitLength() + 7L) / 8).sum();
                long bytes = 384L + 208L * cut.terms().size() + coefficientBytes + (cut.upper().bitLength() + 7L) / 8;
                if (retainProof) bytes += 256L + 192L * result.cut.parents().size() + 192L * cut.terms().size() + coefficientBytes +
                        result.cut.parents().values().stream().mapToLong(value -> 32L + (value.bitLength() + 7L) / 8).sum();
                int capacity = nextRowCapacity();
                bytes += 8L * (capacity - rowActivity.length);
                if (!budget.tryReserve(bytes)) return false;
                memory += bytes;
                if (capacity != rowActivity.length) rowActivity = Arrays.copyOf(rowActivity, capacity);
                int id = rows.size();
                rows.add(cut);
                relaxationPreference = cut;
                if (rowPool != null) rowPool.added(id, decisions);
                rememberRow(cut);
                relaxationCuts++;
                for (var term : cut.terms().entrySet()) {
                    charge();
                    incident.add(id, term);
                }
                if (retainProof) derivedRows.add(new CountProof.Combination(result.cut.parents(), result.cut.divisor(), CountProof.row(cut)));
                if (shareRows) {
                    long retained = 128L + 128L * result.cut.parents().size() +
                            result.cut.parents().values().stream().mapToLong(value -> 32L + (value.bitLength() + 7L) / 8).sum();
                    if (budget.tryReserveSpare(retained)) {
                        memory += retained;
                        sharedRows.add(result.cut);
                    }
                }
                enqueue(id);
                return true;
            }
            return false;
        } finally {
            // Calls back into charge() already update workTicks; use the total
            // actual delta once rather than charging those nested calls twice.
            finishNested(mark);
        }
    }

    // Both a numerical hint and a learned relaxation can return a completed
    // candidate. An old hint may span several visits: check current bounds
    // and every row and imported exclusion before publishing the result.
    private boolean acceptRounding(double[] point, BigInteger[] exact) {
        var rounding = new Rounding(point, exact);
        rounding.step(false);
        return counts != null;
    }

    private final class Rounding {
        private final double[] point;
        private final BigInteger[] exact, rounded = new BigInteger[low.length];
        private PointCheck check;
        private int next;

        Rounding(double[] point, BigInteger[] exact) {
            this.point = point;
            this.exact = exact;
        }

        boolean step(boolean sliced) {
            while (next < rounded.length) {
                if (sliced && budget.yieldRequested()) return false;
                charge();
                int i = next++;
                if (integerRelaxation) {
                    rounded[i] = exact != null && exact[i] != null ? exact[i] : low[i];
                } else {
                    if (!Double.isFinite(point[i])) return true;
                    long n = Math.round(point[i]);
                    rounded[i] = learnedRelaxation ? (n <= 0 ? BigInteger.ZERO : BigInteger.ONE) : BigInteger.valueOf(n);
                }
                BigInteger lo = learnedRelaxation ? rootLow[i] : low[i];
                BigInteger hi = learnedRelaxation ? rootHigh[i] : high[i];
                if (rounded[i].compareTo(lo) < 0 || hi != null && rounded[i].compareTo(hi) > 0) return true;
            }
            if (check == null || sliced && !check.current()) check = new PointCheck(rounded);
            if (!check.advance(sliced)) return false;
            if (!check.rejected) counts = rounded;
            return true;
        }
    }

    private RowActivity activity(int rowId) {
        RowActivity cached = rowActivity[rowId];
        if (cached != null && cached.valid) return cached;
        boolean first = cached == null;
        if (first) cached = new RowActivity();
        cached.minimum = BigInteger.ZERO;
        cached.infinities = cached.infiniteXor = 0;
        var row = rows.get(rowId);
        for (var term : row.terms().entrySet()) {
            charge();
            BigInteger a = term.getValue();
            if (a.signum() == 0) continue;
            int id = term.getKey();
            BigInteger endpoint = a.signum() > 0 ? low[id] : high[id];
            if (endpoint == null) {
                cached.infiniteXor ^= id;
                cached.infinities++;
            } else {
                integerCost(a, endpoint);
                cached.minimum = cached.minimum.add(a.multiply(endpoint));
            }
            // The original domain bounds every later domain, including after
            // a restart. Coefficients and root domains are immutable: reuse
            // this maximum when a sleeping row's current activity is rebuilt.
            if (first && rootHigh[id] == null) cached.maximumChange = null;
            else if (first && cached.maximumChange != null) {
                BigInteger width = rootHigh[id].subtract(rootLow[id]);
                integerCost(a, width);
                cached.maximumChange = cached.maximumChange.max(a.abs().multiply(width));
            }
            if (first && cached.finiteLong)
                cached.finiteLong = rootHigh[id] != null && a.abs().bitLength() <= 63 &&
                        rootLow[id].bitLength() <= 63 && rootHigh[id].bitLength() <= 63 &&
                        rootHigh[id].subtract(rootLow[id]).bitLength() <= 63;
        }
        if (learnedRelaxation && !integerRelaxation && rowId >= originalRows && cached.booleanOrder == null) {
            reserve(64L + 4L * row.terms().size());
            cached.booleanOrder = row.terms().keySet().stream().sorted((a, b) -> {
                charge();
                return row.terms().get(b).abs().compareTo(row.terms().get(a).abs());
            }).mapToInt(Integer::intValue).toArray();
        }
        if (cached.minimum.bitLength() <= 63) {
            cached.minimumLong = cached.minimum.longValue();
            cached.minimum = null;
        }
        cached.valid = true;
        rowActivity[rowId] = cached;
        return cached;
    }

    private void updateEndpoint(int variable, boolean minimum, BigInteger old, BigInteger next) {
        BigInteger delta = null;
        for (var occurrence : incident.side(boundKey(variable, minimum))) {
            int rowId = occurrence.row();
            charge();
            if (minimum && (rowId >>> 6) < usedWords) satisfied[rowId >>> 6] &= ~(1L << rowId);
            if (rowPool != null && !rowPool.active(rowId)) continue;
            RowActivity cached = rowActivity[rowId];
            if (cached != null && cached.valid) {
                BigInteger a = occurrence.coefficient();
                // The endpoint change is shared by every incident row. Build
                // it lazily, since sleeping or uninitialized rows need no sum.
                if (delta == null) delta = old == null ? next : next == null ? old.negate() : next.subtract(old);
                if (old == null || next == null) {
                    cached.infiniteXor ^= variable;
                    cached.infinities += next == null ? 1 : -1;
                }
                integerCost(a, delta);
                cached.add(a, delta);
                // Carry a newly finite ceiling back through a supply chain
                // before a feedback loop at the other end can send a new
                // lower bound through the same chain on every iteration.
                // At the root each endpoint can become finite only once.
                if (level == 0 && old == null && cached.infinities == 0 && !queued.get(rowId)) {
                    queued.set(rowId);
                    queue.addFirst(rowId);
                    continue;
                }
            }
            enqueue(rowId);
        }
    }

    CountLcg supportEqualities(CountEqualitySupport support) {
        if (retainProof || indexingStarted || equalitySupport != null) throw new IllegalStateException("Support requires a fresh private candidate search");
        equalitySupport = Objects.requireNonNull(support);
        return this;
    }

    boolean supporting() { return supportRow >= 0 || supportUpdate != null; }

    boolean expandEqualityDomains() {
        if (domainMasks == null) throw new IllegalStateException("Expansion requires private equality domains");
        long mark = nestedMark();
        try { return equalitySupport.expandDomains(this::enqueue); }
        finally {
            finishNested(mark);
        }
    }

    static long domainBytes(int variables) { return 512L + 512L * variables; }

    boolean supportDomains() {
        if (equalitySupport == null || initialized != 0 || indexingStarted || domainMasks != null)
            throw new IllegalStateException("Domains require a fresh private support search");
        // Include retained ArrayList capacity after undo as well as the
        // per-value reason pointers; popping a trail does not shrink its array.
        long bytes = domainBytes(low.length);
        if (!budget.tryReserve(bytes)) return false;
        memory += bytes;
        domainMasks = new int[low.length];
        domainFull = new int[low.length];
        holeReasons = new Hole[low.length][];
        holeTrail = new ArrayList<>();
        holePending = new BitSet(low.length);
        return true;
    }

    private void initializeDomain(int i) {
        charge();
        if (high[i] == null) return;
        BigInteger width = high[i].subtract(low[i]);
        if (width.signum() < 0 || width.compareTo(BigInteger.valueOf(15)) > 0) return;
        domainFull[i] = domainMasks[i] = (1 << (width.intValue() + 1)) - 1;
        holeReasons[i] = new Hole[16];
    }

    // Finish the dequeued row before any decision, trail change or domain
    // expansion. A worker handoff does not revisit arithmetic or the queue.
    private void propagateSupport() {
        if (supportUpdate == null) {
            long mark = nestedMark();
            try {
                if (!equalitySupport.propagate(supportRow, low, high, domainMasks)) return;
            } finally { finishNested(mark); }
            var result = equalitySupport.result();
            if (result != null) supportUpdate = new SupportUpdate(result);
        }
        if (supportUpdate != null) {
            if (budget.yieldRequested() || !supportUpdate.step()) return;
            supportUpdate = null;
        }
        if (supportRow >= 0 && rowPool != null) rowPool.observed(supportRow, trail.size() - supportTrail +
                (conflict == null ? 0 : low.length), work - supportStart, decisions);
        supportRow = -1;
    }

    // Read every antecedent against one frozen box. Interior deletions may
    // depend on other variables, even when both hull endpoints are unchanged.
    // No domain change can start until the entire explanation is available.
    private final class SupportUpdate {
        private final CountEqualitySupport.Result result;
        private final List<Literal> why = new ArrayList<>();
        private final long bytes;
        private Map<Integer, Literal> strongest;
        private Iterator<Literal> prior, output;
        private int variable, seen, slot = -1, endpoint, wake;
        private Hole deletion;
        private int remaining;

        SupportUpdate(CountEqualitySupport.Result result) {
            this.result = result;
            bytes = domainMasks == null ? 0 : 256L + 512L * low.length;
            if (bytes != 0) {
                reserve(bytes);
                strongest = new LinkedHashMap<>();
            }
        }

        boolean step() {
            do {
                if (variable < result.variables().length) explain(result.variables()[variable]);
                else if (strongest != null) {
                    if (output == null) output = strongest.values().iterator();
                    if (output.hasNext()) {
                        charge();
                        why.add(output.next());
                    } else {
                        output = null;
                        strongest = null;
                        memory -= bytes;
                        budget.release(bytes);
                    }
                } else if (result.empty()) {
                    conflict = why;
                    return true;
                } else {
                    int k = endpoint / 2;
                    int i = result.variables()[k];
                    if (endpoint % 2 == 0 && result.supports() != null && !holes(i, k)) continue;
                    boolean minimum = endpoint % 2 == 0;
                    tighten(new Literal(i, minimum, minimum ? result.lower()[k] : result.upper()[k]), why);
                    if (conflict != null || ++endpoint == 2 * result.variables().length) return true;
                }
            } while (budget.continueTurn());
            return false;
        }

        private void explain(int i) {
            if (strongest == null) {
                charge();
                why.add(new Literal(i, true, low[i]));
                why.add(new Literal(i, false, high[i]));
                variable++;
            } else if (slot == -1) {
                merge(new Literal(i, true, low[i]));
                merge(new Literal(i, false, high[i]));
                seen = slot = 0;
            } else if (prior != null && prior.hasNext()) {
                merge(prior.next());
            } else if (slot < holeReasons[i].length) {
                charge();
                Hole hole = holeReasons[i][slot++];
                if (hole == null || (seen & hole.removed) != 0) return;
                seen |= hole.removed;
                prior = hole.reason.iterator();
            } else {
                prior = null;
                slot = -1;
                variable++;
            }
        }

        private void merge(Literal literal) {
            charge();
            if (rootTrue(literal)) return;
            int key = boundKey(literal.variable, literal.minimum);
            Literal old = strongest.get(key);
            if (old == null || (literal.minimum ? literal.value.compareTo(old.value) > 0 : literal.value.compareTo(old.value) < 0))
                strongest.put(key, literal);
        }

        // A supported hull is already explained on the bound trail. Only
        // interior holes need extra reasons and wakeups in both directions.
        private boolean holes(int i, int k) {
            if (deletion == null) {
                int first = result.lower()[k].subtract(rootLow[i]).intValueExact();
                int last = result.upper()[k].subtract(rootLow[i]).intValueExact();
                int hull = ((1 << (last - first + 1)) - 1) << first;
                remaining = domainMasks[i] & hull & ~result.supports()[k];
                if (remaining == 0) return true;
                long size = 192L + 256L * why.size();
                reserve(size);
                deletion = new Hole(i, remaining, level, List.copyOf(why), size);
                holeTrail.add(deletion);
                wake = 0;
            }
            if (remaining != 0) {
                charge();
                holeReasons[i][Integer.numberOfTrailingZeros(remaining)] = deletion;
                remaining &= remaining - 1;
                if (remaining == 0) {
                    domainMasks[i] &= ~deletion.removed;
                    holesRemoved += Integer.bitCount(deletion.removed);
                    holePending.set(i);
                }
                return false;
            }
            int row = incident.row(i, wake++);
            if (row >= 0) {
                charge();
                enqueue(row);
                return false;
            }
            deletion = null;
            return true;
        }
    }

    private void wakeHoles(int variable) {
        holePending.set(variable);
        // Interior changes affect BOTH signs of paired equations even when
        // neither endpoint moves. Cached interval row activities remain valid.
        for (int key = 2 * variable; key < 2 * variable + 2; key++)
            for (var edge : incident.side(key)) { charge(); enqueue(edge.row()); }
    }

    private int currentMask(int variable) {
        charge();
        int first = low[variable].subtract(rootLow[variable]).intValueExact();
        int last = high[variable].subtract(rootLow[variable]).intValueExact();
        return domainMasks[variable] & (((1 << (last - first + 1)) - 1) << first);
    }

    private void trimHoles(int variable) {
        if (domainMasks[variable] == domainFull[variable]) return;
        int remaining = currentMask(variable);
        int first = Integer.numberOfTrailingZeros(remaining), last = 31 - Integer.numberOfLeadingZeros(remaining);
        BigInteger minimum = rootLow[variable].add(BigInteger.valueOf(first));
        BigInteger maximum = rootLow[variable].add(BigInteger.valueOf(last));
        if (remaining != 0 && minimum.equals(low[variable]) && maximum.equals(high[variable])) return;
        supportUpdate = new SupportUpdate(new CountEqualitySupport.Result(new int[] {variable},
                new BigInteger[] {minimum}, new BigInteger[] {maximum}, remaining == 0, null));
        if (!budget.yieldRequested()) propagateSupport();
    }

    private static boolean covers(BigInteger room, BigInteger coefficient, BigInteger lo, BigInteger hi) {
        if (lo.equals(hi)) return true;
        if (lo.bitLength() <= 63 && hi.bitLength() <= 63) {
            // The distance fits *unsigned* long, including MIN..MAX.
            // width <= 2^bits and |a| <= 2^bitLength(a), even for a < 0.
            long width = hi.longValue() - lo.longValue();
            int bits = Long.SIZE - Long.numberOfLeadingZeros(width - 1);
            if (room.bitLength() - bits > coefficient.bitLength()) return true;
        }
        return room.compareTo(coefficient.abs().multiply(hi.subtract(lo))) >= 0;
    }

    private void propagate(int rowId) {
        var row = rows.get(rowId);
        RowActivity cached = activity(rowId);
        BigInteger sum = cached.minimum();
        int infinities = cached.infinities, infinite = cached.infiniteXor;
        if (infinities == 0 && sum.compareTo(row.upper()) > 0) {
            if (integerRelaxation && rowId < originalRows) relaxationFocus = rowId;
            conflict = antecedents(row, -1, sum.subtract(row.upper()).subtract(BigInteger.ONE), trail.size());
            return;
        }
        if (infinities > 1) return;
        BigInteger residual = row.upper().subtract(sum);
        // No variable can cross its opposite domain endpoint while the row
        // has at least this much slack. In particular, wide sparse rows need
        // not scan all their terms after every unrelated integer split.
        if (infinities == 0 && cached.maximumChange != null &&
                residual.compareTo(cached.maximumChange) >= 0)
            return;
        if (infinities == 0 && cached.booleanOrder != null) {
            BigInteger maximumChange = BigInteger.ZERO;
            for (int id : cached.booleanOrder) {
                charge();
                if (!low[id].equals(high[id])) {
                    maximumChange = row.terms().get(id).abs();
                    break;
                }
            }
            // Every unfixed domain in this mode is [0,1]. Re-read it after
            // backtracking: a bound can tighten only if its exact one-step
            // contribution exceeds the row's remaining slack.
            if (residual.compareTo(maximumChange) >= 0) return;
        }
        // Propagate using a frozen set of bounds; new implications are placed
        // on the queue, so none of their explanations can refer to themselves.
        int prefix = trail.size();
        long available = infinities == 0 && residual.bitLength() <= 63 ? residual.longValue() : -1;
        List<Literal> candidates = null;
        List<LinearReason> explanations = null;
        // The row has stable iteration and constant-time lookup. Reuse
        // its boxed keys instead of wrapping each immutable map entry.
        for (Integer column : row.terms().keySet()) {
            charge();
            int id = column;
            if (low[id].equals(high[id])) continue;
            BigInteger a = row.terms().get(column);
            if (a.signum() == 0 || infinities == 1 && id != infinite) continue;
            BigInteger first = low[id], last = high[id], value, slack;
            // A variable may have had no upper bound at the root. Recheck
            // these endpoints on every visit, including after backtracking.
            if (available >= 0 && (cached.finiteLong || cached.maximumChange == null &&
                    a.bitLength() <= 63 && a.longValue() != Long.MIN_VALUE &&
                    first.bitLength() <= 63 && (last == null || last.bitLength() <= 63))) {
                long magnitude = Math.abs(a.longValue()), distance = available / magnitude;
                // Both endpoints fit but their difference can need 64 unsigned
                // bits. A strict tightening stays inside the current box.
                if (last != null && Long.compareUnsigned(distance, last.longValue() - first.longValue()) >= 0)
                    continue;
                if (last == null) {
                    // For a finite activity this sign must be positive.
                    value = first.add(BigInteger.valueOf(distance));
                } else {
                    value = BigInteger.valueOf(a.signum() > 0 ? first.longValue() + distance :
                            last.longValue() - distance);
                }
                // a * (floor(r/a) + 1) - r - 1 = a - 1 - (r mod a).
                slack = BigInteger.valueOf(magnitude - 1 - available % magnitude);
            } else {
                if (infinities == 0 && last != null && covers(residual, a, first, last)) continue;
                BigInteger magnitude = a.abs();
                BigInteger distance = IntegerBounds.floor(residual, magnitude);
                value = a.signum() > 0 ? first.add(distance) : last == null ? distance.negate() : last.subtract(distance);
                if (infinities != 0 && value.compareTo(first) <= 0) continue;
                slack = magnitude.multiply(distance.add(BigInteger.ONE)).subtract(residual).subtract(BigInteger.ONE);
            }
            if (candidates == null) {
                candidates = new ArrayList<>();
                explanations = new ArrayList<>();
            }
            candidates.add(new Literal(id, a.signum() < 0, value));
            explanations.add(new LinearReason(row, id, slack, prefix, rowId));
        }
        if (candidates != null)
            for (int i = 0; i < candidates.size() && conflict == null; i++)
                tighten(candidates.get(i), null, explanations.get(i));
    }

    private List<Literal> antecedents(ExactLinearProgram.Constraint row, int except, BigInteger slack, int prefix) {
        var result = new ArrayList<Literal>();
        for (Integer column : row.terms().keySet()) {
            charge();
            int id = column;
            if (id == except) continue;
            BigInteger a = row.terms().get(column);
            if (a.signum() == 0) continue;
            boolean minimum = a.signum() > 0;
            var bound = endpoint(id, minimum, prefix);
            BigInteger value = bound == null ? (minimum ? rootLow[id] : rootHigh[id]) : bound.value;
            if (value == null) throw new IllegalStateException("Infinite implication endpoint");
            BigInteger root = minimum ? levelZeroLow[id] : levelZeroHigh[id];
            if (root != null && (minimum ? root.compareTo(value) >= 0 : root.compareTo(value) <= 0)) continue;
            if (slack.signum() > 0) {
                // A change smaller than one coefficient cannot weaken this
                // literal. Reaching the root retires it without allocating it.
                BigInteger magnitude = a.abs();
                if (slack.compareTo(magnitude) >= 0) {
                    BigInteger distance = CheckedAmounts.quotient(slack, magnitude);
                    BigInteger gap = root == null ? null : minimum ? value.subtract(root) : root.subtract(value);
                    if (gap != null) distance = distance.min(gap);
                    integerCost(distance, magnitude);
                    slack = slack.subtract(distance.multiply(magnitude));
                    relaxedReasons++;
                    if (distance.equals(gap)) continue;
                    value = minimum ? value.subtract(distance) : value.add(distance);
                }
            }
            // Trail entries never change. A relaxed bound needs its own
            // literal, otherwise retain the exact frozen endpoint.
            result.add(bound != null && bound.value == value ? bound : new Literal(id, minimum, value));
        }
        return result;
    }

    private Literal endpoint(int variable, boolean minimum, int prefix) {
        // A row's implications all use the same frozen trail prefix. Reading
        // live bounds during conflict analysis could introduce a later bound,
        // including the very implication whose reason is being explained.
        List<Integer> indices = boundTrail.get(boundKey(variable, minimum));
        int size = indices.size();
        if (size == 0) return null;
        if (indices.get(size - 1) < prefix) return trail.get(indices.get(size - 1)).literal;
        int left = 0, right = size;
        while (left < right) {
            charge();
            int middle = (left + right) >>> 1;
            if (indices.get(middle) < prefix) left = middle + 1;
            else right = middle;
        }
        return left == 0 ? null : trail.get(indices.get(left - 1)).literal;
    }

    private List<Literal> explain(LinearReason linear) {
        explainedReasons++;
        return antecedents(linear.row, linear.except, linear.slack, linear.prefix);
    }

    private List<Literal> reason(Change change) {
        if (change.reason == null && change.linear != null) {
            List<Literal> reason = explain(change.linear);
            long bytes = 96L * reason.size();
            reserve(bytes);
            change.bytes += bytes;
            change.reason = List.copyOf(reason);
        }
        return change.reason;
    }

    private void propagate(Nogood clause) {
        // A forbidden conjunction is inactive while two terms are not true.
        // Test its existing watches first; unrelated bounds never enqueue it.
        int first = -1, second = -1;
        if (clause.first.term >= 0) {
            charge();
            if (truth(clause.terms.get(clause.first.term)) != 1) first = clause.first.term;
        }
        if (clause.second.term >= 0) {
            charge();
            if (truth(clause.terms.get(clause.second.term)) != 1) {
                if (first < 0) first = clause.second.term;
                else second = clause.second.term;
            }
        }
        if (second >= 0) return;
        for (int i = 0; i < clause.terms.size() && second < 0; i++) {
            if (i == clause.first.term || i == clause.second.term) continue;
            charge();
            if (truth(clause.terms.get(i)) != 1) {
                if (first < 0) first = i;
                else second = i;
            }
        }
        // With fewer than two non-true terms, retain a true anchor as the
        // second watch. Undo events also wake watches: general integer bounds
        // can change a false term into an unknown one on backtrack.
        watch(clause.first, first >= 0 ? first : clause.terms.isEmpty() ? -1 : 0);
        watch(clause.second, second >= 0 ? second : clause.terms.size() < 2 ? -1 : first <= 0 ? 1 : 0);
        if (second >= 0) return;
        clause.used = conflicts;
        if (first < 0) {
            conflict = clause.terms;
            return;
        }
        Literal remaining = clause.terms.get(first);
        if (truth(remaining) == 0) return;
        var why = new ArrayList<>(clause.terms);
        why.remove(first);
        tighten(remaining.opposite(), why);
    }

    private void watch(Watch watch, int term) {
        if (watch.term == term) return;
        charge();
        if (watch.term >= 0) {
            int variable = watch.clause.terms.get(watch.term).variable;
            if (watch.previous == null) watches[variable] = watch.next;
            else watch.previous.next = watch.next;
            if (watch.next != null) watch.next.previous = watch.previous;
        }
        watch.term = term;
        watch.previous = watch.next = null;
        if (term >= 0) {
            int variable = watch.clause.terms.get(term).variable;
            watch.next = watches[variable];
            if (watch.next != null) watch.next.previous = watch;
            watches[variable] = watch;
        }
    }

    private void changed(int variable) {
        // Tightening or undoing any side invalidates the unchanged-box shortcut.
        // A pending numerical snapshot can then be reused only via solve().
        awaitingRelaxation = false;
        for (Watch watch = watches[variable]; watch != null; watch = watch.next) {
            charge();
            schedule(watch.clause);
        }
    }

    private void schedule(Nogood clause) {
        if (clause.pending) return;
        clause.pending = true;
        clause.pendingPrevious = lastPendingClause;
        if (lastPendingClause == null) pendingClause = clause;
        else lastPendingClause.pendingNext = clause;
        lastPendingClause = clause;
    }

    private void unschedule(Nogood clause) {
        if (!clause.pending) return;
        if (clause.pendingPrevious == null) pendingClause = clause.pendingNext;
        else clause.pendingPrevious.pendingNext = clause.pendingNext;
        if (clause.pendingNext == null) lastPendingClause = clause.pendingPrevious;
        else clause.pendingNext.pendingPrevious = clause.pendingPrevious;
        clause.pending = false;
        clause.pendingPrevious = clause.pendingNext = null;
    }

    private void addClause(List<Literal> terms, int lbd) {
        Nogood clause = new Nogood(List.copyOf(terms), lbd, conflicts);
        clauses.add(clause);
        schedule(clause);
    }

    private void tighten(Literal literal, List<Literal> reason) {
        tighten(literal, reason, null);
    }

    // The base trail estimate covers a machine-sized integer. Growing bounds
    // and their lazy explanations keep the extra magnitude words live too.
    private static long extraMagnitudeBytes(BigInteger value) {
        return 8L * (Math.max(0, value.bitLength() - 1) / 64);
    }

    private void tighten(Literal literal, List<Literal> reason, LinearReason linear) {
        charge();
        if (truth(literal) == 1) return;
        if (truth(literal) == 0) {
            if (linear != null) reason = explain(linear);
            if (reason == null) throw new IllegalStateException("Contradictory integer split");
            var why = new ArrayList<>(reason);
            why.add(literal.opposite());
            conflict = why;
            return;
        }
        long bytes = 192L + extraMagnitudeBytes(literal.value) + 96L * (reason == null ? 0 : reason.size())
                + (linear == null ? 0 : 128L + extraMagnitudeBytes(linear.slack));
        reserve(bytes);
        BigInteger old = literal.minimum ? low[literal.variable] : high[literal.variable];
        trail.add(new Change(literal, old, level, reason == null ? null : List.copyOf(reason), linear, bytes));
        var history = boundTrail.get(boundKey(literal.variable, literal.minimum));
        if (linear != null) {
            lazyReasons++;
            observeCycle(linear, history);
            if (rowPool != null) rowPool.pin(linear.rowId);
        }
        history.add(trail.size() - 1);
        if (level == 0) {
            rootVersion++;
            BigInteger beforeLow = levelZeroLow[literal.variable], beforeHigh = levelZeroHigh[literal.variable];
            if (literal.minimum) levelZeroLow[literal.variable] = literal.value;
            else levelZeroHigh[literal.variable] = literal.value;
            BigInteger afterLow = levelZeroLow[literal.variable], afterHigh = levelZeroHigh[literal.variable];
            // Count multiplicative domain shrinkage, not every +1 in a huge
            // feedback domain. Otherwise a stalled propagation loop looks
            // permanently productive to the portfolio scheduler.
            if (beforeHigh != null) rootProgress += Math.max(0,
                    beforeHigh.subtract(beforeLow).bitLength() - afterHigh.subtract(afterLow).bitLength());
            else if (afterHigh != null) rootProgress++;
            else rootProgress += Math.max(0, afterLow.abs().bitLength() - beforeLow.abs().bitLength());
        }
        if (literal.minimum) low[literal.variable] = literal.value;
        else high[literal.variable] = literal.value;
        // Only the endpoint contributing to a row's minimum can strengthen
        // propagation. Waking both directions used to rescan unrelated rows.
        updateEndpoint(literal.variable, literal.minimum, old, literal.value);
        changed(literal.variable);
        if (domainMasks != null && domainMasks[literal.variable] != domainFull[literal.variable])
            holePending.set(literal.variable);
    }

    private Resolution resolution;

    // The trail remains frozen until commit. New imported rows and clauses are
    // queued normally, and never become reasons for an earlier trail entry.
    private final class Resolution {
        final ConflictFrontier frontier = new ConflictFrontier();
        final long bytes;
        int highest;
        List<ExplainedLiteral> entries;
        int next;

        Resolution(long bytes) {
            this.bytes = bytes;
            conflicts++;
            frontier.addAll(conflict);
        }

        boolean ready() {
            if (entries == null) {
                highest = frontier.highestLevel();
                if (highest == 0 || frontier.asserting()) {
                    if (highest == 0 || !minimizationEnabled || frontier.terms.size() < 3) return true;
                    entries = new ArrayList<>(frontier.terms.values());
                    next = entries.size();
                } else {
                    Change change = trail.get(frontier.removeLatest());
                    List<Literal> reason = reason(change);
                    if (reason == null) throw new IllegalStateException("Integer conflict has multiple unresolved decisions");
                    frontier.addAll(reason);
                    return false;
                }
            }
            long started = work;
            minimize(frontier, entries.get(--next), highest);
            minimizationWork += work - started;
            return next == 0;
        }
    }

    private void analyze() {
        if (resolution == null) {
            // Two bound directions per variable, heap, explanations and the
            // optional ordered copy of references for the minimization pass.
            long bytes = 256L + 384L * low.length;
            reserve(bytes);
            resolution = new Resolution(bytes);
        }
        if (!resolution.ready()) return;
        var resolved = resolution;
        resolution = null;
        try {
            if (resolved.highest == 0) {
                infeasible = true;
                finish("proven_infeasible");
            } else commit(resolved.frontier, resolved.highest);
        } finally {
            memory -= resolved.bytes;
            budget.release(resolved.bytes);
        }
    }

    private void commit(ConflictFrontier frontier, int highest) {
        int back = 0;
        BitSet levels = new BitSet();
        for (ExplainedLiteral explained : frontier.terms.values()) {
            charge();
            Literal literal = explained.literal;
            int at = trail.get(explained.source).level;
            levels.set(at);
            if (at != highest) back = Math.max(back, at);
            activity[literal.variable] += increment;
        }
        List<Literal> literals = frontier.literals();
        // A peer copy is optional. Reserve the active clause first.
        reserve(320L + 96L * literals.size());
        remember(literals);
        addClause(literals, levels.cardinality());
        learnedProgress++;
        if (back + 1 < level) jumps++;
        backtrack(back, Resume.LEARNED);
    }

    private void finishConflict() {
        conflict = null;
        increment /= 0.95;
        if (increment > 1e80) {
            for (int i = 0; i < activity.length; i++) activity[i] *= 1e-80;
            increment *= 1e-80;
        }
        if (clauses.size() > 512 && conflicts % 64 == 0) {
            // Reasons are immutable antecedent lists, not pointers into this pool.
            var discard = clauses.stream().filter(c -> c.lbd > 2).sorted(Comparator.comparingLong(c -> c.used)).limit(clauses.size() / 4).toList();
            for (Nogood clause : discard) {
                clauses.remove(clause);
                watch(clause.first, -1);
                watch(clause.second, -1);
                unschedule(clause);
                long bytes = 320L + 96L * clause.terms.size();
                memory -= bytes;
                budget.release(bytes);
            }
        }
    }

    /**
     * Remove a bound only if the remaining conjunction directly implies it
     * through its frozen reason. Unlike Boolean variable marks, a retained bound
     * must entail the exact requested direction AND strength. Only a finished
     * walk can remove a literal; decisions, cutoffs and memory refusals keep it.
     */
    private void minimize(ConflictFrontier frontier, ExplainedLiteral candidate, int highest) {
        charge();
        var source = trail.get(candidate.source);
        if (source.level == highest) return;
        var reason = minimizationReason(source);
        if (reason == null) return;
        for (int index = reason.size() - 1; index >= 0; index--) {
            charge();
            Literal required = reason.get(index);
            if (rootTrue(required)) continue;
            ExplainedLiteral retained = frontier.terms.get(boundKey(required.variable, required.minimum));
            if (retained == null || retained == candidate || (required.minimum ?
                    retained.literal.value.compareTo(required.value) < 0 :
                    retained.literal.value.compareTo(required.value) > 0)) return;
        }
        // Later candidates see the reduced conjunction and therefore cannot
        // depend on this bound, including after a worker migration.
        frontier.terms.remove(boundKey(candidate.literal.variable, candidate.literal.minimum));
        minimized++;
    }

    /** Optional explanation allocation must not terminate an otherwise viable search. */
    private List<Literal> minimizationReason(Change change) {
        if (change.reason != null || change.linear == null) return change.reason;
        var linear = change.linear;
        int size = linear.row.terms().size();
        long bytes = 96L * size;
        if (!budget.tryReserveSpare(bytes)) return null;
        try {
            explainedReasons++;
            var result = antecedents(linear.row, linear.except, linear.slack, linear.prefix);
            change.reason = List.copyOf(result);
            long retained = 96L * result.size();
            change.bytes += retained;
            memory += retained;
            bytes -= retained;
            return change.reason;
        } finally {
            budget.release(bytes);
        }
    }

    private int source(Literal literal) {
        // Bounds tighten monotonically along each live trail. Find the first
        // implication that entailed even a relaxed literal, not the latest one
        // (which could create a circular explanation).
        List<Integer> indices = boundTrail.get(boundKey(literal.variable, literal.minimum));
        int left = 0, right = indices.size();
        while (left < right) {
            charge();
            int middle = (left + right) >>> 1;
            Literal candidate = trail.get(indices.get(middle)).literal;
            boolean implies = literal.minimum ? candidate.value.compareTo(literal.value) >= 0 : candidate.value.compareTo(literal.value) <= 0;
            if (implies) right = middle;
            else left = middle + 1;
        }
        if (left < indices.size()) return indices.get(left);
        throw new IllegalStateException("Lost integer implication antecedent");
    }

    private enum Resume { RESTART, CYCLE, LEARNED }
    private int undoTo = -1;
    private Resume resume;

    private void backtrack(int to, Resume next) {
        activityCeiling = Double.POSITIVE_INFINITY;
        undoTo = to;
        resume = next;
        if (cycling != null && trail.get(cycleStart).level > to) dropCycle();
        splitVariable = -1;
        resumeUndo();
    }

    private void resumeUndo() {
        int to = undoTo;
        while (usedWords > 0) {
            charge();
            satisfied[--usedWords] = 0;
            if (budget.yieldRequested()) return;
        }
        while (!trail.isEmpty() && trail.get(trail.size() - 1).level > to) {
            charge();
            Change change = trail.remove(trail.size() - 1);
            fixedPrefix = Math.min(fixedPrefix, change.literal.variable);
            if (rowPool != null && change.linear != null) rowPool.unpin(change.linear.rowId);
            if (savedValues != null && low[change.literal.variable].equals(high[change.literal.variable])) savedValues[change.literal.variable] = low[change.literal.variable];
            var indices = boundTrail.get(boundKey(change.literal.variable, change.literal.minimum));
            indices.remove(indices.size() - 1);
            if (change.literal.minimum) low[change.literal.variable] = change.old;
            else high[change.literal.variable] = change.old;
            updateEndpoint(change.literal.variable, change.literal.minimum, change.literal.value, change.old);
            changed(change.literal.variable);
            if (domainMasks != null && domainMasks[change.literal.variable] != domainFull[change.literal.variable])
                holePending.set(change.literal.variable);
            memory -= change.bytes;
            budget.release(change.bytes);
            if (budget.yieldRequested()) return;
        }
        if (holeTrail != null) while (!holeTrail.isEmpty() && holeTrail.get(holeTrail.size() - 1).level > to) {
            charge();
            Hole hole = holeTrail.remove(holeTrail.size() - 1);
            domainMasks[hole.variable] |= hole.removed;
            for (int bits = hole.removed; bits != 0; bits &= bits - 1) {
                charge();
                holeReasons[hole.variable][Integer.numberOfTrailingZeros(bits)] = null;
            }
            holesRestored += Integer.bitCount(hole.removed);
            wakeHoles(hole.variable);
            memory -= hole.bytes;
            budget.release(hole.bytes);
            if (budget.yieldRequested()) return;
        }
        level = to;
        undoTo = -1;
        if (resume == Resume.LEARNED) finishConflict();
        else if (resume == Resume.RESTART && rowPool != null) rowPool.restart(decisions, this::wakeRow);
    }

    private boolean rootTrue(Literal literal) {
        // Level-zero consequences survive every backtrack. Do not copy their
        // literals into each subsequent reason. Certificates still use the
        // ORIGINAL domains and independently reconstruct these consequences.
        return literal.minimum ? levelZeroLow[literal.variable].compareTo(literal.value) >= 0 :
                levelZeroHigh[literal.variable] != null && levelZeroHigh[literal.variable].compareTo(literal.value) <= 0;
    }

    private int truth(Literal literal) {
        int id = literal.variable;
        if (literal.minimum) {
            if (low[id].compareTo(literal.value) >= 0) return 1;
            if (high[id] != null && high[id].compareTo(literal.value) < 0) return 0;
        } else {
            if (high[id] != null && high[id].compareTo(literal.value) <= 0) return 1;
            if (low[id].compareTo(literal.value) > 0) return 0;
        }
        return -1;
    }

    /**
     * At the all-lower point only a negative term can cover a violated
     * row. On the first descent, try fixing one such supplier at its
     * current contribution. This exposes forced quantities on the other
     * suppliers without bisecting every unrelated count. This is an
     * ordinary decision with a complementary branch, never a learned cut.
     * After conflict the existing activity search owns the next decision.
     */
    private boolean branchSupply() {
        if (deficitRow < 0) return false;
        int best = -1;
        for (var term : rows.get(deficitRow).terms().entrySet()) {
            charge();
            int id = term.getKey();
            if (term.getValue().signum() < 0 && !low[id].equals(high[id]) &&
                    (best < 0 || activity[id] > activity[best])) best = id;
        }
        if (best < 0) return false;
        level++;
        decisions++;
        tighten(new Literal(best, false, low[best]), null);
        return true;
    }

    /** Exact validation of a fixed candidate. A suspended low point is valid
     * only while the scope and propagation frontier are unchanged. */
    private final class PointCheck {
        private final BigInteger[] value;
        private final int equations = rows.size(), exclusions = imported.size(), depth = trail.size();
        private final boolean focus;
        private int index, examined;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private Iterator<CountConflict> clauses;
        private Iterator<ExactLinearProgram.Constraint> assumptions;
        private long small;
        private BigInteger sum;
        private boolean rejected;

        PointCheck(BigInteger[] value) {
            this.value = value;
            focus = flowBranching && value == low;
            index = focus && deficitRow >= 0 ? deficitRow : 0;
            if (focus) deficitRow = -1;
        }

        boolean current() {
            return propagated() && equations == rows.size() && exclusions == imported.size() && depth == trail.size();
        }

        boolean advance(boolean sliced) {
            while (!rejected) {
                if (sliced && budget.yieldRequested()) return false;
                if (examined < equations) {
                    if (index == equations) index = 0;
                    if (terms == null && value == low && index < originalRows) {
                        int word = index >>> 6;
                        long known = satisfied[word] >>> index;
                        if ((known & 1L) != 0) {
                            // Bound each skip by one word and the remaining
                            // circular scan (flow may start at a deficit).
                            charge();
                            int skip = Math.min(Long.numberOfTrailingZeros(~known), equations - examined);
                            index += skip;
                            examined += skip;
                            continue;
                        }
                    }
                    var row = rows.get(index);
                    if (terms == null) {
                        terms = row.terms().entrySet().iterator();
                        small = 0;
                        sum = null;
                    }
                    charge();
                    if (terms.hasNext()) {
                        var term = terms.next();
                        accumulate(term.getValue(), value[term.getKey()]);
                        if (terms.hasNext()) continue;
                    }
                    rejected = sum == null && row.upper().bitLength() <= 63 ? small > row.upper().longValue() :
                            (sum == null ? BigInteger.valueOf(small) : sum).compareTo(row.upper()) > 0;
                    if (rejected && focus) deficitRow = index;
                    if (!rejected && value == low && index < originalRows) {
                        int word = index >>> 6;
                        satisfied[word] |= 1L << index;
                        usedWords = Math.max(usedWords, word + 1);
                    }
                    terms = null;
                    index++;
                    examined++;
                } else {
                    // Check the complete imported conjunction, not just its watched literals.
                    if (clauses == null) clauses = imported.iterator();
                    if (assumptions == null) {
                        if (!clauses.hasNext()) break;
                        assumptions = clauses.next().assumptions().iterator();
                    }
                    if (!assumptions.hasNext()) { rejected = true; break; }
                    charge();
                    var row = assumptions.next();
                    var term = row.terms().entrySet().iterator().next();
                    if (term.getValue().multiply(value[term.getKey()]).compareTo(row.upper()) > 0) assumptions = null;
                }
            }
            return !sliced || !budget.yieldRequested();
        }

        /** Keep the exact dot product in a machine word until either the
         * product or its sum overflows. Promote the accumulated prefix once. */
        private void accumulate(BigInteger coefficient, BigInteger count) {
            integerCost(coefficient, count);
            if (sum == null) {
                if (coefficient.bitLength() <= 63 && count.bitLength() <= 63) {
                    long a = coefficient.longValue(), b = count.longValue();
                    long product = a * b, total = small + product;
                    if (Math.multiplyHigh(a, b) == product >> 63 && ((small ^ total) & (product ^ total)) >= 0) {
                        small = total;
                        return;
                    }
                }
                sum = BigInteger.valueOf(small);
            }
            sum = sum.add(coefficient.multiply(count));
        }
    }

    private boolean satisfies(BigInteger[] value) {
        var check = new PointCheck(value);
        check.advance(false);
        return !check.rejected;
    }

    private void remember(List<Literal> literals) {
        long bytes = 128L + 144L * literals.size();
        for (var literal : literals) bytes += extraMagnitudeBytes(literal.value);
        // A nonempty step of the retained proof is mandatory. Otherwise a
        // refused copy cannot stop the live search or erase earlier receipts.
        if (retainProof && !literals.isEmpty()) reserve(bytes);
        else {
            if (!budget.tryReserveSpare(bytes)) return;
            memory += bytes;
        }
        var clause = new CountConflict(literals.stream().map(Literal::row).toList());
        learned.add(clause);
        if (retainProof) proofSteps.add(clause);
    }

    private void enqueue(int row) {
        if (rowPool != null && !rowPool.active(row)) return;
        if (!queued.get(row)) {
            queued.set(row);
            queue.addLast(row);
        }
    }

    // Subtract the service already attributed to this arm from the
    // worker's raw tick position. Nested callbacks may charge the arm
    // directly, so replace its counter on return instead of adding twice.
    private long nestedMark() { return budget.threadSearchTicks() - workTicks; }

    private void finishNested(long mark) {
        workTicks = budget.threadSearchTicks() - mark;
        work = PlanningBudget.units(workTicks);
    }

    private void charge() {
        workTicks += budget.operation(PlanningBudget.Operation.SCAN, 0);
        work = PlanningBudget.units(workTicks);
    }

    private void integerCost(BigInteger a, BigInteger b) {
        workTicks += budget.operation(PlanningBudget.Operation.INTEGER, Math.max(a.bitLength(), b.bitLength()));
        work = PlanningBudget.units(workTicks);
    }

    // Distinct from workspace refusal, a propagation limit and a proof.
    /** Constructor handoff only. A declined arm has no indexed domain. */
    boolean indexed() { return memory != 0; }
    boolean admissionMemoryLimited() { return admissionMemoryLimited; }

    /** Base bounds before local decisions, for a sibling proposal. */
    CountModelViews.Domains rootBox() {
        return new CountModelViews.Domains(levelZeroLow.clone(), levelZeroHigh.clone(), rootVersion);
    }

    // A repair peer can help after enough decisions to have visited the
    // variables, or when one propagation cycle is already blocking progress.
    boolean exploredBox() {
        return decisions >= low.length || stalledFlow();
    }

    /** A hint to try a different physical witness, never a conflict or a cutoff. */
    boolean stalledFlow() {
        return conflictingSearch() || repeatDecision == decisions && repeatConflict == conflicts;
    }

    /** A conflict and at least one decision per coordinate on average. */
    boolean conflictingSearch() {
        return conflicts > 0 && decisions >= low.length;
    }

    /** Only distinct, exactly certified LP consequences count toward continued sampling. */
    long cutProgress() { return relaxationCuts; }

    /** Borrowed until the next step; a proximity owner snapshots the chosen coordinates. */
    double[] relaxationPoint() { return relaxationPoint; }
    ExactLinearProgram.Constraint relaxationPreference() { return relaxationPreference; }

    /** A detached neighborhood may offer a witness, never a negative or a branch bound. */
    boolean offerCandidate(BigInteger[] value) {
        if (complete || value == null || value.length != rootLow.length) return false;
        for (int i = 0; i < value.length; i++) {
            charge();
            if (value[i] == null || value[i].compareTo(rootLow[i]) < 0 ||
                    rootHigh[i] != null && value[i].compareTo(rootHigh[i]) > 0) return false;
        }
        if (!satisfies(value)) return false;
        counts = value.clone();
        finish("verified_lp_proximity");
        return true;
    }

    /** Search feedback, never a proof or a reason to exclude a model. */
    @Override public long progress() {
        return rootProgress + learnedProgress + fixedPeak;
    }

    long rootVersion() {
        return rootVersion;
    }

    /** Level zero is a stable trail prefix. Backtracking only pops higher levels. */
    boolean publishRoots(CountModelViews models, CountModelViews.View view, long after) {
        if (view == null || view != rootOwner) return false;
        if (after < 0 || after > rootVersion) throw new IllegalArgumentException("Invalid root cursor");
        return models.publishBounds(view, levelZeroLow, levelZeroHigh, this, (int) after);
    }

    int rootColumn(int event) {
        var change = trail.get(event);
        if (change.level != 0) throw new IllegalStateException("Branch-local root event");
        return change.literal.variable;
    }

    private void reserve(long bytes) {
        if (!budget.tryReserve(bytes)) {
            if (cycling == null) throw new Stop();
            dropCycle();
            if (!budget.tryReserve(bytes)) throw new Stop();
        }
        memory += bytes;
    }

    private List<ExactLinearProgram.Constraint> proofScope() {
        var scope = new ArrayList<>(rows.subList(0, originalRows));
        for (int i = 0; i < low.length; i++) {
            scope.add(new Literal(i, true, rootLow[i]).row());
            if (rootHigh[i] != null) scope.add(new Literal(i, false, rootHigh[i]).row());
        }
        return scope;
    }

    private void archive(String detail) {
        budget.exportProof(sink -> {
            if (differenceProof != null) sink.add(differenceProof);
            else if (certificate != null) sink.add(certificate);
            else if (sink.prepare(originalRows + 2L * low.length, 128L + 64L * originalRows + 768L * low.length))
                sink.addCertificate("lcg:" + detail, low.length, proofScope(), proofSteps,
                        null, infeasible, derivedRows, initialized == rootLow.length ? proofSource : null);
        });
    }

    private boolean finish(String detail) {
        if (!complete && retainProof) {
            // An internal proof consumer needs the actual object, even without
            // a journal. A diagnostic sink never needs a copy on each pause.
            if (ownCertificate) certificate = differenceProof != null ? differenceProof :
                    CountProof.certificate("lcg:" + detail, low.length, proofScope(), proofSteps, null, infeasible, derivedRows);
            archive(detail);
        }
        complete = true;
        budget.note("count_lcg", detail + "; decisions=" + decisions + "; conflicts=" + conflicts + "; backjumps=" + jumps +
                "; restarts=" + restarts + "; minimized=" + minimized + "; minimization_work=" + minimizationWork +
                "; relaxed_reasons=" + relaxedReasons + "; lazy_reasons=" + lazyReasons +
                "; explained_reasons=" + explainedReasons + "; work=" + work);
        if (learnedRelaxation) budget.note(integerRelaxation ? "count_integer_lp_learning" : "count_lp_learning", "calls=" + relaxationCalls + "; cuts=" + relaxationCuts +
                "; proposal_misses=" + relaxationMisses + "; numerical_work=" + relaxationNumericalWork);
        if (!cycleRows.isEmpty()) budget.note("count_lcg_cycles", "cuts=" + cycleRows.size() + "; work=" + cycleWork);
        if (reliability != null) budget.note("count_lcg_reliability", reliability.diagnostic());
        if (rowPool != null) budget.note("count_lcg_pool", rowPool.diagnostic());
        return true;
    }

    @Override public BigInteger[] counts() {
        return counts == null ? null : counts.clone();
    }

    @Override public boolean infeasible() {
        return infeasible;
    }

    CountProof.Certificate certificate() {
        return certificate;
    }

    /** The clause guards must outlive changes to the shared view. */
    CountModelViews.Domains conflictScope(long version) {
        return new CountModelViews.Domains(rootLow, rootHigh, version);
    }

    // The owner only appends. A reader gets a fixed immutable prefix without
    // copying the entire history on each delivery of one new event.
    private static <T> List<T> prefix(List<T> source) {
        int end = source.size();
        if (end == 0) return List.of();
        return new AbstractList<>() {
            @Override public T get(int index) { return source.get(Objects.checkIndex(index, end)); }
            @Override public int size() { return end; }
        };
    }

    @Override public List<CountConflict> learnedConflicts() {
        return prefix(learned);
    }

    boolean acceptsLiveBounds() {
        return !retainProof && memory > 0 && !complete;
    }

    /** A decision can disappear. Simplify against level zero only.
     * Undo will wake the unary nogood just like other learned clauses. */
    boolean learnBound(CountModelViews.Endpoint endpoint, CountFactCursor cursor) {
        if (!acceptsLiveBounds() || budget.proofJournal() != null) return false;
        Literal forced = new Literal(endpoint.variable(), endpoint.minimum(), endpoint.value());
        if (rootTrue(forced)) return false;
        return learn(new CountConflict(List.of(forced.opposite().row())), cursor);
    }

    /** Import only a proved, scoped conjunction. Decision bounds must remain literal guards. */
    boolean learn(CountConflict value) {
        return learn(value, null);
    }

    boolean learn(CountConflict value, CountFactCursor cursor) {
        if (complete || imported.contains(value)) return false;
        long bytes = 448L + 512L * value.assumptions().size();
        for (var row : value.assumptions()) {
            charge();
            if (row.terms().size() != 1) return false;
            var term = row.terms().entrySet().iterator().next();
            if (term.getKey() < 0 || term.getKey() >= low.length || !term.getValue().abs().equals(BigInteger.ONE))
                return false;
            bytes += extraMagnitudeBytes(row.upper());
        }
        if (!admitImport(cursor, bytes)) return false;
        List<Literal> literals;
        boolean accepted = false;
        try {
            literals = new ArrayList<>(value.assumptions().size());
            for (var row : value.assumptions()) {
                charge();
                var term = row.terms().entrySet().iterator().next();
                boolean minimum = term.getValue().signum() < 0;
                var literal = new Literal(term.getKey(), minimum, minimum ? row.upper().negate() : row.upper());
                // Decisions can disappear on a backjump. Simplify only against
                // the permanent level-zero domain.
                if (rootTrue(literal.opposite())) return false;
                if (!rootTrue(literal)) literals.add(literal);
            }
            if (retainProof && !checkImportedClause(value.assumptions().stream().map(CountProof::row).toList()))
                return false;
            accepted = true;
        } finally { if (!accepted) budget.release(bytes); }
        memory += bytes;
        imported.add(value);
        if (retainProof) proofSteps.add(value);
        addClause(literals, 0);
        return true;
    }

    private boolean admitImport(CountFactCursor cursor, long bytes) {
        return cursor == null ? budget.tryReserveSpare(bytes) : cursor.reserve(budget, bytes);
    }

    /** Imported explanations are independently replayed from the original axioms, never trusted as new axioms. */
    private boolean checkImportedClause(List<CountProof.Row> clause) {
        if (Arrays.stream(rootLow).anyMatch(value -> value.signum() < 0)) return false;
        var scope = new ArrayList<>(rows.subList(0, originalRows).stream().map(CountProof::row).toList());
        for (int i = 0; i < rootLow.length; i++) {
            scope.add(CountProof.row(new Literal(i, true, rootLow[i]).row()));
            if (rootHigh[i] != null) scope.add(CountProof.row(new Literal(i, false, rootHigh[i]).row()));
        }
        long mark = nestedMark();
        try {
            var proof = CountAffineConflictProof.clause(rootLow.length, scope, clause);
            return CountProof.verifyImport(proof, budget) == CountProof.Verdict.VERIFIED;
        } finally { finishNested(mark); }
    }

    /** Only the owner's certified, unconditional original-model consequences may enter here. */
    boolean learn(ExactLinearProgram.Constraint row) {
        return learn(row, null);
    }

    boolean learn(ExactLinearProgram.Constraint row, CountFactCursor cursor) {
        if (complete || rows.size() >= Integer.MAX_VALUE - 8 || importedRows.contains(row) || known(row)) return false;
        long bytes = 512L + 512L * row.terms().size() + extraMagnitudeBytes(row.upper());
        for (var term : row.terms().entrySet()) {
            charge();
            if (term.getKey() < 0 || term.getKey() >= low.length) return false;
            bytes += extraMagnitudeBytes(term.getValue());
        }
        boolean wrap = importedRows.isEmpty() && cycleRows.isEmpty() && !learnedRelaxation;
        if (wrap) bytes += 128L;
        int capacity = nextRowCapacity();
        bytes += 32L + 8L * (capacity - rowActivity.length);
        // Check capacity before replay so memory retries cannot repeat the proof.
        if (!admitImport(cursor, bytes)) return false;
        CountConflict explanation = null;
        if (retainProof) {
            try {
                var negative = CountAffineProof.opposite(CountProof.row(row));
                if (!checkImportedClause(List.of(negative))) return false;
                explanation = new CountConflict(List.of(new ExactLinearProgram.Constraint(negative.terms(), negative.upper())));
            } finally { if (explanation == null) budget.release(bytes); }
        }
        memory += bytes;
        if (wrap) rows = new CountBranchRows.Relaxation(rows);
        int id = rows.size();
        if (capacity != rowActivity.length) rowActivity = Arrays.copyOf(rowActivity, capacity);
        rows.add(row);
        importedRows.add(row);
        if (explanation != null) proofSteps.add(explanation);
        rememberRow(row);
        if (rowPool != null) rowPool.added(id, decisions);
        for (var term : row.terms().entrySet()) {
            charge();
            incident.add(id, term);
        }
        enqueue(id);
        return true;
    }

    /** Open exclusions from this exact scope, before a peer hands off its witness.
     * Resource cleanup never has to finish or publish a certificate. */
    void publishPartial() {
        if (memory != 0 && !complete && retainProof && !infeasible && !proofSteps.isEmpty()) archive("partial");
    }

    @Override
    public void close() {
        dropCycle();
        resetPeers();
        equalitySupport = null;
        supportUpdate = null;
        if (domainMasks != null) budget.note("count_equality_domains", "removed=" + holesRemoved + "; restored=" + holesRestored + "; private_candidate_scope");
        domainMasks = null; domainFull = null; holeReasons = null; holeTrail = null; holePending = null;
        resolution = null;
        finiteHint = null;
        selection = null;
        releaseHint();
        if (finiteHintSession != null) finiteHintSession.close();
        if (lockScores != null) lockScores.close();
        if (lpSession != null) lpSession.close();
        if (integerLpSession != null) integerLpSession.close();
        if (reliability != null) reliability.close();
        if (differences != null) differences.close();
        if (rowPool != null) rowPool.close();
        budget.release(memory);
        memory = 0;
    }
}
