// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.CountAllocationLayout.Declined;
import org.cgse.core.CountAllocationLayout.Group;
import org.cgse.core.CountAllocationLayout.Input;

/**
 * Candidate-only decomposition of bounded interchangeable allocations into
 * scalar subset sums. Every bin uses the same item weights and shares the
 * remaining item multiplicities. Closing one chosen decomposition is never a
 * proof about the original model. The complete candidate is checked exactly.
 */
final class CountGroupedPartition implements CountContinuation {
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();
    private static final int MAX_RANGE = 8_388_608;
    static final int MAX_CAPACITY = 64;
    private static final class Bin {
        final BigInteger low, high;
        final int[] variables;
        Bin(int[] variables, CountAllocationLayout.Interval range) {
            this.variables = variables;
            low = range.low;
            high = range.high;
        }
    }
    private record Chunk(int group, int quantity, int weight) {}
    private final List<ExactLinearProgram.Constraint> rows;
    private final BigInteger[] lower, upper;
    private final PlanningBudget budget;
    private final boolean wide;
    private final List<Group> groups;
    private final List<Bin> bins = new ArrayList<>();
    private final List<Chunk> chunks = new ArrayList<>();
    private BigInteger[] weights, candidate, counts;
    private BigInteger[] left;
    private int[] parent, used, itemOrder;
    private CountDiophantine scalar;
    private int[] scalarOrder;
    private long scalarMemory;
    private long[] reachable;
    private long[][] predecessorMasks;
    private long memory, tableMemory, work, until, maximumWork, prepareUntil, signatures;
    private int bin, attempt, chunk, word, cap, floor, selected = -1, verifyRow;
    private boolean complete, paused, complement, verifying;

    static CountGroupedPartition create(List<ExactLinearProgram.Constraint> rows, BigInteger[] low,
                                        BigInteger[] high, PlanningBudget budget, long quantum) {
        var input = CountAllocationLayout.inspect(rows, low, high, budget, quantum, false);
        return (CountGroupedPartition) CountAllocationLayout.offer(input, budget, quantum, true, false).search();
    }

    static CountGroupedPartition createMultiway(List<ExactLinearProgram.Constraint> rows, BigInteger[] low,
                                                BigInteger[] high, PlanningBudget budget, long quantum) {
        // A single scalar partition already has cheap retained exact paths.
        // Reserve the extra portfolio arm for coupled allocation partitions.
        var input = CountAllocationLayout.inspect(rows, low, high, budget, quantum, true);
        return (CountGroupedPartition) CountAllocationLayout.offer(input, budget, quantum, true, false).search();
    }

    boolean wide() { return wide; }

    static long allowance(long available) {
        return Math.min(4_194_304, available / 8);
    }

    static long workspace(int n, int rows, long entries) {
        return 4096L + 256L * n + 192L * rows + 256L * entries;
    }

    CountGroupedPartition(Input input, CountAllocationLayout layout, PlanningBudget budget, long bytes, long quantum) {
        this.rows = List.copyOf(input.rows());
        lower = input.low().clone(); upper = input.high().clone();
        this.budget = budget;
        memory = bytes;
        maximumWork = allowance(layout.available);
        prepareUntil = Math.min(CountPortfolioPolicy.MAX_QUANTUM, maximumWork / 8);
        work = budget.workSince(layout.started);
        groups = layout.groups;
        wide = layout.wideCapacity;
        var dimension = layout.dimensions.get(0);
        weights = dimension.toArray(BigInteger[]::new);
        for (var bin : layout.bins) bins.add(new Bin(bin.variables, bin.dimensions.get(dimension)));
        prepare();
        prepareUntil = Long.MAX_VALUE;
        until = CountContinuation.deadline(work, quantum, budget);
    }

    private void prepare() {
        // Predecessor choice must depend on the allocation structure, rather
        // than the order in which recipes or material rows were discovered.
        var order = new Integer[groups.size()];
        for (int g = 0; g < order.length; g++) { charge(); order[g] = g; }
        Arrays.sort(order, (a, b) -> {
            charge(); integer(weights[a], weights[b]);
            int cmp = weights[a].compareTo(weights[b]);
            return cmp != 0 ? cmp : groups.get(a).capacity.compareTo(groups.get(b).capacity);
        });
        itemOrder = Arrays.stream(order).mapToInt(Integer::intValue).toArray();
        bins.sort((a, b) -> {
            charge(); integer(a.low, b.low);
            int cmp = a.low.compareTo(b.low);
            if (cmp != 0) return cmp;
            if (a.high == null || b.high == null) return a.high == b.high ? 0 : a.high == null ? 1 : -1;
            integer(a.high, b.high);
            return a.high.compareTo(b.high);
        });
        left = new BigInteger[groups.size()]; used = new int[groups.size()];
        restart();
    }

