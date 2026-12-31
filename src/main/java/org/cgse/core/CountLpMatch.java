// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.ExactLinearProgram.Constraint;

/** Compatibility of completed LP inputs. No remapping, pivot or reduced-cost arithmetic. */
final class CountLpMatch {
    private CountLpMatch() {}

    /** Match a frozen child without charging or constructing its LP. The
     * parent's row numbers cannot move. Every old bound must still hold and
     * every distinct new bound needs a new row, including tighter bounds. */
    static final class Parent implements AutoCloseable {
        /** Only the completed comparison can vouch for the LP's private
         * objective copy. A row-only match carries no such permission. */
        static final class CheckedCost {
            private final BigInteger[] values;
            private CheckedCost(BigInteger[] values) { this.values = values; }
            boolean same(BigInteger[] supplied) { return values == supplied; }
        }

        private enum Pass { COST, REVISED, CHILD, ANCESTOR, ADDITIONS, MATCH, MISS }
        private Pass pass = Pass.COST;
        final ExactLinearProgram.Basis basis;
        final List<Constraint> rows;
        private final BigInteger[] cost;
        private final PlanningBudget budget;
        private long memory;
        ExactRevisedProgram.Match revised;
        private ExactRevisedProgram.Alignment alignment;
        boolean aligned = true;
        final List<Constraint> additions = new ArrayList<>();
        long entries;

        // The integer hash only chooses a bucket. Intern equal coefficient
        // vectors by a full, resumable comparison before matching any RHS.
        private static final class Vector {
            final Map<Integer, BigInteger> terms;
            final Vector next;
            BigInteger upper;
            Vector(Constraint row, Vector next) {
                terms = row.terms();
                upper = row.upper();
                this.next = next;
            }
        }
        private record Bound(Vector vector, BigInteger upper) {}
        private Map<Integer, Vector> vectors;
        private Set<Bound> known;
        private Vector[] child;
        private int index, hash;
        private Vector candidate;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private boolean hashing;

        static Parent begin(ExactLinearProgram.Basis basis, List<Constraint> rows, BigInteger[] cost, PlanningBudget budget) {
            long bytes = 256L + 8L * (rows.size() + (long) cost.length);
            if (!budget.tryReserveSpare(bytes)) return null;
            try {
                return new Parent(basis, rows, cost, budget, bytes);
            } catch (RuntimeException | Error failure) {
                budget.release(bytes);
                throw failure;
            }
        }

        private Parent(ExactLinearProgram.Basis basis, List<Constraint> rows, BigInteger[] cost,
                       PlanningBudget budget, long bytes) {
            this.rows = List.copyOf(rows);
            this.cost = cost;
            this.budget = budget;
            this.memory = bytes;
            this.basis = basis.retain();
        }

        boolean advance() {
            if (pass == Pass.MATCH || pass == Pass.MISS) {
                budget.checkpoint();
                return true;
            }
            do {
                budget.cacheScan();
                switch (pass) {
                    case COST -> {
                        if (basis.objective.length != cost.length) pass = Pass.MISS;
                        else if (index == cost.length) {
                            if (basis.revised != null && basis.constraints.size() == rows.size()) {
                                alignment = new ExactRevisedProgram.Alignment(basis, rows, new CheckedCost(cost));
                                next(Pass.REVISED);
                            } else beginRows();
                        } else if (!Objects.equals(basis.objective[index], cost[index])) pass = Pass.MISS;
                        else index++;
                    }
                    case REVISED -> {
                        if (alignment.next()) {
                            revised = alignment.result();
                            alignment = null;
                            if (revised != null) pass = Pass.MATCH;
                            else beginRows();
                        }
                    }
                    case CHILD -> {
                        if (index == rows.size()) next(Pass.ANCESTOR);
                        else match(rows.get(index));
                    }
                    case ANCESTOR -> {
                        if (index == basis.constraints.size()) next(Pass.ADDITIONS);
                        else match(basis.constraints.get(index));
                    }
                    case ADDITIONS -> {
                        if (index == rows.size()) {
                            aligned &= rows.size() == basis.constraints.size() + additions.size();
                            pass = Pass.MATCH;
                        } else {
                            var row = rows.get(index);
                            if (known.add(new Bound(child[index], row.upper()))) {
                                aligned &= index == basis.constraints.size() + additions.size();
                                additions.add(row);
                                entries += row.terms().size();
                            }
                            index++;
                        }
                    }
                }
                if (pass == Pass.MATCH || pass == Pass.MISS) return !budget.yieldRequested();
            } while (!budget.yieldRequested());
            return false;
        }

        private void next(Pass pass) {
            this.pass = pass;
            index = 0;
        }

        private void beginRows() {
            if (basis.constraints == rows) {
                pass = Pass.MATCH;
                return;
            }
            long count = rows.size() + (long) basis.constraints.size();
            long bytes = 256L + 224L * count;
            if (count > Integer.MAX_VALUE - 8L || !budget.tryReserveSpare(bytes)) {
                pass = Pass.MISS;
                return;
            }
            memory += bytes;
            child = new Vector[rows.size()];
            vectors = new HashMap<>();
            known = new HashSet<>();
            next(Pass.CHILD);
        }

