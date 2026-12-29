// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Candidate-only integer affine elimination followed by exact LLL/nearest-plane repair.
 * No floating tolerances, native dependency, or negative conclusion escapes this strategy.
 */
final class CountAffineLattice implements AutoCloseable {
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();

    private static final ExactRational LOVASZ = new ExactRational(BigInteger.valueOf(3), BigInteger.valueOf(4));

    private final List<ExactLinearProgram.Constraint> rows;
    private final BigInteger[] lower, upper;
    private final PlanningBudget budget;
    private final boolean lowerFirst;
    private BigInteger[] targetHint;
    private boolean interiorKernel;

    /** Only for an optional projected witness. Give its remaining work
     * to the shared-resource kernel after the first nearest trial. */
    CountAffineLattice interior(BigInteger[] target) {
        interiorKernel = true;
        targetHint = target;
        return this;
    }
    private final List<ExactLinearProgram.Constraint> equations = new ArrayList<>();
    private final Map<ExactLinearProgram.Constraint, ExactLinearProgram.Constraint> oppositeFaces = new HashMap<>();
    private final List<BigInteger[]> basis = new ArrayList<>();
    // Aligned with basis, including every pivot, removal and deep insertion.
    // Words avoid allocating a temporary union for each two-column operation.
    private final List<long[]> supports = new ArrayList<>();
    private BigInteger[] point, counts, repairPoint;
    private ExactRational[][] mu;
    private ExactRational[] norms;
    private int equation, phase, pivot = 1, attempt, trialFaces, equationLimit, exactEquations, faceAttempt, exactEliminations;
    private long work, memory, factorBytes;
    private int factorRows;
    private boolean complete;
    private ExactLinearProgram.Constraint intersectRow;
    private BigInteger intersectRhs;
    private BigInteger[] intersectValues;
    private int intersectColumn, gramReturn, reductionColumn = -1;
    private boolean intersectTrial, intersectExpanded;
    private CountGramSchmidt gram;
    private long checkpoints;
    private CountKernelSearch kernel;
    private CountLatticePotential potential;
    private CountLatticePotential.Workspace potentialWorkspace;
    private boolean deep, strengthened;
    private long alternative;
    private boolean enumerating;
    private AnytimeQueue recovery;
    private CountLatticeEnumeration enumeration;
    private int insertionFrom = -1, insertionTo;

    CountAffineLattice(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower,
                       BigInteger[] upper, PlanningBudget budget) {
        this(rows, lower, upper, budget, false);
    }

    CountAffineLattice(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower,
                       BigInteger[] upper, PlanningBudget budget, boolean lowerFirst) {
        this.rows = rows;
        this.lower = lower;
        this.upper = upper;
        this.budget = budget;
        this.lowerFirst = lowerFirst;
        complete = lower.length != upper.length;
    }

    boolean step() {
        if (complete) return true;
        budget.checkpoint();
        long before = budget.threadTicks();
        try {
            // The projection/enumeration owns its work. Forwarding a
            // child yield must not cost a search step or shift its next
            // deadline when the owner is resumed with smaller grants.
            if (phase != 4) charge();
            if (phase == 0) {
                prepare();
            } else if (phase == 1) {
                if (equation < equationLimit) {
                    if (intersectRow == null) {
                        int index = equation;
                        if (index >= exactEquations) index = exactEquations + Math.floorMod(index - exactEquations + faceAttempt, trialFaces);
                        var row = equations.get(index);
                        if (faceAttempt % 2 != 0) row = oppositeFaces.getOrDefault(row, row);
                        beginIntersection(row, index >= exactEquations);
                    } else intersectStep();
                } else if (basis.size() <= 1) {
                    interval();
                    return finish();
                } else {
                    beginGram(2);
                }
            } else if (phase == 2) {
                if (pivot < basis.size()) reduce();
                else {
                    closePotential();
                    phase = 3;
                }
            } else if (phase == 3) {
                nearest();
                if (counts != null) return finish();
                if (interiorKernel) beginKernel();
                else if (++attempt == (lowerFirst ? 1 : 9)) {
                    if (!lowerFirst && !strengthened) {
                        // Preserve the cheap ordinary LLL/nearest attempts.
                        // Only their failure admits a stronger retained pass.
                        strengthened = deep = true;
                        pivot = 1;
                        reductionColumn = -1;
                        attempt = 0;
                        phase = 2;
                    } else beginKernel();
                }
            } else if (phase == 7) {
                potentialStep();
            } else if (phase == 8) {
                nearest();
                alternative++; checkpoints++;
                if (counts != null || !hasAlternative()) return complete = true;
            } else if (phase == 5) {
                gramStep();
            } else if (phase == 6) {
                if (pivot < basis.size()) reduce();
                else {
                    point = nearestPoint();
                    pivot = 1;
                    reductionColumn = -1;
                    releaseFactors();
                    phase = 1;
                }
            } else if (recover()) return finish();
            return complete;
        } catch (LocalLimit | ExactRational.PrecisionLimit limit) {
            // Arithmetic/precision refusal is terminal, never a resumable
            // partially changed factorization or an infeasibility proof.
            return complete = true;
        } finally { work += charges.add(budget, before); }
    }

