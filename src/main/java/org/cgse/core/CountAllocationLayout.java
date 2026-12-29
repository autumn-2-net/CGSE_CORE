// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Shift and classify a disjoint allocation matrix once per offered domain.
 * The scalar table and multi-resource lattice share this temporary layout.
 * A group can be filled to capacity to propose counts, never to prove a
 * restriction. Both owners replay every original row before publication.
 */
final class CountAllocationLayout {
    static final int MAX_ACTIVE_COLUMNS = 512;
    private static final int MAX_BINS = 8;

    // A synchronous admission handoff only. A retained engine owns its domain
    // copies and never uses this borrowed view across a suspension.
    record Input(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                 int active, long entries, boolean multiway, boolean scalar) {}

    static boolean affordable(PlanningBudget budget) {
        // Vector search owns the larger of the two request shares.
        return CountVectorPartition.allowance(budget.remainingWork()) >= CountPortfolioPolicy.MIN_QUANTUM;
    }

    static Input inspect(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                         PlanningBudget budget, long quantum, boolean multiway) {
        if (low.length < 4 || low.length != high.length || rows.size() > 2048 ||
                quantum <= 0 || !affordable(budget)) return null;
        // Both consumers must reserve their workspace under the same
        // memory share. An empty matrix is a lower bound before any scan.
        long room = budget.availableBytes() / 8;
        if (CountGroupedPartition.workspace(low.length, rows.size(), 0) > room) return null;
        // prepare() substitutes fixed coordinates before building groups.
        // Preserve the raw indexing guard and count live group coordinates separately.
        if (low.length > MAX_ACTIVE_COLUMNS && !CountModelViews.admissible(low.length, rows.size(), 0, budget)) return null;
        int active = 0;
        for (int i = 0; i < low.length; i++) {
            budget.check();
            if (low[i].bitLength() > 1024 || (high[i] == null ? !multiway :
                    high[i].bitLength() > 1024 || high[i].compareTo(low[i]) < 0)) return null;
            if (low[i].equals(high[i])) continue;
            if (++active > MAX_ACTIVE_COLUMNS) return null;
            if (!multiway && high[i].subtract(low[i]).compareTo(
                    BigInteger.valueOf(CountGroupedPartition.MAX_CAPACITY)) > 0) return null;
        }
        long entries = 0;
        int possibleGroups = 0;
        for (var row : rows) {
            budget.check();
            entries += row.terms().size();
            if (entries > 32768) return null;
            if (possibleGroups < 2 && capacityRow(row, low, high, multiway ? 3 : 2, budget)) possibleGroups++;
        }
        return new Input(rows, low, high, active, entries, multiway, possibleGroups >= 2);
    }

    // prepare() removes constants and zero coefficients. Count the same
    // live entries here so those terms cannot hide a uniform capacity row.
    private static boolean capacityRow(ExactLinearProgram.Constraint row, BigInteger[] low,
                                       BigInteger[] high, int minimum, PlanningBudget budget) {
        if (row.terms().size() < minimum) return false;
        BigInteger coefficient = null;
        int count = 0, scanned = 0;
        for (var term : row.terms().entrySet()) {
            // The row check covers the old bounded scan. Charge any extra
            // entries inspected to look through fixed terms.
            if (++scanned > MAX_BINS) budget.operation(PlanningBudget.Operation.SCAN, 0);
            int id = term.getKey();
            if (id < 0 || id >= low.length) return false;
            var a = term.getValue();
            if (a.signum() == 0 || low[id].equals(high[id])) continue;
            if (a.signum() < 0 || ++count > MAX_BINS || coefficient != null && !coefficient.equals(a)) return false;
            coefficient = a;
        }
        return count >= minimum;
    }

    static final class Group {
        final int[] variables;
        final BigInteger capacity;
        Group(int[] variables, BigInteger capacity) {
            this.variables = variables;
            this.capacity = capacity;
        }
    }

    static final class Interval {
        BigInteger low = BigInteger.ZERO, high;
    }

    static final class Bin {
        final int[] variables;
        final Set<Integer> members;
        final Map<List<BigInteger>, Interval> dimensions = new LinkedHashMap<>();
        BigInteger[] target;
        Bin(int[] variables, Set<Integer> members) {
            this.variables = variables;
            this.members = members;
        }
    }

    static final class Declined extends RuntimeException {
        Declined() { super(null, null, false, false); }
    }

    final List<Group> groups = new ArrayList<>();
    final List<Bin> bins = new ArrayList<>();
    List<List<BigInteger>> dimensions;
    boolean wideCapacity;
    private boolean aliases;
    private final PlanningBudget budget;
    final long started, available;
    private final long window;

