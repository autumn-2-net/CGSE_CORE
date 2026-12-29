// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Sum-product messages order a private finite integer search. Floating values
 * are hints only: exact paths prune domains and original integer rows accept
 * witnesses. Failure, numerical degeneracy and local limits export no proof.
 */
final class CountMessageSearch implements CountContinuation {
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();
    // Each value uses one bit. Sum arrays are indexed by signed ints;
    // leave a complete machine word for shifts and rounded word boundaries.
    private static final int MAX_WIDTH = Integer.SIZE - 1;
    private static final int MAX_RANGE = Integer.MAX_VALUE - Long.SIZE;
    private static final int PROPAGATE = 0, COLLECT = 1, FACTOR = 2, BELIEF = 3,
            SELECT = 4, VERIFY = 5, ROUND = 6, RESET = 7;
    private static final int ROOT_SWEEPS = 8;
    private static final double SEQUENTIAL_WEIGHT = .95;

    static final class Factor {
        final int minimum, rhs, range, warmup;
        final CountMessagePaths paths;
        final int[] ids, coefficient;
        final double[][] messages, logMessages;
        Factor(int minimum, int rhs, int span, int[] variables, int[] weights, int[] widths, PlanningBudget budget) {
            this.minimum = minimum;
            this.rhs = rhs;
            range = span;
            warmup = minimum == rhs ? 0 : (minimum == 0 || rhs == range ? 2 : 1) * ROOT_SWEEPS;
            ids = new int[variables.length];
            coefficient = new int[variables.length];
            orderTerms(variables, weights, budget);
            paths = new CountMessagePaths(ids, coefficient, widths, minimum, rhs);
            messages = new double[ids.length][];
            logMessages = new double[ids.length][];
            for (int k = 0; k < ids.length; k++) {
                messages[k] = new double[widths[ids[k]] + 1];
                logMessages[k] = new double[messages[k].length];
                Arrays.fill(messages[k], 1.0 / messages[k].length);
            }
        }

        // Equal-magnitude terms advance by a common stride. Until a different
        // weight is mixed in, an end with total width W has at most W+1 sums.
        // Put the largest groups on the shorter end of the two-sided pass.
        private void orderTerms(int[] variables, int[] weights, PlanningBudget budget) {
            int n = ids.length;
            budget.charge(2L * n);
            Map<Integer, List<Integer>> groups = new TreeMap<>();
            for (int i = 0; i < n; i++) {
                groups.computeIfAbsent(Math.abs(weights[i]), key -> new ArrayList<>()).add(i);
            }
            var order = new ArrayList<>(groups.values());
            budget.charge((long) n * (Integer.SIZE - Integer.numberOfLeadingZeros(order.size())));
            // Stable sort preserves ascending magnitude on equal multiplicity.
            order.sort(Comparator.<List<Integer>>comparingInt(List::size).reversed());
            int left = 0, right = n;
            for (var group : order) {
                boolean forward = left <= n - right;
                for (int i : group) {
                    int at = forward ? left++ : --right;
                    ids[at] = variables[i];
                    coefficient[at] = weights[i];
                }
            }
        }
    }

    private record Frame(int[] masks, int variable, int[] values, int next) {}

    private final List<ExactLinearProgram.Constraint> original;
    private final BigInteger[] lower, upper;
    private final PlanningBudget budget;
    private long[] scratch;
    private Factor[] factors;
    private CountMessageRounding rounding;
    private boolean sequential, relaxed;
    private long initialSweeps;
    private final double[] previous = new double[MAX_WIDTH + 1];
    private double movement, correction, feedback;
    private int feedbackAt, attempts;
    private int[] widths, masks, values;
    private BigInteger[] proposal, counts;
    private double[][] belief, logs, incoming, prefix;
    private double[] adjoint, nextAdjoint, message;
    private List<Frame> stack;
    private long memory, work, needed, sweeps, branches, failures;
    private int phase, cursor, collectPart, factorPart, term, value, sweepsLeft;
    private int verifyCursor, bestUnsatisfied = Integer.MAX_VALUE;
    private boolean changed, collectAfter, complete;