    private Map<ExactLinearProgram.RowKey, BigInteger> known;
    private Set<ExactLinearProgram.RowKey> used;
    private int scanning, scanned, free, weightedEquations;
    private boolean exactWeighted;

    // Scope is the caller's immutable model. Index a row at a time so a
    // large sparse instance can yield before we allocate a dense basis.
    private void prepare() {
        if (known == null) {
            long bytes = 256L + 224L * rows.size();
            if (!budget.tryReserve(bytes)) { complete = true; return; }
            memory = bytes;
            known = new HashMap<>();
            used = new HashSet<>();
        }
        if (scanning == 0) {
            if (scanned < lower.length) {
                int i = scanned++;
                if (upper[i] == null || lower[i].compareTo(upper[i]) > 0) complete = true;
                else if (!lower[i].equals(upper[i])) free++;
                return;
            }
            if (free == 0) { complete = true; return; }
            scanning++; scanned = 0;
        }
        if (scanned < rows.size()) {
            var row = rows.get(scanned++);
            if (scanning == 1) known.merge(row.key(), row.upper(), BigInteger::min);
            else indexEquation(row);
            return;
        }
        if (scanning == 2) {
            exactEquations = equations.size();
            exactWeighted = weightedEquations >= 2;
        }
        if (++scanning <= 4) { scanned = 0; return; }
        known = null; used = null;
        // This proposal targets coupled non-unit rows. Unit choices are
        // already represented directly by the grouped-domain engines.
        if (weightedEquations < 2) { complete = true; return; }
        long bytes;
        try {
            // Each basis coordinate is bounded to 512 bits. Reserve dense
            // reference and BigInteger storage plus scratch for transforms.
            // Gram factors are charged separately as rows are projected.
            long column = 192L * lower.length + 128L + 8L * ((lower.length + 63L) / 64);
            bytes = Math.addExact(8192L + 2048L * lower.length, Math.multiplyExact(column, free));
        } catch (ArithmeticException overflow) { complete = true; return; }
        if (!budget.tryReserve(bytes)) { complete = true; return; }
        memory += bytes;
        equationLimit = exactWeighted ? exactEquations : equations.size();
        reset();
    }