    record Offer(CountContinuation search, long pendingBytes) {
        static final Offer DECLINED = new Offer(null, 0);
    }

    /** The input is borrowed only for this synchronous handoff. The
     * resulting owner retains its own row order and coordinate bounds. */
    static Offer offer(Input input, PlanningBudget budget, long quantum, boolean scalar, boolean vector) {
        if (input == null) return Offer.DECLINED;
        int n = input.low().length, m = input.rows().size();
        long terms = input.entries(), room = budget.availableBytes() / 8;
        long table = CountGroupedPartition.workspace(n, m, terms);
        long coupled = CountVectorPartition.workspace(n, m, terms);
        long available = budget.remainingWork();
        scalar &= input.scalar() && CountGroupedPartition.allowance(available) >= CountPortfolioPolicy.MIN_QUANTUM;
        // Every paid candidate needs a model scan, a first allocation, and
        // an exact replay. Reject an unaffordable start before copying rows.
        vector &= input.active() >= 8 && input.active() <= CountVectorPartition.MAX_ACTIVE_COLUMNS &&
                Math.max(CountPortfolioPolicy.MIN_QUANTUM, 2 * (terms + m + input.active())) <=
                        CountVectorPartition.allowance(available);
        if (!scalar && !vector) return Offer.DECLINED;
        long bytes = scalar ? table : coupled;
        if (bytes > room || !budget.tryReserveSpare(bytes)) return new Offer(null, bytes);
        // If only the table fits, remember the coupled workspace until we
        // have classified the layout. An admission race is not a rejection.
        long deferred = vector && coupled > room ? coupled : 0;
        CountContinuation result = null;
        try {
            var layout = new CountAllocationLayout(budget, vector && deferred == 0);
            layout.prepare(input);
            if (layout.dimensions.size() == 1) {
                if (!scalar || input.multiway() && layout.bins.size() < 3 && !layout.aliases ||
                        layout.wideCapacity && layout.groups.size() > 256) return Offer.DECLINED;
                result = new CountGroupedPartition(input, layout, budget, bytes, quantum);
            } else if (vector && layout.groups.size() >= 4 && layout.groups.size() <= 128 &&
                    layout.dimensions.size() <= 10) {
                // Residual identities currently encode each count as an int.
                for (var group : layout.groups) if (group.capacity.bitLength() > 30) return Offer.DECLINED;
                if (deferred != 0 || coupled > bytes && !budget.tryReserveSpare(coupled - bytes))
                    return new Offer(null, coupled);
                bytes = coupled;
                result = new CountVectorPartition(input, layout, budget, bytes, quantum);
            }
            return result == null ? Offer.DECLINED : new Offer(result, 0);
        } catch (Declined ignored) {
            return deferred == 0 ? Offer.DECLINED : new Offer(null, deferred);
        } finally {
            if (result == null) budget.release(bytes);
        }
    }

    private CountAllocationLayout(PlanningBudget budget, boolean vector) {
        this.budget = budget;
        started = budget.threadTicks();
        available = budget.remainingWork();
        window = Math.min(CountPortfolioPolicy.MAX_QUANTUM, available / (vector ? 8 : 64));
    }