    private CountMessageSearch(List<ExactLinearProgram.Constraint> rows, BigInteger[] low,
                               BigInteger[] high, PlanningBudget budget) {
        original = rows; lower = low.clone(); upper = high.clone(); this.budget = budget;
    }

    private boolean reserve(long bytes) {
        if (bytes > Long.MAX_VALUE - memory) return false;
        if (!budget.tryReserveSpare(bytes)) {
            needed = Math.max(needed, memory + bytes);
            return false;
        }
        memory += bytes;
        return true;
    }

    static CountMessageSearch create(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower,
                                     BigInteger[] upper, PlanningBudget budget) {
        return create(rows, lower, upper, budget, null);
    }

    static CountMessageSearch create(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower,
                                     BigInteger[] upper, PlanningBudget budget,
                                     java.util.function.LongConsumer blocked) {
        // A proposal engine. The verifier, not its messages, validates each row.
        if (budget.proofJournal() != null || lower.length < 2 || upper.length != lower.length ||
                rows.size() < 2 || (long) rows.size() + lower.length > Integer.MAX_VALUE - 8) return null;
        long before = budget.threadTicks();
        // Pairing maps, input vectors, retained bounds and exact verification
        // scratch. Layer tables and DFS frames are acquired only when needed.
        long bytes = 2048L + 144L * lower.length + 192L * rows.size();
        for (int i = 0; i < lower.length; ++i) {
            budget.check();
            if (lower[i] == null || upper[i] == null) return null;
            long bits = Math.max(lower[i].bitLength(), upper[i].bitLength());
            if (bits > Long.SIZE) bytes += (bits + 7) / 8;
        }
        for (var row : rows) {
            budget.check();
            if (row.terms().size() > Integer.MAX_VALUE - 9) return null;
            long size = 256L * row.terms().size() + (row.upper().bitLength() + 7L) / 8;
            for (var a : row.terms().values()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (a.bitLength() > Long.SIZE) size += (a.bitLength() + 7L) / 4;
            }
            if (size > Long.MAX_VALUE - bytes) return null;
            bytes += size;
        }
        if (!budget.tryReserveSpare(bytes)) {
            if (blocked != null) blocked.accept(bytes);
            return null;
        }
        CountMessageSearch result = null;
        try {
            result = new CountMessageSearch(rows, lower, upper, budget);
            result.memory = bytes;
            if (!result.prepare()) {
                result.close();
                if (result.needed != 0 && blocked != null) blocked.accept(result.needed);
                return null;
            }
            result.work = result.charges.add(budget, before);
            return result;
        } catch (RuntimeException | Error failure) {
            if (result == null) budget.release(bytes); else result.close();
            throw failure;
        }
    }

    private boolean prepare() {
        int n = lower.length;
        widths = new int[n]; masks = new int[n]; values = new int[n];
        belief = new double[n][]; logs = new double[n][];
        long domainCells = 0;
        for (int i = 0; i < n; i++) {
            budget.check();
            BigInteger width = upper[i].subtract(lower[i]);
            if (width.signum() < 0 || width.compareTo(BigInteger.valueOf(MAX_WIDTH)) > 0) return false;
            widths[i] = width.intValue();
            masks[i] = -1 >>> (MAX_WIDTH - widths[i]);
            domainCells += widths[i] + 1;
        }
        if (!reserve(16L * domainCells)) return false;
        for (int i = 0; i < n; i++) {
            belief[i] = new double[widths[i] + 1]; logs[i] = new double[widths[i] + 1];
            Arrays.fill(belief[i], 1.0 / belief[i].length);
        }
        if (!compileFactors()) return false;
        int arity = 0, maxTarget = 0, maxValues = 0, coupled = 0;
        long moreTerms = 0, incident = 0;
        for (int width : widths) maxValues = Math.max(maxValues, width + 1);
        budget.charge(factors.length);
        for (var f : factors) {
            arity = Math.max(arity, f.ids.length);
            maxTarget = Math.max(maxTarget, f.rhs);
            incident += f.ids.length;
            if (f.ids.length > 1) coupled++;
            moreTerms += f.ids.length - 1;
        }
        // Prefix depth may be large on a narrow row, and the largest
        // target may belong to a short row. Do not multiply those maxima.
        int words = (maxTarget >>> 6) + 1;
        if (!reserve(192L + (80L + 8L * maxValues) * arity + 16L * (maxTarget + 1) + 8L * words)) return false;
        int[] spans = new int[arity + 1];
        for (var f : factors) {
            budget.charge(f.ids.length);
            for (int i = 0; i <= f.ids.length; i++) spans[i] = Math.max(spans[i], f.rhs + 1);
        }
        long cells = 0;
        for (int span : spans) cells += span;
        if (cells > Long.MAX_VALUE / 8 || !reserve(8L * cells)) return false;
        scratch = new long[words];
        incoming = new double[arity][maxValues];
        prefix = new double[arity + 1][];
        for (int i = 0; i <= arity; ++i) prefix[i] = new double[spans[i]];
        adjoint = new double[maxTarget + 1];
        nextAdjoint = new double[adjoint.length];
        message = new double[maxValues];
        stack = new ArrayList<>();
        long roundingBytes = 512L + 64L * n + 16L * factors.length + 4L * incident +
                (arity + 1L) * (32L + 8L * words);
        if (reserve(roundingBytes)) {
            feedback = coupled == 0 ? 0 : (double) coupled / moreTerms;
            rounding = new CountMessageRounding(factors, n, arity, words, budget);
        }
        sweepsLeft = ROOT_SWEEPS;
        budget.note("count_equality_messages", "variables=" + n + "; factors=" + factors.length + "; proposal_only");
        return true;
    }