    private void indexEquation(ExactLinearProgram.Constraint row) {
        var terms = row.terms();
        if (terms.isEmpty()) {
            if (row.upper().signum() < 0) complete = true;
            return;
        }
        var key = row.key();
        if (used.contains(key)) return;
        boolean weighted = weighted(row);
        if (scanning > 2 && (terms.size() < 2 || !weighted)) return;
        if (scanning == 4) {
            for (var value : terms.values()) {
                charge();
                if (value.signum() >= 0) return;
            }
        } else {
            long bytes = 128L + 144L * terms.size();
            if (!budget.tryReserve(bytes)) { complete = true; return; }
            var opposite = new TreeMap<Integer, BigInteger>();
            try {
                for (var term : terms.entrySet()) {
                    charge();
                    opposite.put(term.getKey(), term.getValue().negate());
                }
                var reverseKey = new ExactLinearProgram.RowKey(opposite);
                var reverse = known.get(reverseKey);
                if (reverse == null) return;
                int gap = row.upper().compareTo(reverse.negate());
                if (gap < 0) { complete = true; return; }
                if (scanning == 2 ? gap != 0 : gap <= 0) return;
                if (scanning == 3)
                    oppositeFaces.put(row, new ExactLinearProgram.Constraint(opposite, reverse));
                used.add(reverseKey);
                memory += bytes;
                bytes = 0;
            } finally { budget.release(bytes); }
        }
        // Ranged and one-sided faces are only proposal restrictions.
        if (scanning > 2) trialFaces++;
        if (weighted) weightedEquations++;
        used.add(key);
        equations.add(row);
    }

    private static boolean weighted(ExactLinearProgram.Constraint row) {
        return row.terms().values().stream().anyMatch(v -> v.abs().compareTo(BigInteger.ONE) > 0);
    }

    private void reset() {
        closeRecovery();
        closePotential();
        deep = strengthened = false;
        insertionFrom = -1;
        basis.clear();
        supports.clear();
        releaseFactors();
        equation = attempt = exactEliminations = 0;
        intersectRow = null;
        intersectValues = null;
        gram = null;
        reductionColumn = -1;
        repairPoint = null;
        pivot = 1;
        point = lower.clone();
        for (int i = 0; i < lower.length; i++) if (!lower[i].equals(upper[i])) {
            var column = new BigInteger[lower.length];
            Arrays.fill(column, BigInteger.ZERO);
            column[i] = BigInteger.ONE;
            basis.add(column);
            var support = new long[(int) ((lower.length + 63L) / 64)];
            support[i >>> 6] = 1L << (i & 63);
            supports.add(support);
        }
        phase = 1;
    }

    private void beginIntersection(ExactLinearProgram.Constraint row, boolean trial) {
        intersectRow = row;
        intersectTrial = trial;
        intersectExpanded = false;
        intersectRhs = row.upper().subtract(dot(row, point));
        var values = new BigInteger[basis.size()];
        // Intersect a sparse equation with the current basis. A zero
        // coordinate contributes nothing, including on a shifted box.
        var mask = new long[(point.length + 63) >>> 6];
        for (int i : row.terms().keySet()) {
            charge();
            mask[i >>> 6] |= 1L << (i & 63);
        }
        for (int j = 0; j < values.length; j++) {
            var support = supports.get(j);
            var vector = basis.get(j);
            BigInteger sum = BigInteger.ZERO;
            for (int w = 0; w < mask.length; w++) {
                charge();
                for (long bits = mask[w] & support[w]; bits != 0; bits &= bits - 1) {
                    charge();
                    int i = (w << 6) + Long.numberOfTrailingZeros(bits);
                    sum = bounded(sum.add(row.terms().get(i).multiply(vector[i])));
                }
            }
            values[j] = sum;
        }
        int first = -1;
        for (int j = 0; j < values.length; j++)
            if (values[j].signum() != 0 && (first < 0 || values[j].abs().compareTo(values[first].abs()) < 0)) first = j;
        if (first < 0) {
            intersectRow = null;
            equation++;
            checkpoints++;
            if (trial ? intersectRhs.signum() < 0 : intersectRhs.signum() != 0) finish();
            return;
        }
        swapBasis(first, 0);
        var old = values[0];
        values[0] = values[first];
        values[first] = old;
        intersectValues = values;
        intersectColumn = 1;
    }