    @Override public boolean step() {
        if (complete || paused) return true;
        budget.checkpoint();
        if (work >= maximumWork) return finish("local_limit");
        if (work >= until) { paused = true; return true; }
        try {
            charge();
            if (verifying) {
                var row = rows.get(verifyRow);
                var sum = BigInteger.ZERO;
                for (var term : row.terms().entrySet()) {
                    charge();
                    integer(term.getValue(), candidate[term.getKey()], sum);
                    sum = sum.add(term.getValue().multiply(candidate[term.getKey()]));
                }
                if (sum.compareTo(row.upper()) > 0) {
                    retry();
                    return complete;
                }
                if (++verifyRow < rows.size()) return false;
                counts = candidate;
                return finish("verified_candidate");
            }
            if (scalar != null) { stepScalar(); return complete; }
            if (reachable == null) { beginBin(); return complete; }
            if (selected >= 0) { recover(); return complete; }
            if (chunk == chunks.size()) { retry(); return complete; }
            var item = chunks.get(chunk);
            if (word < 0) { chunk++; word = reachable.length - 1; return false; }
            int source = word - (item.weight >>> 6), bits = item.weight & 63;
            long moved = source < 0 ? 0 : reachable[source] << bits;
            if (bits != 0 && source > 0) moved |= reachable[source - 1] >>> (64 - bits);
            if (word == reachable.length - 1) moved &= -1L >>> (63 - (cap & 63));
            long added = moved & ~reachable[word];
            reachable[word] |= moved;
            if (predecessorMasks != null) {
                // One ownership bit per newly reached value. Recover through
                // chunk masks later instead of writing a predecessor per bit.
                predecessorMasks[chunk][word] = added;
                signatures += Long.bitCount(added);
                long eligible = word < (floor >>> 6) ? 0 : word == (floor >>> 6) ? added & (-1L << (floor & 63)) : added;
                if (selected < 0 && eligible != 0) selected = (word << 6) + Long.numberOfTrailingZeros(eligible);
                word--;
                return false;
            }
            while (added != 0) {
                charge();
                int sum = (word << 6) + Long.numberOfTrailingZeros(added);
                parent[sum] = chunk + 1;
                signatures++;
                if (sum >= floor && selected < 0) selected = sum;
                added &= added - 1;
            }
            word--;
            return false;
        } catch (Declined ignored) { return finish("range_declined"); }
    }

    private void beginBin() {
        Bin target = bins.get((bin + attempt) % bins.size());
        if (bin == bins.size() - 1) {
            for (int g = 0; g < groups.size(); g++) {
                charge();
                candidate[target.variables[g]] = lower[target.variables[g]].add(left[g]);
            }
            verifying = true; verifyRow = 0;
            return;
        }
        var total = BigInteger.ZERO;
        for (int g = 0; g < groups.size(); g++) {
            charge();
            integer(total, weights[g]);
            total = total.add(weights[g].multiply(left[g]));
        }
        var lo = target.low;
        var hi = target.high == null ? total : target.high.min(total);
        var otherLow = BigInteger.ZERO; var otherHigh = BigInteger.ZERO;
        for (int k = bin + 1; k < bins.size(); k++) {
            charge();
            Bin next = bins.get((k + attempt) % bins.size());
            otherLow = otherLow.add(next.low);
            otherHigh = otherHigh.add(next.high == null ? total : next.high);
        }
        lo = lo.max(total.subtract(otherHigh)); hi = hi.min(total.subtract(otherLow));
        if (lo.compareTo(hi) > 0) { retry(); return; }
        if (wide) { beginScalar(lo, hi); return; }
        complement = total.subtract(lo).compareTo(hi) < 0;
        if (complement) { var saved = lo; lo = total.subtract(hi); hi = total.subtract(saved); }
        if (hi.compareTo(BigInteger.valueOf(MAX_RANGE)) > 0) throw new Declined();
        floor = lo.intValueExact(); cap = hi.intValueExact();
        chunks.clear();
        for (int i = 0; i < groups.size(); i++) {
            // Explore bin order before changing predecessor order as well.
            // Rotating both together repeatedly misses distinct allocations.
            int g = itemOrder[(i + attempt / bins.size()) % groups.size()], remaining = left[g].intValueExact();
            for (int size = 1; remaining > 0; size *= 2) {
                charge();
                int take = Math.min(size, remaining); remaining -= take;
                var weight = weights[g].multiply(BigInteger.valueOf(take));
                if (weight.compareTo(BigInteger.valueOf(cap)) <= 0) chunks.add(new Chunk(g, take, weight.intValueExact()));
            }
        }
        int words = (cap >>> 6) + 1;
        long maskBytes = 128L + 8L * words + chunks.size() * (32L + 8L * words);
        boolean masks = groups.size() >= 32 && cap >= 65536 && maskBytes <= budget.availableBytes() / 4;
        long bytes = masks ? maskBytes : 64L + 4L * (cap + 1L) + 8L * words;
        if (bytes > budget.availableBytes() / 4 || !budget.tryReserve(bytes)) throw new Declined();
        tableMemory = bytes;
        if (masks) predecessorMasks = new long[chunks.size()][words];
        else parent = new int[cap + 1];
        reachable = new long[words]; reachable[0] = 1;
        chunk = 0; word = reachable.length - 1; selected = floor == 0 ? 0 : -1;
    }

