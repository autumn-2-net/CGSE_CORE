// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Branch on disagreements between independently priced binary covers.
 * Split a column's cost across all priced demands it covers. Even if
 * those demands share variables, their minima can be added because each
 * real selection pays at least that sum. The union of the individual
 * minimizers can violate a side constraint or overspend. Such a conflict is a
 * branching hint. Only an exact bound or an exhausted tree excludes a node.
 */
final class CountCoverSearch implements CountCursor.Proving {
    private record Term(int variable, int weight) {}
    private record Row(int id, List<Term> terms, int limit, boolean exclusive) {}
    private record Link(Row row, int weight) {}
    private record Member(int group, long bit) {}
    private record Group(int row, int[] variables, CountCoverPrice solver) {}

    private final PlanningBudget budget;
    private final List<ExactLinearProgram.Constraint> original;
    private final BigInteger[] lower;
    private final List<Row> sideRows = new ArrayList<>();
    private final List<Group> groups = new ArrayList<>();
    private final List<List<Link>> incident = new ArrayList<>();
    private final List<List<Link>> side = new ArrayList<>();
    private final List<List<Member>> members = new ArrayList<>();
    private final List<Integer> shared = new ArrayList<>();
    private int[] costs, removed, choices, start;
    private final BitSet free = new BitSet(), taken = new BitSet(), proposal = new BitSet();
    private Row price;
    private long[] masks, projected;
    private int[] rhs, trial;
    private int depth, trail;
    private long priceLeft, memory, nodes, prunes;
    private boolean infeasible, complete;
    private BigInteger[] counts;
    private Preparation preparation;

    static CountCoverSearch create(List<ExactLinearProgram.Constraint> original, BigInteger[] low,
                                   BigInteger[] high, PlanningBudget budget) {
        if (budget.proofJournal() != null || original.size() < 3 || low.length != high.length) return null;
        return new CountCoverSearch(original, low, high, budget);
    }

    private CountCoverSearch(List<ExactLinearProgram.Constraint> original, BigInteger[] low,
                             BigInteger[] high, PlanningBudget budget) {
        this.budget = budget;
        this.original = original;
        lower = low;
        preparation = new Preparation(high);
    }

    private void scan() { budget.operation(PlanningBudget.Operation.SCAN, 1); }

    /** Build only on this search's turns. A declined table leaves both
     * result fields empty for the other integer strategies. */
    private final class Preparation {
        private enum Stage { SIZE, COLUMNS, ROWS, PRICE, REDUCE, GROUPS, SIDE, LINKS }
        private Stage stage = Stage.SIZE;
        private final BigInteger[] high;
        private final List<Row> rows = new ArrayList<>();
        private final NavigableMap<Integer, Deque<Row>> bySize = new TreeMap<>();
        private final Deque<Row> covers = new ArrayDeque<>();
        private final BitSet priced = new BitSet();
        private long entries, total;
        private int index, column, sign, smallest;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private BigInteger limit;
        private List<Term> active;
        private Row row;
        private boolean privateTerm, dropping;
        private int[] uses, local;
        private long[] excluded;
        private GroupBuild group;

        Preparation(BigInteger[] high) { this.high = high; }