    // Tighten parallel integer half-spaces before pairing opposite directions.
    // The first occurrence fixes row and term order. No slack coordinates are
    // introduced, so domain masks and returned counts stay in the input box.
    private boolean compileFactors() {
        var bounds = new LinkedHashMap<Map<Integer, BigInteger>, BigInteger>();
        boolean weighted = false, equality = false;
        for (var row : original) {
            budget.check();
            if (row.terms().isEmpty()) {
                if (row.upper().signum() < 0) return false;
                continue;
            }
            BigInteger divisor = BigInteger.ZERO;
            for (var t : row.terms().entrySet()) {
                budget.check();
                if (t.getKey() < 0 || t.getKey() >= lower.length || t.getValue().signum() == 0) return false;
                budget.operation(PlanningBudget.Operation.INTEGER, t.getValue().bitLength());
                weighted |= t.getValue().abs().compareTo(BigInteger.ONE) > 0;
                divisor = divisor.gcd(t.getValue());
            }
            budget.charge(row.terms().size());
            var terms = row.terms();
            var limit = row.upper();
            if (!divisor.equals(BigInteger.ONE)) {
                var reduced = new LinkedHashMap<Integer, BigInteger>();
                for (var t : terms.entrySet()) reduced.put(t.getKey(), t.getValue().divide(divisor));
                terms = reduced;
                // BigInteger.divide truncates towards zero, not downwards.
                limit = limit.subtract(limit.mod(divisor)).divide(divisor);
            }
            bounds.merge(terms, limit, BigInteger::min);
            // Decline a pure inequality view before allocating any bitsets.
            if (!equality && terms.size() >= 2)
                equality = limit.negate().equals(bounds.get(opposite(terms)));
        }
        if (!weighted || !equality) return false;
        var fs = new ArrayList<Factor>();
        for (var row : bounds.entrySet()) {
            if (row.getValue() == null) continue;
            var terms = row.getKey();
            budget.charge(terms.size());
            // Mark the reverse face consumed without changing iteration order.
            BigInteger reverse = bounds.replace(opposite(terms), null);
            var limit = row.getValue();
            var minimum = reverse == null ? null : reverse.negate();
            if (!append(fs, terms, minimum, limit, limit.equals(minimum))) return false;
        }
        factors = fs.toArray(Factor[]::new);
        return true;
    }

    private boolean split(List<Factor> fs, Map<Integer, BigInteger> terms, BigInteger limit) {
        var split = CountMessageSplit.find(terms, limit, lower, upper, MAX_RANGE, budget);
        if (split == null) return false;
        return appendSplit(fs, split);
    }

    private boolean appendSplit(List<Factor> fs, CountMessageSplit split) {
        var q = split.quotient();
        var r = split.remainder();
        return append(fs, q.terms(), q.upper(), q.upper(), false) &&
                append(fs, r.terms(), r.upper(), r.upper(), false);
    }