    private void recover() {
        Arrays.fill(used, 0);
        for (int sum = selected; sum > 0;) {
            charge();
            int id;
            if (predecessorMasks == null) id = parent[sum] - 1;
            else {
                id = Math.min(chunk, chunks.size() - 1);
                while (id >= 0 && (predecessorMasks[id][sum >>> 6] & (1L << (sum & 63))) == 0) { charge(); id--; }
            }
            if (id < 0 || id >= chunks.size()) throw new IllegalStateException("Invalid grouped partition predecessor");
            Chunk item = chunks.get(id);
            used[item.group] += item.quantity;
            sum -= item.weight;
        }
        Bin target = bins.get((bin + attempt) % bins.size());
        for (int g = 0; g < groups.size(); g++) {
            charge();
            int remaining = left[g].intValueExact();
            int value = complement ? remaining - used[g] : used[g];
            if (value < 0 || value > remaining) throw new IllegalStateException("Reused partition stock");
            candidate[target.variables[g]] = lower[target.variables[g]].add(BigInteger.valueOf(value));
            left[g] = left[g].subtract(BigInteger.valueOf(value));
        }
        clearTable(); bin++;
    }

    private void beginScalar(BigInteger lo, BigInteger hi) {
        long bytes = 2048L + 1024L * groups.size();
        if (!budget.tryReserve(bytes)) throw new Declined();
        scalarMemory = bytes;
        scalarOrder = new int[groups.size()];
        var low = new BigInteger[groups.size()];
        var high = new BigInteger[groups.size()];
        var positive = new LinkedHashMap<Integer, BigInteger>();
        var negative = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < groups.size(); i++) {
            charge();
            int g = itemOrder[(i + attempt / bins.size()) % groups.size()];
            scalarOrder[i] = g;
            low[i] = BigInteger.ZERO; high[i] = left[g];
            positive.put(i, weights[g]); negative.put(i, weights[g].negate());
        }
        // The interval includes all other bins' remaining demands. This trial
        // still chooses only one distribution; failure is never a global cut.
        scalar = new CountDiophantine(List.of(new ExactLinearProgram.Constraint(positive, hi),
                new ExactLinearProgram.Constraint(negative, lo.negate())), low, high, budget, 4096).retained();
    }

    private void stepScalar() {
        long before = budget.threadTicks(), previousWork = work;
        try {
            if (!scalar.step()) return;
            if (scalar.paused()) {
                scalar.resume(Math.max(1, Math.min(4096, maximumWork - work)));
                return;
            }
            var values = scalar.counts();
            if (values == null) { retry(); return; }
            Bin target = bins.get((bin + attempt) % bins.size());
            for (int i = 0; i < values.length; i++) {
                budget.check();
                int g = scalarOrder[i];
                if (values[i].signum() < 0 || values[i].compareTo(left[g]) > 0)
                    throw new IllegalStateException("Reused scalar allocation stock");
                candidate[target.variables[g]] = lower[target.variables[g]].add(values[i]);
                left[g] = left[g].subtract(values[i]);
            }
            signatures++;
            clearTable(); bin++;
        } finally { work = previousWork + charges.add(budget, before); }
    }

    private void retry() {
        clearTable();
        if (++attempt >= 4) { finish("decompositions_unresolved"); return; }
        restart();
    }
    private void restart() {
        candidate = lower.clone();
        for (int i = 0; i < left.length; i++) { charge(); left[i] = groups.get(i).capacity; }
        bin = 0; verifying = false;
    }
    private boolean finish(String reason) {
        complete = true; paused = false;
        candidate = null;
        budget.note("count_grouped_partition", reason + "; groups=" + groups.size() + "; bins=" + bins.size() +
                "; attempts=" + Math.min(4, attempt + 1) + "; scalar=" + wide + "; work=" + work);
        clearTable();
        return true;
    }
    private void charge() {
        if (work >= prepareUntil) throw new Declined();
        budget.check(); work++;
    }
    private void integer(BigInteger... values) {
        if (work >= prepareUntil) throw new Declined();
        int bits = 0;
        for (var value : values) bits = Math.max(bits, value.bitLength());
        long units = Math.max(1, (bits + 63L) / 64);
        budget.charge(units); work += units;
    }
    private void clearTable() {
        if (scalar != null) { scalar.close(); scalar = null; }
        scalarOrder = null;
        budget.release(scalarMemory); scalarMemory = 0;
        reachable = null; parent = null; predecessorMasks = null; chunks.clear();
        budget.release(tableMemory); tableMemory = 0;
    }
    @Override public boolean paused() { return paused; }
    @Override public void resume(long quantum) {
        if (complete) throw new IllegalStateException("Completed partition search");
        until = CountContinuation.deadline(work, quantum, budget); paused = false;
    }
    @Override public BigInteger[] counts() { return complete && counts != null ? counts.clone() : null; }
    @Override public boolean matches(List<ExactLinearProgram.Constraint> other, BigInteger[] low, BigInteger[] high) {
        return rows.equals(other) && Arrays.equals(lower, low) && Arrays.equals(upper, high);
    }
    @Override public long work() { return work; }
    @Override public long progress() { return signatures; }
    @Override public void close() { clearTable(); budget.release(memory); memory = 0; }
}