        private void match(Constraint row) {
            var values = row.terms();
            if (terms == null) {
                terms = values.entrySet().iterator();
                var prior = ExactLinearProgram.RowKey.cached(values);
                hashing = prior == null;
                hash = hashing ? 0 : prior;
                if (!hashing) candidate = vectors.get(hash);
            }
            if (hashing) {
                var term = terms.next();
                hash += ExactLinearProgram.RowKey.mix(term.getKey(), term.getValue());
                if (terms.hasNext()) return;
                hashing = false;
                candidate = vectors.get(hash);
                terms = values.entrySet().iterator();
                return;
            }
            if (candidate != null && candidate.terms != values) {
                boolean same = candidate.terms.size() == values.size();
                if (same && terms.hasNext()) {
                    var term = terms.next();
                    same = term.getValue().equals(candidate.terms.get(term.getKey()));
                }
                if (!same) {
                    candidate = candidate.next;
                    terms = values.entrySet().iterator();
                    return;
                }
                if (terms.hasNext()) return;
            }
            if (pass == Pass.CHILD) {
                if (candidate == null) {
                    candidate = new Vector(row, vectors.get(hash));
                    vectors.put(hash, candidate);
                } else candidate.upper = candidate.upper.min(row.upper());
                child[index] = candidate;
            } else {
                entries += values.size();
                if (candidate == null || candidate.upper.compareTo(row.upper()) > 0) {
                    if (!values.isEmpty() || row.upper().signum() < 0) pass = Pass.MISS;
                    aligned = false;
                } else {
                    known.add(new Bound(candidate, row.upper()));
                    aligned &= index < rows.size() && child[index] == candidate && rows.get(index).upper().equals(row.upper());
                }
            }
            terms = null;
            index++;
        }

        boolean matched() { return pass == Pass.MATCH; }
        boolean fits(long bytes) { return bytes != Long.MAX_VALUE && bytes - memory <= budget.availableBytes(); }

        void releaseIndex() {
            vectors = null;
            known = null;
            child = null;
            candidate = null;
            terms = null;
            budget.release(memory);
            memory = 0;
        }

        @Override public void close() {
            releaseIndex();
            basis.close();
        }
    }

    /** Frozen rows preserve coefficients, RHS, order and source provenance. */
    static boolean sources(List<Constraint> saved, List<Constraint> current, PlanningBudget budget) {
        budget.cacheScan();
        if (saved == current) return true;
        if (saved.size() != current.size()) return false;
        for (int i = 0; i < saved.size(); i++) {
            budget.cacheScan();
            if (saved.get(i) != current.get(i)) return false;
        }
        return true;
    }

    /** Frozen projected inputs may span visits. For an enlarged projection,
     * every old column must be present in order, including the old zeroes. */
    static final class Projection {
        final List<Constraint> rows;
        final BigInteger[] costs;
        final int[] oldToNew;
        private int column, row, matched, slack;
        private long slackEntries;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private boolean done, accepted;

        Projection(List<Constraint> rows, BigInteger[] costs, int[] oldToNew) {
            this.rows = rows;
            this.costs = costs;
            this.oldToNew = oldToNew;
        }

        boolean accepted() { return accepted; }
        long slackEntries() { return slackEntries; }

        boolean advance(List<Constraint> saved, BigInteger[] objective, int[] nonbasic,
                        boolean sameBounds, boolean frozen, PlanningBudget budget) {
            boolean grow = nonbasic != null;
            while (!done) {
                budget.cacheScan();
                if (saved.size() != rows.size() || !grow && objective.length != costs.length) done = true;
                else if (column < objective.length) {
                    int next = grow ? oldToNew[column] : column;
                    if (next < 0 || next >= costs.length || grow && column > 0 && oldToNew[column - 1] >= next ||
                            !Objects.equals(objective[column], costs[next])) done = true;
                    column++;
                } else if (row == rows.size() && grow && slack < nonbasic.length) {
                    // A nonbasic slack requires one scaled column addition
                    // per new coefficient. Size the lift before allocating it.
                    int index = nonbasic[slack++] - objective.length;
                    if (index >= 0)
                        slackEntries += rows.get(index).terms().size() - saved.get(index).terms().size();
                } else if (row == rows.size() || !grow && rows == saved) {
                    done = accepted = true;
                } else checkRow(saved.get(row), rows.get(row), grow, sameBounds);
                if (frozen && budget.yieldRequested()) return false;
            }
            return true;
        }

        private void checkRow(Constraint old, Constraint current, boolean grow, boolean sameBounds) {
            var left = old.terms();
            var right = current.terms();
            if (terms == null) {
                if ((grow || sameBounds) && !old.upper().equals(current.upper()) ||
                        right.size() < left.size() || !grow && left.size() != right.size()) {
                    done = true;
                    return;
                }
                if (!grow && left == right) {
                    row++;
                    return;
                }
                terms = right.entrySet().iterator();
                matched = 0;
            } else {
                var term = terms.next();
                int column = term.getKey();
                if (grow && (column < 0 || column >= costs.length)) {
                    done = true;
                    return;
                }
                int previous = grow ? Arrays.binarySearch(oldToNew, column) : column;
                if (!grow || previous >= 0) {
                    if (!term.getValue().equals(left.get(previous))) done = true;
                    matched++;
                }
            }
            if (!terms.hasNext()) {
                if (matched != left.size()) done = true;
                terms = null;
                row++;
            }
        }
    }
}