    private boolean append(List<Factor> fs, Map<Integer, BigInteger> terms,
                           BigInteger minimum, BigInteger limit, boolean canSplit) {
        int[] ids = new int[terms.size()], coefficients = new int[ids.length];
        BigInteger offset = BigInteger.ZERO;
        int k = 0, range = 0;
        long values = 0;
        for (var t : terms.entrySet()) {
            budget.charge(4);
            int i = t.getKey(); BigInteger a = t.getValue();
            if (widths[i] > 0 && (a.abs().bitLength() >= Integer.SIZE ||
                    (long) a.abs().intValue() * widths[i] > MAX_RANGE - range))
                return canSplit && split(fs, terms, limit);
            ids[k] = i;
            // A fixed coordinate contributes only to the exact offset.
            coefficients[k++] = widths[i] == 0 ? a.signum() : a.intValue();
            range += Math.abs(coefficients[k - 1]) * widths[i];
            values += widths[i] + 1;
            offset = offset.add(a.multiply(a.signum() > 0 ? lower[i] : upper[i]));
        }
        var hi = limit.subtract(offset).min(BigInteger.valueOf(range));
        var lo = minimum == null ? BigInteger.ZERO : minimum.subtract(offset).max(BigInteger.ZERO);
        if (lo.compareTo(hi) > 0) return false;
        if (!limit.equals(minimum) && lo.signum() == 0 && hi.intValue() == range) return true;
        int end = hi.intValue(), start = lo.intValue();
        // Reflect all positions if this reduces the prefix interval. A
        // crossing of the unsigned cache representation can still use the
        // live bitsets, or a certified quotient/remainder factorization.
        if (range - start < end) {
            end = range - start;
            start = range - hi.intValue();
            for (int i = 0; i < coefficients.length; i++) coefficients[i] = -coefficients[i];
        }
        if (canSplit && end > CountMessagePaths.CACHED_SUM) {
            var split = CountMessageSplit.find(terms, limit, lower, upper, CountMessagePaths.CACHED_SUM, budget);
            if (split != null) return appendSplit(fs, split);
        }
        long words = (end >>> 6) + 1L;
        if (words > values) {
            // Translate each signed position to a nonnegative contribution t_i.
            // For a_i = u*q_i+r_i, m <= sum r_i*t_i <= M. Replacing [L,H]
            // by [ceil((L-M)/u),floor((H-m)/u)] therefore drops no legal tuple.
            // Bound a bitset layer by the live input values before activating
            // it as an indivisible propagation step. For a one-sided capacity
            // the cheaper unit-move projection is enough.
            long moves = values - ids.length;
            long cells = start > 0 ? values * Long.SIZE - moves : moves;
            budget.wordOperations(ids.length, ids.length);
            int unit = (int) (1 + (start > 0 ? end : end - 1) / cells);
            int positive = 0, negative = 0;
            relaxed = true;
            int size = 0;
            values = range = 0;
            for (int i = 0; i < ids.length; i++) {
                int magnitude = Math.abs(coefficients[i]);
                int rounded = magnitude / unit;
                int remainder = magnitude % unit;
                if (start != 0 && remainder > unit / 2) {
                    rounded++;
                    negative += (unit - remainder) * widths[ids[i]];
                } else positive += remainder * widths[ids[i]];
                int a = coefficients[i] > 0 ? rounded : -rounded;
                if (a == 0) continue;
                int id = ids[i];
                ids[size] = id;
                coefficients[size++] = a;
                values += widths[id] + 1;
                range += Math.abs(a) * widths[id];
            }
            start = start <= positive ? 0 : 1 + (start - positive - 1) / unit;
            end = (int) (((long) end + negative) / unit);
            if (start > end || start > range) return false;
            if (start == 0 && end >= range) return true;
            end = Math.min(end, range);
            ids = Arrays.copyOf(ids, size);
            coefficients = Arrays.copyOf(coefficients, size);
            words = (end >>> 6) + 1L;
        }
        long bytes = 576L + 160L * ids.length + 16L * values + 8L * (ids.length + 1) * words;
        if (!reserve(bytes)) return false;
        fs.add(new Factor(start, end, range, ids, coefficients, widths, budget));
        return true;
    }