    private void intersectStep() {
        var values = intersectValues;
        if (intersectColumn < values.length) {
            int j = intersectColumn++;
            if (values[j].signum() == 0) return;
            // A unimodular two-column transformation: [a b] U = [gcd(a,b) 0].
            var a = values[0];
            var b = values[j];
            var bezout = bezout(a, b);
            var g = bezout[0];
            // These exact quotients are shared by every coordinate of the
            // same unimodular column transformation.
            var reducedA = a.divide(g);
            var reducedB = b.divide(g);
            var u = basis.get(0);
            var v = basis.get(j);
            var us = supports.get(0);
            var vs = supports.get(j);
            for (int word = 0; word < us.length; word++) {
                charge();
                long union = us[word] | vs[word], leftBits = 0, rightBits = 0;
                while (union != 0) {
                    charge();
                    int bit = Long.numberOfTrailingZeros(union), i = (word << 6) + bit;
                    union &= union - 1;
                    // Read both old coordinates before overwriting either row.
                    var left = bounded(u[i].multiply(bezout[1]).add(v[i].multiply(bezout[2])));
                    var right = bounded(v[i].multiply(reducedA).subtract(u[i].multiply(reducedB)));
                    u[i] = left;
                    v[i] = right;
                    if (left.signum() != 0) leftBits |= 1L << bit;
                    if (right.signum() != 0) rightBits |= 1L << bit;
                    intersectExpanded |= right.bitLength() > 128;
                }
                us[word] = leftBits;
                vs[word] = rightBits;
            }
            values[0] = g;
            values[j] = BigInteger.ZERO;
            return;
        }
        BigInteger rhs = intersectRhs;
        if (intersectTrial) {
            // Only values congruent to this prefix's integer lattice are
            // reachable. Use the nearest such value inside the inequality,
            // allowing surplus instead of requiring a possibly impossible face.
            var g = values[0].abs();
            rhs = rhs.subtract(rhs.mod(g));
        }
        var qr = rhs.divideAndRemainder(values[0]);
        if (qr[1].signum() != 0) {
            finish();
            return;
        }
        addMultiple(point, basis.remove(0), supports.remove(0), qr[0]);
        intersectRow = null;
        intersectValues = null;
        equation++;
        if (!intersectTrial) exactEliminations++;
        checkpoints++;
        // Exact Bezout substitutions can inflate an otherwise small integer
        // lattice before the final LLL stage. Reduce the intermediate basis
        // before these representatives exhaust the local precision allowance.
        if (intersectExpanded && basis.size() > 1) {
            pivot = 1;
            reductionColumn = -1;
            beginGram(6);
        }
    }

    private BigInteger[] bezout(BigInteger a, BigInteger b) {
        BigInteger r = a.abs(), next = b.abs(), s = BigInteger.ONE, ns = BigInteger.ZERO,
                t = BigInteger.ZERO, nt = BigInteger.ONE;
        while (next.signum() != 0) {
            charge();
            var qr = r.divideAndRemainder(next);
            r = next;
            next = qr[1];
            var value = s.subtract(qr[0].multiply(ns));
            s = ns;
            ns = value;
            value = t.subtract(qr[0].multiply(nt));
            t = nt;
            nt = value;
        }
        return new BigInteger[] { r, a.signum() < 0 ? s.negate() : s, b.signum() < 0 ? t.negate() : t };
    }

    private void retainFactors(long bytes) {
        if (!budget.tryReserve(bytes)) throw new LocalLimit();
        factorBytes += bytes;
    }

    private void releaseFactors() {
        gram = null;
        mu = null;
        norms = null;
        budget.release(factorBytes);
        factorBytes = 0;
        factorRows = 0;
    }

    private void beginGram(int continuation) {
        int rank = basis.size();
        // Array references and support bitsets are allocated together. The
        // projected rational payload only grows with the completed prefix.
        retainFactors(128L * rank + 10L * rank * rank);
        gram = new CountGramSchmidt(basis, supports, this::charge);
        mu = gram.mu();
        norms = gram.norms();
        gramReturn = continuation;
        phase = 5;
    }

    /** One complete projection is a checkpoint: the next turn never repeats it. */
    private void gramStep() {
        int before = gram.completedRows();
        // The Lovasz test and size reduction at k depend only on rows
        // 0..k. Project the suffix onto the already reduced basis instead
        // of rewriting every future projection on each adjacent swap.
        if (pivot < before) {
            reduce();
            return;
        }
        if (before == factorRows) {
            // A 2048-bit numerator and denominator plus object headers.
            retainFactors(768L * (before + 1));
            factorRows++;
        }
        boolean done = gram.step();
        if (gram.dependent()) throw new LocalLimit();
        checkpoints += gram.completedRows() - before;
        if (done) {
            gram = null;
            phase = gramReturn;
        }
    }