        void step() {
            switch (stage) {
                case SIZE -> {
                    scan();
                    entries += original.get(index++).terms().size();
                    if (index == original.size()) allocate();
                }
                case COLUMNS -> {
                    if (index == lower.length) { index = 0; stage = Stage.ROWS; return; }
                    scan();
                    var lo = lower[index];
                    var hi = high[index];
                    if (lo == null || hi == null || hi.compareTo(lo) < 0 || hi.subtract(lo).compareTo(BigInteger.ONE) > 0) {
                        complete = true;
                        return;
                    }
                    if (!lo.equals(hi)) free.set(index);
                    incident.add(new ArrayList<>());
                    members.add(new ArrayList<>());
                    side.add(new ArrayList<>());
                    index++;
                }
                case ROWS -> readRow();
                case PRICE -> {
                    scan();
                    var term = price.terms.get(index++);
                    costs[term.variable] = term.weight;
                    if (index == price.terms.size()) {
                        priced.set(price.id);
                        stage = Stage.REDUCE;
                        index = 0;
                    }
                }
                case REDUCE -> reduce();
                case GROUPS -> {
                    if (group == null) {
                        if (covers.isEmpty()) { stage = Stage.SIDE; index = 0; return; }
                        group = new GroupBuild(covers.removeFirst());
                    }
                    if (group.step()) group = null;
                }
                case SIDE -> {
                    scan();
                    Row source = rows.get(index);
                    rhs[index] = source.limit;
                    if (!priced.get(index)) sideRows.add(source);
                    if (++index == rows.size()) { index = column = 0; stage = Stage.LINKS; }
                }
                case LINKS -> {
                    var links = incident.get(index);
                    scan();
                    if (column < links.size()) {
                        Link link = links.get(column++);
                        if (!priced.get(link.row.id)) side.get(index).add(link);
                    } else {
                        if (uses[index] > 1) shared.add(index);
                        column = 0;
                        if (++index == lower.length) preparation = null;
                    }
                }
            }
        }

        private void allocate() {
            int n = lower.length;
            long base = 4096L + 384L * n + 1024L * original.size();
            if (!CountModelViews.admissible(n, original.size(), entries, budget) ||
                    entries > (Long.MAX_VALUE - base) / 256 || !budget.tryReserve(base + 256L * entries)) {
                complete = true;
                return;
            }
            memory = base + 256L * entries;
            costs = new int[n];
            removed = new int[n];
            choices = new int[n];
            start = new int[n];
            uses = new int[n];
            index = 0;
            stage = Stage.COLUMNS;
        }

        private void readRow() {
            if (row != null) {
                scan();
                Term t = row.terms.get(column++);
                incident.get(t.variable).add(new Link(row, t.weight));
                if (sign < 0 && row.terms.size() <= Long.SIZE) uses[t.variable]++;
                if (column == row.terms.size()) row = null;
            } else if (terms == null) {
                if (index == original.size()) {
                    if (price == null || bySize.isEmpty()) { complete = true; return; }
                    index = 0;
                    stage = Stage.PRICE;
                    return;
                }
                budget.charge(1);
                var source = original.get(index++);
                limit = source.upper();
                terms = source.terms().entrySet().iterator();
                active = new ArrayList<>();
                sign = 0;
                total = 0;
                smallest = Integer.MAX_VALUE;
            } else if (terms.hasNext()) {
                budget.charge(1);
                var term = terms.next();
                int i = term.getKey();
                var a = term.getValue();
                limit = limit.subtract(a.multiply(lower[i]));
                if (!free.get(i) || a.signum() == 0) return;
                if (a.abs().bitLength() > 31 || sign != 0 && a.signum() != sign) { complete = true; return; }
                sign = a.signum();
                int weight = a.intValue();
                total += Math.abs(weight);
                if (total > Integer.MAX_VALUE) { complete = true; return; }
                smallest = Math.min(smallest, Math.abs(weight));
                active.add(new Term(i, weight));
            } else {
                terms = null;
                if (limit.compareTo(BigInteger.valueOf(sign > 0 ? total : 0)) >= 0) return;
                if (limit.compareTo(BigInteger.valueOf(sign < 0 ? -total : 0)) < 0) { complete = true; return; }
                int bound = limit.intValueExact();
                row = new Row(rows.size(), active, bound, sign > 0 && 2L * smallest > bound);
                column = 0;
                rows.add(row);
                // Wider covers remain exact side constraints. The price
                // problem alone is restricted to a single machine word.
                if (sign < 0) {
                    if (active.size() <= Long.SIZE)
                        bySize.computeIfAbsent(active.size(), k -> new ArrayDeque<>()).addLast(row);
                } else if (!row.exclusive && (price == null || active.size() > price.terms.size())) price = row;
            }
        }