    private static Map<Integer, BigInteger> opposite(Map<Integer, BigInteger> terms) {
        var result = new HashMap<Integer, BigInteger>();
        terms.forEach((i, a) -> result.put(i, a.negate()));
        return result;
    }

    @Override public boolean step() {
        if (complete) return true;
        budget.checkpoint();
        long before = budget.threadTicks();
        try {
            switch (phase) {
                case PROPAGATE -> propagate();
                case COLLECT -> collect();
                case FACTOR -> factor();
                case BELIEF -> belief();
                case SELECT -> select();
                case VERIFY -> verify();
                case ROUND -> round();
                case RESET -> resetMarginals();
                default -> throw new IllegalStateException("Unknown equality message phase");
            }
            return complete;
        } finally { work += charges.add(budget, before); }
    }

    private void propagate() {
        if (cursor == factors.length) {
            cursor = 0;
            if (changed) { changed = false; return; }
            beginCollect(false); return;
        }
        Factor f = factors[cursor++];
        int result = f.paths.filter(masks, scratch, budget);
        if (result < 0) reject();
        else if (result > 0) changed = true;
    }

    private void beginCollect(boolean after) {
        phase = COLLECT; collectAfter = after; cursor = collectPart = 0;
    }

    private void collect() {
        if (collectPart == 0) {
            if (cursor == lower.length) { cursor = 0; collectPart = 1; return; }
            int i = cursor++;
            budget.charge(logs[i].length);
            for (int v = 0; v < logs[i].length; v++) logs[i][v] = (masks[i] & (1 << v)) == 0 ? -1e100 : 0;
        } else {
            if (cursor == factors.length) {
                cursor = 0; phase = collectAfter ? BELIEF : FACTOR; factorPart = 0; return;
            }
            Factor f = factors[cursor++];
            for (int k = 0; k < f.ids.length; k++) {
                budget.charge(f.messages[k].length);
                for (int v = 0; v < f.messages[k].length; v++) {
                    if (rounding == null)
                        f.logMessages[k][v] = StrictMath.log(Math.max(1e-100, f.messages[k][v]));
                    logs[f.ids[k]][v] += f.logMessages[k][v];
                }
            }
        }
    }