    private void reduce() {
        int k = pivot;
        if (reductionColumn == -1) reductionColumn = k - 1;
        while (reductionColumn >= 0) {
            int j = reductionColumn--;
            charge();
            BigInteger q = nearestInteger(mu[k][j]);
            if (q.signum() != 0) {
                subtractBasis(k, j, q);
                ExactRational multiple = ExactRational.of(q);
                for (int i = 0; i < j; i++) {
                    charge();
                    mu[k][i] = mu[k][i].subtract(multiple.multiply(mu[j][i]));
                }
                mu[k][j] = mu[k][j].subtract(multiple);
                if (gram != null) gram.changedFrom(k);
                checkpoints++;
            }
            // Reductions by columns before k-1 leave both the orthogonal
            // norms and mu[k][k-1] unchanged. Decide the swap now. If the
            // vector moves left, the next pivot reduces its shorter prefix.
            if (j == k - 1 && swapIfNeeded(k)) return;
            if (reductionColumn < 0) reductionColumn = -2;
            // Scan an already reduced prefix in one pass. Each coefficient
            // is still charged and at most one basis update happens per step.
            if (q.signum() != 0) return;
        }
        reductionColumn = -1;
        if (deep) {
            if (potentialWorkspace == null) potentialWorkspace = new CountLatticePotential.Workspace(norms, budget);
            potential = new CountLatticePotential(mu, norms, k, budget, potentialWorkspace);
            phase = 7;
        } else pivot++;
    }

    private boolean swapIfNeeded(int k) {
        ExactRational m = mu[k][k - 1];
        ExactRational square = m.multiply(m);
        if (norms[k].compareTo(LOVASZ.subtract(square).multiply(norms[k - 1])) >= 0) return false;
        swap(k, m, square);
        // Only a strict decrease in potential earns portfolio progress.
        checkpoints++;
        reductionColumn = -1;
        pivot = Math.max(1, k - 1);
        return true;
    }

    private void swap(int k) {
        ExactRational m = mu[k][k - 1];
        ExactRational square = m.multiply(m);
        swap(k, m, square);
    }

    private void swap(int k, ExactRational m, ExactRational square) {
        ExactRational combined = norms[k].add(square.multiply(norms[k - 1]));
        ExactRational next = m.multiply(norms[k - 1]).divide(combined);
        norms[k] = norms[k].multiply(norms[k - 1]).divide(combined);
        norms[k - 1] = combined;
        // The strict lower triangle is the only populated part. Exchange
        // its common prefixes in O(1) and clear the old coefficient that
        // would otherwise land on the diagonal.
        charge();
        ExactRational[] previous = mu[k - 1];
        mu[k - 1] = mu[k];
        mu[k] = previous;
        mu[k - 1][k - 1] = ExactRational.ZERO;
        mu[k][k - 1] = next;
        if (gram != null) gram.changedFrom(k - 1);
        int projected = gram == null ? basis.size() : gram.completedRows();
        for (int i = k + 1; i < projected; i++) {
            charge();
            var value = mu[i][k];
            mu[i][k] = mu[i][k - 1].subtract(m.multiply(value));
            mu[i][k - 1] = value.add(next.multiply(mu[i][k]));
        }
        swapBasis(k, k - 1);
    }

    private void swapBasis(int a, int b) {
        Collections.swap(basis, a, b);
        Collections.swap(supports, a, b);
    }

    private void subtractBasis(int target, int source, BigInteger q) {
        var u = basis.get(target);
        var v = basis.get(source);
        var us = supports.get(target);
        var vs = supports.get(source);
        for (int word = 0; word < vs.length; word++) {
            charge();
            long remaining = vs[word];
            // Outside the source support the target is unchanged. In
            // particular, cancellation must clear the target's support bit.
            while (remaining != 0) {
                charge();
                int bit = Long.numberOfTrailingZeros(remaining), i = (word << 6) + bit;
                remaining &= remaining - 1;
                u[i] = bounded(u[i].subtract(q.multiply(v[i])));
                if (u[i].signum() == 0) us[word] &= ~(1L << bit);
                else us[word] |= 1L << bit;
            }
        }
    }