        // Reverse stable order of arity, then restore it for splitting prices.
        private void reduce() {
            if (row == null) {
                if (bySize.isEmpty()) {
                    if (covers.size() < 2) { complete = true; return; }
                    local = new int[lower.length];
                    excluded = new long[rows.size()];
                    masks = new long[covers.size()];
                    projected = new long[covers.size()];
                    rhs = new int[rows.size()];
                    trial = new int[rows.size()];
                    stage = Stage.GROUPS;
                    return;
                }
                var bucket = bySize.lastEntry();
                row = bucket.getValue().removeLast();
                if (bucket.getValue().isEmpty()) bySize.remove(bucket.getKey());
                privateTerm = dropping = false;
                column = 0;
            }
            var variable = row.terms.get(column++).variable;
            if (dropping) {
                scan();
                uses[variable]--;
            } else {
                budget.charge(1);
                privateTerm |= uses[variable] == 1;
            }
            if (column < row.terms.size()) return;
            if (!dropping && !privateTerm) { dropping = true; column = 0; return; }
            if (privateTerm) covers.addFirst(row);
            row = null;
        }

        /** Split each column's remainder in row order. The original
         * comparator and stable ties determine the witness bit positions. */
        private final class GroupBuild {
            private final Row source;
            private final int size, at = groups.size();
            private final int[] variables, weights, prices;
            private final long[] conflicts;
            private final List<Term> sorted = new ArrayList<>();
            private int begin, end, pass, position, link;
            private Term inserting;

            GroupBuild(Row source) {
                this.source = source;
                size = source.terms.size();
                variables = new int[size];
                weights = new int[size];
                prices = new int[size];
                conflicts = new long[size];
            }

            boolean step() {
                if (sorted.size() < size) {
                    insert();
                    return false;
                }
                var term = sorted.get(position);
                int variable = term.variable;
                if (pass == 0 && link == 0) {
                    variables[position] = variable;
                    weights[position] = -term.weight;
                    prices[position] = local[variable];
                    members.get(variable).add(new Member(at, 1L << position));
                }
                // Each free column has at least its own covering row.
                var links = incident.get(variable);
                scan();
                var linked = links.get(link++).row;
                if (linked.exclusive) {
                    if (pass == 0) excluded[linked.id] |= 1L << position;
                    else if (pass == 1) conflicts[position] |= excluded[linked.id];
                    else excluded[linked.id] = 0;
                }
                if (link < links.size()) return false;
                link = 0;
                if (++position < size) return false;
                position = 0;
                if (++pass < 3) return false;
                var solver = new CountCoverPrice(weights, prices, conflicts, price.limit, budget);
                groups.add(new Group(source.id, variables, solver));
                priced.set(source.id);
                masks[at] = -1L >>> (Long.SIZE - size);
                return true;
            }

            // A single local ordering contains at most one word of items.
            private void insert() {
                if (inserting == null) {
                    budget.charge(1);
                    inserting = source.terms.get(sorted.size());
                    int i = inserting.variable;
                    local[i] = costs[i] / uses[i] + (members.get(i).size() < costs[i] % uses[i] ? 1 : 0);
                    begin = 0;
                    end = sorted.size();
                } else {
                    budget.operation(PlanningBudget.Operation.INTEGER, 64);
                    int mid = end == sorted.size() ? end - 1 : (begin + end) >>> 1;
                    Term other = sorted.get(mid);
                    if ((long) local[inserting.variable] * -other.weight < (long) local[other.variable] * -inserting.weight)
                        end = mid;
                    else begin = mid + 1;
                }
                if (begin == end) {
                    sorted.add(begin, inserting);
                    inserting = null;
                }
            }
        }
    }

    private enum Phase { START, PRICE, SHARED, COPY, PROJECT, SIDE, CANDIDATE, VERIFY, TAKE, BACKTRACK, RESTORE }
    private Phase phase = Phase.START;
    private int cursor, demand, index, pivot, current = -1, best;
    private int updating = -1, member;
    private boolean restoring, selected, possible;
    private long bits;
    private Row checking;
    private BigInteger[] candidate;
    private Iterator<Map.Entry<Integer, BigInteger>> terms;
    private BigInteger total;