    /** One forward or backward convolution of a single factor. */
    private void factor() {
        if (cursor == factors.length) {
            if (sequential && branches == 0) { cursor = 0; phase = BELIEF; }
            else beginCollect(true);
            return;
        }
        Factor f = factors[cursor];
        // First let the equality core settle. Then introduce bands and
        // finally one-sided capacities. All rows already constrain exact
        // supports, joint rounding and verification from the first step.
        if (rounding != null && branches == 0 && sweeps < f.warmup) {
            budget.check();
            cursor++;
            return;
        }
        if (factorPart == 0) {
            // Root sweeps reuse the same exact supports. Branch-local
            // domain changes release their affected edge lists in filter().
            if (rounding != null && branches == 0 && sweeps == f.warmup) f.paths.cache(budget);
            term = value = 0; prefix[0][0] = 1; factorPart = 1;
        }
        if (factorPart == 1) {
            if (term == f.ids.length) {
                budget.charge(f.rhs - f.minimum + 1L);
                Arrays.fill(adjoint, f.minimum, f.rhs + 1, 1);
                term--; value = 0; factorPart = 3; return;
            }
            int i = f.ids[term]; double maximum = -1e100;
            budget.charge(4L * (widths[i] + 1)); Arrays.fill(incoming[term], 0);
            for (int v = 0; v <= widths[i]; v++) if ((masks[i] & (1 << v)) != 0)
                maximum = Math.max(maximum, (1 + correction) * logs[i][v] - f.logMessages[term][v]);
            for (int v = 0; v <= widths[i]; v++) if ((masks[i] & (1 << v)) != 0)
                incoming[term][v] = StrictMath.exp(Math.max(-700, (1 + correction) * logs[i][v] -
                        f.logMessages[term][v] - maximum));
            normalize(incoming[term], widths[i] + 1);
            if (term != 0 && term + 1 < f.ids.length) f.paths.clear(term + 1, prefix[term + 1], budget);
            value = 0; factorPart = 2; return;
        }
        if (factorPart == 2) {
            int i = f.ids[term];
            // The reverse pass consumes the last input distribution and the
            // terminal interval directly. It never reads the final prefix.
            if (term + 1 == f.ids.length || value > widths[i]) { term++; factorPart = 1; return; }
            if (term == 0) {
                // Only sum zero enters the first layer. Each supported value
                // writes its unique live cell. No other cells will be read.
                budget.charge(2L * Integer.bitCount(masks[i]));
                for (int bits = masks[i]; bits != 0; bits &= bits - 1) {
                    int v = Integer.numberOfTrailingZeros(bits);
                    prefix[1][f.paths.shift(0, v)] = incoming[0][v];
                }
                term++; factorPart = 1; return;
            }
            value = f.paths.advance(term, value, incoming[term], prefix[term], prefix[term + 1], null, null, budget);
            return;
        }
        if (factorPart == 3) {
            budget.charge(message.length);
            Arrays.fill(message, 0);
            // At either singleton boundary a term value determines both
            // endpoints. An interval has more than one terminal sum and
            // still needs the ordinary reverse pass on its last term.
            if (term == 0 || term + 1 == f.ids.length && f.rhs == f.minimum) {
                int mask = masks[f.ids[term]];
                budget.charge((term == 0 ? 1L : 3L) * Integer.bitCount(mask));
                for (int bits = mask; bits != 0; bits &= bits - 1) {
                    int v = Integer.numberOfTrailingZeros(bits);
                    int d = f.paths.shift(term, v);
                    if (term == 0) message[v] = adjoint[d];
                    else {
                        message[v] = prefix[term][f.rhs - d];
                        nextAdjoint[f.rhs - d] = incoming[term][v];
                    }
                }
                value = message.length; factorPart = 4; return;
            }
            f.paths.clear(term, nextAdjoint, budget);
            value = 0; factorPart = 4; return;
        }
        int i = f.ids[term];
        if (value <= widths[i]) {
            value = f.paths.advance(term, value, incoming[term], prefix[term], nextAdjoint, adjoint, message, budget);
            return;
        }
        normalize(message, widths[i] + 1); budget.charge(widths[i] + 1L);
        if (rounding != null) {
            // Geometric damping in log coordinates. Per-edge normalizers
            // cancel in both cavity and marginal normalization.
            budget.charge(widths[i] + 1L);
            double[] log = f.logMessages[term];
            // One edge changes the log marginal by exactly its message
            // difference. Later factors in this sweep see the change and
            // no second pass over all edges is necessary.
            boolean update = sequential && branches == 0;
            if (update) budget.charge(widths[i] + 1L);
            for (int v = 0; v <= widths[i]; v++) {
                double old = log[v], fresh = StrictMath.log(Math.max(1e-100, message[v]));
                if (update) {
                    log[v] = (1 - SEQUENTIAL_WEIGHT) * old + SEQUENTIAL_WEIGHT * fresh;
                    logs[i][v] += log[v] - old;
                } else log[v] = .35 * old + .65 * fresh;
            }
        } else {
            for (int v = 0; v <= widths[i]; v++) f.messages[term][v] = .35 * f.messages[term][v] + .65 * message[v];
        }
        double[] swap = adjoint; adjoint = nextAdjoint; nextAdjoint = swap;
        if (--term < 0) { cursor++; factorPart = 0; } else factorPart = 3;
    }

    private void normalize(double[] data, int length) {
        budget.charge(2L * length); double sum = 0;
        for (int v = 0; v < length; v++) sum += data[v];
        if (sum == 0 || !Double.isFinite(sum)) { Arrays.fill(data, 0, length, 1.0 / length); return; }
        for (int v = 0; v < length; v++) data[v] /= sum;
    }