    private void potentialStep() {
        if (insertionFrom >= 0) {
            // Adjacent factor updates are atomic, but a deep insertion can
            // yield between them. No scan sees its partially permuted basis.
            swap(insertionFrom--);
            if (insertionFrom == insertionTo) {
                insertionFrom = -1;
                pivot = Math.max(1, insertionTo);
                phase = 2;
                // Only the complete insertion has the certified potential
                // decrease; individual adjacent swaps need not improve it.
                checkpoints++;
            }
            return;
        }
        if (!potential.step()) return;
        boolean declined = potential.declined();
        int target = potential.insertion();
        potential.close();
        potential = null;
        if (declined) {
            deep = false;
            closePotential();
            beginKernel();
        } else if (target < 0) {
            pivot++;
            phase = 2;
        } else {
            insertionFrom = pivot;
            insertionTo = target;
        }
    }

    boolean recovering() { return recovery != null; }

    private void beginKernel() {
        phase = 4;
        recovery = new AnytimeQueue(budget);
        if (enumerating) recovery.add(CountLatticeEnumeration.class);
        recovery.add(CountKernelSearch.class);
    }

    // These two candidate generators share the immutable reduced basis.
    // Keep their cursors and charge actual service. Neither one's failure
    // can rule out a point in the other's domain.
    private boolean recover() {
        var ticket = recovery.select();
        if (ticket == null) return true;
        try (var turn = ticket.begin()) {
            if (ticket.key() == CountLatticeEnumeration.class) {
                if (enumeration == null) {
                    enumeration = new CountLatticeEnumeration(rows, lower, upper, repairPoint, basis, mu, norms, budget);
                    budget.note("count_affine_enum", "start; variables=" + lower.length + "; kernel=" + basis.size());
                }
                if (!enumeration.step()) return false;
                counts = enumeration.counts();
                budget.note("count_affine_enum", "done; witness=" + (counts != null) + "; work=" + enumeration.work() +
                        "; nodes=" + enumeration.progress());
                checkpoints += enumeration.progress(); enumeration.close(); enumeration = null;
            } else {
                if (kernel == null) {
                    kernel = new CountKernelSearch(rows, lower, upper, repairPoint, basis, mu, norms, budget);
                    if (interiorKernel) kernel.tryInterior();
                }
                if (!kernel.step()) return false;
                counts = kernel.counts();
                checkpoints += kernel.progress(); kernel.close(); kernel = null;
            }
            ticket.finish();
            if (counts == null) return false;
            closeRecovery();
            return true;
        }
    }

    private void closeRecovery() {
        if (enumeration != null) {
            checkpoints += enumeration.progress();
            enumeration.close();
            enumeration = null;
        }
        if (kernel != null) {
            checkpoints += kernel.progress();
            kernel.close();
            kernel = null;
        }
        recovery = null;
    }

    CountAffineLattice enumerateBox() {
        enumerating = true; return this;
    }

    private void closePotential() {
        if (potential != null) potential.close();
        potential = null;
        if (potentialWorkspace != null) potentialWorkspace.close();
        potentialWorkspace = null;
    }

    private void nearest() {
        var candidate = nearestPoint();
        if (valid(candidate)) counts = candidate;
        repairPoint = candidate;
    }

    private void addMultiple(BigInteger[] target, BigInteger[] source, long[] support, BigInteger q) {
        if (q.signum() == 0) return;
        for (int w = 0; w < support.length; w++) {
            charge();
            for (long bits = support[w]; bits != 0; bits &= bits - 1) {
                charge();
                int i = (w << 6) + Long.numberOfTrailingZeros(bits);
                target[i] = bounded(target[i].add(source[i].multiply(q)));
            }
        }
    }