    @Override public boolean step() {
        if (complete) return true;
        budget.checkpoint();
        do {
            if (preparation != null) preparation.step();
            else if (updating >= 0) updateMasks();
            else switch (phase) {
                case START -> {
                    cursor = 0;
                    nodes++;
                    priceLeft = rhs[price.id];
                    phase = Phase.PRICE;
                }
                case PRICE -> price();
                case SHARED -> compare();
                case COPY -> copy();
                case PROJECT -> project();
                case SIDE -> checkSide();
                case CANDIDATE -> candidate();
                case VERIFY -> verify();
                case TAKE -> take();
                case BACKTRACK -> backtrack();
                case RESTORE -> restore();
            }
            // Closing the last branch needs no further search. In particular
            // a finished root price survives a deadline at memo publication.
            if (phase == Phase.BACKTRACK && depth == 0) {
                infeasible = true;
                finish();
            }
        } while (!complete && budget.continueTurn());
        return complete;
    }

    private void price() {
        if (cursor == groups.size()) {
            cursor = index = 0;
            phase = Phase.SHARED;
            return;
        }
        Group group = groups.get(cursor);
        if (demand <= 0) {
            budget.operation(PlanningBudget.Operation.INTEGER, 32);
            demand = -rhs[group.row];
            if (demand <= 0) projected[cursor++] = 0;
            return;
        }
        var result = group.solver.solve(masks[cursor], demand);
        if (result == null) return;
        demand = 0;
        if (result.cost() > priceLeft) {
            prunes++;
            phase = Phase.BACKTRACK;
            return;
        }
        priceLeft -= result.cost();
        projected[cursor++] = result.selected();
    }

    // Split only when the independent minimizers disagree about a column.
    private void compare() {
        if (cursor == shared.size()) {
            proposal.clear();
            cursor = 0;
            phase = Phase.COPY;
            return;
        }
        int variable = shared.get(cursor);
        var copies = members.get(variable);
        scan();
        var copy = copies.get(index);
        boolean chosen = (projected[copy.group] & copy.bit) != 0;
        if (index == 0) selected = chosen;
        else if (selected != chosen) { branch(variable); return; }
        if (++index == copies.size()) { index = 0; cursor++; }
    }

    private void copy() {
        int n = budget.scanBatch(rhs.length - cursor);
        budget.operations(PlanningBudget.Operation.SCAN, 1, n);
        System.arraycopy(rhs, cursor, trial, cursor, n);
        cursor += n;
        if (cursor == rhs.length) {
            cursor = index = 0;
            current = -1;
            bits = 0;
            phase = Phase.PROJECT;
        }
    }

    private void project() {
        if (current >= 0) {
            var links = side.get(current);
            budget.operation(PlanningBudget.Operation.INTEGER, 32);
            var link = links.get(index++);
            int r = link.row.id;
            trial[r] -= link.weight;
            // Split a real decision. Never learn an exclusion from this
            // particular combination of local minima.
            if (link.weight > 0 && trial[r] < 0) { branch(current); return; }
            if (index == links.size()) current = -1;
        } else if (bits != 0) {
            scan();
            int variable = groups.get(cursor - 1).variables[Long.numberOfTrailingZeros(bits)];
            bits &= bits - 1;
            if (proposal.get(variable)) return;
            proposal.set(variable);
            if (!side.get(variable).isEmpty()) { current = variable; index = 0; }
        } else if (cursor < projected.length) {
            scan();
            bits = projected[cursor++];
        } else {
            cursor = 0;
            phase = Phase.SIDE;
        }
    }