    private void prepare(Input input) {
        var rows = input.rows();
        var lower = input.low();
        var upper = input.high();
        int unassigned = input.active();
        var reduced = new ArrayList<ExactLinearProgram.Constraint>();
        int[] owner = new int[lower.length]; Arrays.fill(owner, -1);
        for (var row : rows) {
            prepareCheck();
            if (row.upper().bitLength() > 1024) throw new Declined();
            var rhs = row.upper(); var terms = new TreeMap<Integer, BigInteger>();
            for (var term : row.terms().entrySet()) {
                prepareCheck(); int id = term.getKey(); var a = term.getValue();
                if (id < 0 || id >= lower.length || a.bitLength() > 1024) throw new Declined();
                if (a.signum() != 0 && lower[id].signum() != 0) {
                    integer(a, lower[id], rhs); rhs = rhs.subtract(a.multiply(lower[id]));
                }
                if (a.signum() != 0 && !lower[id].equals(upper[id])) terms.put(id, a);
            }
            if (terms.isEmpty()) { if (rhs.signum() < 0) throw new Declined(); }
            else reduced.add(new ExactLinearProgram.Constraint(terms, rhs));
        }
        // In nonnegative coordinates a uniform capacity row bounds each
        // member by floor(rhs / a), even without a declared endpoint. Prefer
        // exact declared widths, then fill any holes from disjoint loose rows.
        var loose = new ArrayList<Group>();
        for (var row : reduced) {
            prepareCheck();
            if (row.terms().size() < 2 || row.terms().size() > MAX_BINS) continue;
            var a = row.terms().values().iterator().next();
            if (a.signum() <= 0 || row.upper().signum() <= 0) continue;
            var capacity = row.upper().divide(a);
            if (capacity.signum() == 0) continue;
            boolean valid = true, exact = true;
            for (var term : row.terms().entrySet()) {
                prepareCheck(); int id = term.getKey();
                int cmp = upper[id] == null ? 1 : upper[id].subtract(lower[id]).compareTo(capacity);
                valid &= owner[id] < 0 && term.getValue().equals(a) && cmp >= 0;
                exact &= cmp == 0;
            }
            if (!valid) continue;
            var group = new Group(row.terms().keySet().stream().mapToInt(Integer::intValue).toArray(), capacity);
            if (exact) unassigned -= claim(group, owner);
            else loose.add(group);
        }
        pending: for (var group : loose) {
            if (unassigned == 0) break;
            for (int id : group.variables) {
                prepareCheck();
                if (owner[id] >= 0) continue pending;
            }
            unassigned -= claim(group, owner);
        }
        if (unassigned != 0 || groups.size() < 2) throw new Declined();
        var used = new BitSet(lower.length);
        for (var row : reduced) {
            prepareCheck();
            if (row.terms().size() == 1) continue;
            int first = owner[row.terms().keySet().iterator().next()];
            var a = row.terms().values().iterator().next();
            boolean uniform = row.terms().size() == groups.get(first).variables.length;
            var gcd = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) {
                prepareCheck(); uniform &= owner[term.getKey()] == first && term.getValue().equals(a);
                if (term.getValue().signum() != a.signum()) throw new Declined();
                integer(gcd, term.getValue()); gcd = gcd.gcd(term.getValue().abs());
            }
            if (uniform) continue;
            if (row.terms().size() < groups.size()) throw new Declined();
            var vector = new BigInteger[groups.size()]; var variables = new int[groups.size()];
            Arrays.fill(variables, -1);
            for (var term : row.terms().entrySet()) {
                prepareCheck(); int g = owner[term.getKey()];
                // In shifted coordinates each member can hold the full
                // group capacity. Equal columns in the same bin can put
                // all increments on the first member. Side conditions
                // are still checked on the original candidate.
                if (variables[g] >= 0) {
                    if (!term.getValue().equals(row.terms().get(variables[g]))) throw new Declined();
                    aliases = true;
                    continue;
                }
                variables[g] = term.getKey(); vector[g] = term.getValue().abs().divide(gcd);
            }
            Bin target = null;
            for (var existing : bins) if (existing.members.equals(row.terms().keySet())) { target = existing; break; }
            if (target == null) {
                if (bins.size() == MAX_BINS) throw new Declined();
                for (int id : variables) if (id < 0) throw new Declined();
                for (int id : row.terms().keySet()) {
                    if (used.get(id)) throw new Declined();
                    used.set(id);
                }
                target = new Bin(variables, row.terms().keySet());
                bins.add(target);
            }
            var interval = target.dimensions.computeIfAbsent(List.of(vector), ignored -> new Interval());
            var bound = IntegerBounds.floor(row.upper(), gcd);
            if (a.signum() > 0) interval.high = interval.high == null ? bound : interval.high.min(bound);
            else interval.low = interval.low.max(bound.negate());
        }
        if (bins.size() < 2) throw new Declined();
        dimensions = new ArrayList<>(bins.get(0).dimensions.keySet());

        for (var target : bins) if (!target.dimensions.keySet().equals(bins.get(0).dimensions.keySet())) throw new Declined();
        for (var group : groups) {
            prepareCheck();
            for (int id : group.variables) if (!used.get(id)) throw new Declined();
        }
    }

    private int claim(Group group, int[] owner) {
        for (int id : group.variables) owner[id] = groups.size();
        groups.add(group);
        wideCapacity |= group.capacity.compareTo(BigInteger.valueOf(CountGroupedPartition.MAX_CAPACITY)) > 0;
        return group.variables.length;
    }

    void prepareCheck() {
        budget.check(); if (budget.workSince(started) > window) throw new Declined();
    }
    private void integer(BigInteger... values) {
        int bits = 1; for (var value : values) bits = Math.max(bits, value.bitLength());
        budget.operation(PlanningBudget.Operation.INTEGER, bits);
    }
}