    private BigInteger[] nearestPoint() {
        var candidate = point.clone();
        var residual = new ExactRational[point.length];
        for (int i = 0; i < residual.length; i++) {
            charge();
            // The general arm keeps its midpoint/interior trials, then the
            // lower corner. A short conditional turn goes straight to that
            // corner and kernel repair. Targets never restrict feasible counts.
            int fraction = phase == 8 ? alternativeFraction(i) : lowerFirst ? 0 : attempt == 0 ? 8 : attempt == 8 ? 0 : 2 + Math.floorMod(i * 7 + attempt * 5, 13);
            var target = ExactRational.of(lower[i]).add(new ExactRational(upper[i].subtract(lower[i]).multiply(BigInteger.valueOf(fraction)), BigInteger.valueOf(16)));
            if (targetHint != null && phase == 3) target = ExactRational.of(targetHint[i]);
            residual[i] = target.subtract(ExactRational.of(point[i]));
        }
        // LLL keeps mu and squared norms exact as columns are changed. Compute
        // projections from this factorization, avoiding another Gram-Schmidt
        // pass merely to reconstruct stale orthogonal vectors for rounding.
        var projection = new ExactRational[basis.size()];
        for (int j = 0; j < basis.size(); j++) {
            ExactRational value = ExactRational.ZERO;
            var support = supports.get(j);
            for (int word = 0; word < support.length; word++) {
                charge();
                long remaining = support[word];
                while (remaining != 0) {
                    charge();
                    int i = (word << 6) + Long.numberOfTrailingZeros(remaining);
                    remaining &= remaining - 1;
                    value = value.add(residual[i].multiply(ExactRational.of(basis.get(j)[i])));
                }
            }
            for (int i = 0; i < j; i++) {
                charge();
                value = value.subtract(mu[j][i].multiply(projection[i]));
            }
            projection[j] = value;
        }
        for (int j = basis.size() - 1; j >= 0; j--) {
            var q = nearestInteger(projection[j].divide(norms[j]));
            if (q.signum() == 0) continue;
            addMultiple(candidate, basis.get(j), supports.get(j), q);
            ExactRational multiple = null;
            for (int i = 0; i < j; i++) {
                charge();
                if (multiple == null) multiple = ExactRational.of(q);
                projection[i] = projection[i].subtract(multiple.multiply(mu[j][i]).multiply(norms[i]));
            }
        }
        return candidate;
    }

    private int alternativeFraction(int coordinate) {
        long mixed = 0x9e3779b97f4a7c15L * (coordinate + 1L) + 0xbf58476d1ce4e5b9L * (alternative + 1L);
        mixed = (mixed ^ (mixed >>> 30)) * 0xbf58476d1ce4e5b9L;
        mixed = (mixed ^ (mixed >>> 27)) * 0x94d049bb133111ebL;
        return (int) Long.remainderUnsigned(mixed ^ (mixed >>> 31), 17);
    }

    /**
     * Reuse the exact basis after a caller rejects a partial allocation. The
     * rejection is not a constraint: these are additional checked witnesses of
     * this same scope, and exhausting their target points proves nothing.
     */
    boolean nextCandidate() {
        if (counts == null || memory == 0 || basis.size() < 2 || mu == null || norms == null || !hasAlternative())
            return false;
        budget.checkpoint();
        counts = null;
        complete = false;
        phase = 8;
        budget.note("count_affine_alternative", "basis_reused; next=" + alternative + "; variables=" + lower.length);
        return true;
    }

    /** Extra target points for a caller's separately bounded, deferred retry. */
    private boolean hasAlternative() {
        // Alternative targets sample a sixteenth-grid. One sweep per
        // independent reduced direction; no request-dependent cut-off.
        return alternative < 17L * basis.size();
    }