    private void belief() {
        if (cursor < lower.length) {
            int i = cursor++; budget.charge(3L * belief[i].length); double max = -Double.MAX_VALUE;
            if (rounding != null && branches == 0) {
                if (i == 0) movement = 0;
                budget.charge(2L * belief[i].length);
                System.arraycopy(belief[i], 0, previous, 0, belief[i].length);
            }
            for (double log : logs[i]) max = Math.max(max, log);
            for (int v = 0; v < belief[i].length; v++) belief[i][v] = (masks[i] & (1 << v)) == 0 ? 0 : StrictMath.exp(Math.max(-700, logs[i][v] - max));
            normalize(belief[i], belief[i].length); values[i] = 0;
            if (rounding != null && branches == 0)
                for (int v = 0; v < belief[i].length; v++) movement += .5 * Math.abs(previous[v] - belief[i][v]);
            for (int v = 1; v < belief[i].length; v++) if (belief[i][v] > belief[i][values[i]]) values[i] = v;
            return;
        }
        // Rounded independent marginals need not agree. They are candidates
        // only; even their exact factor score does not bypass original rows.
        int bad = 0;
        double alternatives = 0;
        for (Factor f : factors) {
            int sum = 0; budget.charge(f.ids.length);
            for (int k = 0; k < f.ids.length; k++) sum += f.paths.shift(k, values[f.ids[k]]);
            if (sum < f.minimum || sum > f.rhs) {
                bad++;
                if (rounding != null && branches == 0) {
                    budget.charge(f.ids.length);
                    for (int i : f.ids) alternatives += 1 - belief[i][values[i]];
                }
            }
        }
        boolean improved = bad < bestUnsatisfied;
        sweeps++; bestUnsatisfied = Math.min(bestUnsatisfied, bad); sweepsLeft--;
        if (bad == 0) { propose(false); return; }
        if (rounding != null && branches == 0) {
            // Each violated row requires at least one changed value. If the
            // expected number of changes cannot even meet that bound, the
            // marginals are overconfident. Move on to ordinary branching.
            if (sweeps >= ROOT_SWEEPS && alternatives >= bad) {
                if (movement < 1 && feedbackAt == 0) {
                    // Total variation across all coordinates is below one
                    // variable. Share one extra marginal across the average
                    // number of other terms, then reassess after a warmup.
                    feedbackAt = (int) sweeps;
                    correction = feedback;
                }
                // Continue root sweeps while improving or warming the feedback
                // update. Oscillating beliefs must eventually yield to branching.
                if (movement >= 1 && improved || feedbackAt != 0 && sweeps - feedbackAt < ROOT_SWEEPS)
                    sweepsLeft = 1;
            }
            if (sweeps % (ROOT_SWEEPS / 2) == 0 || sweeps == 1 && initialSweeps == 0 || sweepsLeft == 0) {
                rounding.begin(masks);
                attempts++;
                phase = ROUND;
                return;
            }
        }
        afterSweep();
    }

    private void round() {
        int status = rounding.step(belief, scratch);
        if (status > 0) propose(true);
        else if (status < 0) afterSweep();
    }

    private void propose(boolean rounded) {
        budget.charge(lower.length);
        proposal = new BigInteger[lower.length];
        for (int i = 0; i < lower.length; i++)
            proposal[i] = lower[i].add(BigInteger.valueOf(rounded ? rounding.value(i) : values[i]));
        phase = VERIFY;
        verifyCursor = 0;
    }

    // A stalled or overconfident numerical pass is never a conflict.
    // Retain only the exact masks and path supports, restart synchronous
    // updates from uniform priors, and charge each cleared vector.
    private void resetMarginals() {
        if (cursor < factors.length) {
            for (double[] log : factors[cursor++].logMessages) {
                budget.charge(log.length);
                Arrays.fill(log, 0);
            }
        } else if (cursor < factors.length + lower.length) {
            double[] prior = belief[cursor++ - factors.length];
            budget.charge(prior.length);
            Arrays.fill(prior, 1.0 / prior.length);
        } else beginCollect(false);
    }