    private void checkSide() {
        if (checking != null) {
            scan();
            int i = checking.terms.get(index++).variable;
            if (free.get(i) && !proposal.get(i) && (best < 0 || costs[i] < costs[best])) best = i;
            if (index < checking.terms.size()) return;
            checking = null;
            if (best < 0) phase = Phase.BACKTRACK;
            else branch(best);
        } else if (cursor < sideRows.size()) {
            scan();
            var row = sideRows.get(cursor++);
            if (trial[row.id] < 0) { checking = row; best = -1; index = 0; }
        } else {
            cursor = 0;
            candidate = new BigInteger[lower.length];
            phase = Phase.CANDIDATE;
        }
    }

    private void candidate() {
        scan();
        int i = cursor++;
        candidate[i] = taken.get(i) || proposal.get(i) ? lower[i].add(BigInteger.ONE) : lower[i];
        if (cursor == lower.length) {
            cursor = 0;
            phase = Phase.VERIFY;
        }
    }

    private void verify() {
        budget.charge(1);
        var row = original.get(cursor);
        if (terms == null) {
            terms = row.terms().entrySet().iterator();
            total = BigInteger.ZERO;
        } else {
            var term = terms.next();
            total = total.add(term.getValue().multiply(candidate[term.getKey()]));
        }
        if (terms.hasNext()) return;
        if (total.compareTo(row.upper()) > 0) throw new IllegalStateException("Invalid binary cover");
        terms = null;
        if (++cursor == original.size()) {
            counts = candidate;
            finish();
        }
    }

    private void updateMasks() {
        var copies = members.get(updating);
        scan();
        if (!copies.isEmpty()) {
            var copy = copies.get(member++);
            if (restoring) masks[copy.group] |= copy.bit;
            else masks[copy.group] &= ~copy.bit;
        }
        if (member == copies.size()) updating = -1;
    }

    private void remove(int i) {
        if (!free.get(i)) return;
        free.clear(i);
        removed[trail++] = i;
        updating = i;
        restoring = false;
        member = 0;
    }

    // Explore inclusion first. The sibling excludes just the pivot and
    // restores the other choices ruled out by the inclusion.
    private void branch(int i) {
        start[depth] = trail;
        choices[depth++] = pivot = i;
        remove(i);
        taken.set(i);
        possible = true;
        index = 0;
        phase = Phase.TAKE;
    }

    private void take() {
        if (checking != null) {
            scan();
            remove(checking.terms.get(cursor++).variable);
            if (cursor == checking.terms.size()) checking = null;
            return;
        }
        var links = incident.get(pivot);
        if (index == links.size()) {
            phase = possible ? Phase.START : Phase.BACKTRACK;
            return;
        }
        budget.operation(PlanningBudget.Operation.INTEGER, 32);
        var link = links.get(index++);
        rhs[link.row.id] -= link.weight;
        if (link.weight > 0 && rhs[link.row.id] < 0) possible = false;
        if (link.row.exclusive) { checking = link.row; cursor = 0; }
    }

    private void backtrack() {
        budget.charge(1);
        pivot = choices[--depth];
        index = 0;
        phase = Phase.RESTORE;
    }

    private void restore() {
        if (trail > start[depth]) {
            updating = removed[--trail];
            free.set(updating);
            restoring = true;
            member = 0;
        } else if (pivot < 0) phase = Phase.BACKTRACK;
        else if (index < incident.get(pivot).size()) {
            budget.operation(PlanningBudget.Operation.INTEGER, 32);
            var link = incident.get(pivot).get(index++);
            rhs[link.row.id] += link.weight;
        } else {
            taken.clear(pivot);
            choices[depth++] = ~pivot;
            remove(pivot);
            phase = Phase.START;
        }
    }

    private void finish() {
        complete = true;
        budget.note("count_cover_search", "groups=" + groups.size() + "; shared=" + shared.size() +
                "; nodes=" + nodes + "; price_prunes=" + prunes + "; infeasible=" + infeasible);
    }

    @Override public BigInteger[] counts() { return counts; }
    @Override public boolean infeasible() { return infeasible; }

    @Override public void close() {
        complete = true;
        preparation = null;
        for (var group : groups) group.solver.release();
        budget.release(memory);
        memory = 0;
    }
}