    private void interval() {
        if (basis.isEmpty()) {
            if (valid(point)) counts = point.clone();
            return;
        }
        BigInteger lo = null, hi = null;
        var constraints = new ArrayList<>(rows);
        for (int i = 0; i < point.length; i++) {
            constraints.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), upper[i]));
            constraints.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE.negate()), lower[i].negate()));
        }
        for (var row : constraints) {
            BigInteger slope = dot(row, basis.get(0)), limit = row.upper().subtract(dot(row, point));
            if (slope.signum() == 0) {
                if (limit.signum() < 0) return;
            } else {
                var value = new ExactRational(limit, slope);
                if (slope.signum() > 0) hi = hi == null ? value.floor() : hi.min(value.floor());
                else lo = lo == null ? value.ceil() : lo.max(value.ceil());
            }
        }
        if (lo != null && hi != null && lo.compareTo(hi) > 0) return;
        BigInteger t = lo == null ? hi == null ? BigInteger.ZERO : hi.min(BigInteger.ZERO) : lo.max(BigInteger.ZERO);
        if (hi != null) t = t.min(hi);
        var candidate = point.clone();
        for (int i = 0; i < candidate.length; i++) {
            charge();
            candidate[i] = bounded(candidate[i].add(basis.get(0)[i].multiply(t)));
        }
        if (valid(candidate)) counts = candidate;
    }

    private boolean valid(BigInteger[] candidate) {
        for (int i = 0; i < candidate.length; i++) {
            charge();
            if (candidate[i].compareTo(lower[i]) < 0 || candidate[i].compareTo(upper[i]) > 0) return false;
        }
        for (var row : rows) if (dot(row, candidate).compareTo(row.upper()) > 0) return false;
        return true;
    }

    private BigInteger dot(ExactLinearProgram.Constraint row, BigInteger[] values) {
        BigInteger sum = BigInteger.ZERO;
        for (var term : row.terms().entrySet()) {
            charge();
            sum = bounded(sum.add(term.getValue().multiply(values[term.getKey()])));
        }
        return sum;
    }

    private static BigInteger nearestInteger(ExactRational value) {
        // floor(n/d + 1/2), including negative ties. Most LLL projections
        // are already reduced, so avoid constructing a second rational.
        BigInteger n = value.numerator(), d = value.denominator();
        if (n.signum() == 0 || d.equals(BigInteger.ONE)) return n;
        int half = n.abs().shiftLeft(1).compareTo(d);
        if (half < 0 || half == 0 && n.signum() < 0) return BigInteger.ZERO;
        BigInteger[] qr = n.divideAndRemainder(d);
        int cmp = qr[1].abs().shiftLeft(1).compareTo(d);
        if (n.signum() > 0) return cmp >= 0 ? qr[0].add(BigInteger.ONE) : qr[0];
        return cmp > 0 ? qr[0].subtract(BigInteger.ONE) : qr[0];
    }

    private static BigInteger bounded(BigInteger value) {
        if (value.bitLength() > 512) throw new LocalLimit();
        return value;
    }

    private void charge() {
        budget.check();
    }

    private boolean finish() {
        if (counts == null && equationLimit < equations.size() && memory > 0) {
            equationLimit = equations.size();
            reset();
            return false;
        }
        if (counts == null && trialFaces > 0 && memory > 0 && ++faceAttempt <= trialFaces) {
            reset();
            return false;
        }
        complete = true;
        if (!equations.isEmpty()) budget.note("count_affine_lattice", "witness=" + (counts != null) + "; variables=" + lower.length +
                "; equations=" + equations.size() + "; trial_faces=" + trialFaces + "; kernel=" + basis.size() + "; work=" + work);
        return true;
    }

    BigInteger[] counts() {
        return counts;
    }

    /** Scheduling evidence from two actual exact dimension reductions, not row count alone. */
    boolean hasCoupledElimination() {
        return exactEliminations >= 2;
    }
    boolean enumerating() { return enumeration != null || kernel != null; }
    long progress() { return checkpoints + (kernel == null ? 0 : kernel.progress()) +
            (enumeration == null ? 0 : enumeration.progress()); }

    @Override
    public void close() {
        closeRecovery();
        known = null; used = null;
        closePotential();
        releaseFactors();
        equations.clear(); oppositeFaces.clear();
        basis.clear(); supports.clear();
        point = repairPoint = intersectValues = null;
        budget.release(memory);
        memory = 0;
        complete = true;
    }

    private static final class LocalLimit extends RuntimeException {}
}