    private void afterSweep() {
        // If synchronous sweeps stall, reuse the same live supports and try
        // sequential updates before committing a coordinate to a branch.
        if (rounding != null && initialSweeps == 0 && branches == 0 && sweepsLeft == 0 && correction == 0) {
            sequential = true;
            initialSweeps = sweeps;
            sweeps = 0;
            cursor = factorPart = feedbackAt = 0;
            sweepsLeft = ROOT_SWEEPS;
            phase = RESET;
            return;
        }
        if (sweepsLeft <= 0) sequential = false;
        if (sweepsLeft > 0) {
            // Belief scoring reads the previous collection without changing
            // its domains or messages. A new branch still collects afresh.
            cursor = factorPart = 0;
            phase = FACTOR;
        }
        else if (correction != 0) {
            // Reinforcement is useful for rounding but would bias the DFS.
            // Recollect the untouched uniform priors on the same exact root
            // domains. An unreinforced sweep can feed branching directly.
            rounding = null;
            correction = 0;
            sweepsLeft = ROOT_SWEEPS;
            beginCollect(false);
        }
        else phase = SELECT;
    }

    private void select() {
        int selected = -1; double best = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < masks.length; i++) {
            budget.check(); if (Integer.bitCount(masks[i]) <= 1) continue;
            double score = 0; budget.charge(belief[i].length);
            for (double p : belief[i]) if (p > 0) score += p * StrictMath.log(p);
            if (score > best) { best = score; selected = i; }
        }
        if (selected < 0) { reject(); return; }
        int[] order = new int[Integer.bitCount(masks[selected])]; int size = 0;
        for (int v = 0; v <= widths[selected]; v++) if ((masks[selected] & (1 << v)) != 0) {
            int at = size++; budget.charge(order.length);
            while (at > 0 && belief[selected][v] > belief[selected][order[at - 1]]) { order[at] = order[at - 1]; at--; }
            order[at] = v;
        }
        if (!reserve(frameBytes(order))) {
            close();
            return;
        }
        stack.add(new Frame(masks, selected, order, 0)); nextBranch();
    }

    private long frameBytes(int[] order) {
        return 112L + 4L * (lower.length + (long) order.length);
    }

    private void reject() { failures++; nextBranch(); }

    private void nextBranch() {
        while (!stack.isEmpty()) {
            budget.check(); int last = stack.size() - 1; Frame f = stack.get(last);
            if (f.next == f.values.length) {
                stack.remove(last);
                long bytes = frameBytes(f.values);
                budget.release(bytes);
                memory -= bytes;
                continue;
            }
            stack.set(last, new Frame(f.masks, f.variable, f.values, f.next + 1));
            budget.charge(lower.length); masks = f.masks.clone(); masks[f.variable] = 1 << f.values[f.next];
            branches++; phase = PROPAGATE; cursor = 0; changed = false; sweepsLeft = 2; return;
        }
        close();
    }

    private void verify() {
        boolean valid;
        if (verifyCursor < lower.length) {
            budget.charge(2);
            var value = proposal[verifyCursor];
            valid = value.compareTo(lower[verifyCursor]) >= 0 && value.compareTo(upper[verifyCursor]) <= 0;
        } else {
            valid = CountBounds.holds(original.get(verifyCursor - lower.length), proposal, budget);
        }
        if (!valid) {
            proposal = null;
            // A rejected approximation is not a conflict. Branch on
            // undecided columns before returning to the previous frame.
            if (relaxed) phase = SELECT;
            else reject();
        } else if (++verifyCursor == lower.length + original.size()) {
            bestUnsatisfied = 0;
            counts = proposal;
            proposal = null;
            close();
        }
    }

    @Override public BigInteger[] counts() { return counts == null ? null : counts.clone(); }
    @Override public boolean matches(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {
        return original == rows && Arrays.equals(lower, low) && Arrays.equals(upper, high);
    }
    @Override public long work() { return work; }
    @Override public long progress() { return initialSweeps + sweeps; }
    @Override public void close() {
        complete = true;
        if (memory == 0) return;
        budget.note("count_equality_messages", "sweeps=" + progress() + "; branches=" + branches + "; failures=" + failures +
                "; best_unsatisfied=" + bestUnsatisfied + "; witness=" + (counts != null) +
                "; rounding_attempts=" + attempts + "; feedback_sweep=" + feedbackAt);
        if (factors != null) for (Factor f : factors) f.paths.release(budget);
        factors = null; rounding = null; widths = masks = values = null; proposal = null;
        belief = logs = incoming = prefix = null; adjoint = nextAdjoint = message = null; stack = null; scratch = null;
        budget.release(memory); memory = 0;
    }
}
