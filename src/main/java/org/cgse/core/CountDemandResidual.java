// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A small two-sided integer neighborhood of a rejected numerical proposal.
 * Box bounds restrict this positive candidate only; they are never UNSAT evidence. */
final class CountDemandResidual implements AlgorithmRequests.Task<BigInteger[]> {
    static final String ID = "count_demand_residual";
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();
    private final PlanningBudget budget;
    private final List<ExactLinearProgram.Constraint> original;
    private final BigInteger[] center;
    private List<ExactLinearProgram.Constraint> box;
    private final List<int[]> producers = new ArrayList<>();
    private Iterator<Map.Entry<Integer, BigInteger>> terms;
    private int[] ids;
    private int measured, variable, index, validation;
    private long entries, work, memory;
    private BigInteger sum = BigInteger.ZERO;
    private AlgorithmRequests.Handle<BigInteger[]> allocation;
    private BigInteger[] candidate, result;
    private boolean done;

    CountDemandResidual(List<ExactLinearProgram.Constraint> rows, BigInteger[] center, PlanningBudget budget) {
        this.budget = budget;
        original = rows;
        this.center = center;
        done = center == null || center.length == 0 || (long) rows.size() + 2L * center.length > Integer.MAX_VALUE - 8;
    }

    private boolean prepare() {
        while (measured < original.size()) {
            budget.charge(1);
            entries += original.get(measured++).terms().size();
            if (budget.yieldRequested()) return false;
        }
        if (box == null) {
            long base = 4096L + 768L * center.length + 64L * original.size();
            if (entries > (Long.MAX_VALUE - base) / 64L || !budget.tryReserve(base + 64L * entries))
                return done = true;
            memory = base + 64L * entries;
            box = new ArrayList<>(original);
        }
        while (variable < center.length) {
            budget.charge(1);
            int v = variable++;
            if (center[v] == null || center[v].signum() < 0 || center[v].bitLength() > 1024) return done = true;
            box.add(new ExactLinearProgram.Constraint(Map.of(v, BigInteger.ONE), center[v].add(BigInteger.TWO)));
            box.add(new ExactLinearProgram.Constraint(Map.of(v, BigInteger.ONE.negate()),
                    center[v].subtract(BigInteger.TWO).max(BigInteger.ZERO).negate()));
            if (budget.yieldRequested()) return false;
        }
        while (producers.size() < box.size()) {
            if (terms == null) {
                var row = box.get(producers.size());
                terms = row.terms().entrySet().iterator();
                ids = new int[row.terms().size()];
                index = 0;
            }
            while (terms.hasNext()) {
                budget.charge(1);
                var term = terms.next();
                if (term.getValue().signum() < 0) ids[index++] = term.getKey();
                if (budget.yieldRequested()) return false;
            }
            if (ids.length == 0) budget.charge(1);
            producers.add(index == ids.length ? ids : Arrays.copyOf(ids, index));
            terms = null;
            ids = null;
            if (budget.yieldRequested()) return false;
        }
        allocation = budget.requests.request(new AlgorithmRequests.Provider<>(budget, CountDemandAllocation.ID,
                () -> new CountDemandAllocation(center.length, box, producers, budget)));
        budget.note(ID, "bounded_neighborhood; variables=" + center.length + "; radius=2");
        return false;
    }

    @Override public boolean step() {
        if (done) return true;
        long start = budget.threadTicks();
        try {
            budget.checkpoint();
            if (allocation == null) return prepare();
            if (candidate == null) {
                if (!allocation.step()) return false;
                candidate = allocation.result();
                if (candidate == null) return done = true;
                if (!original.isEmpty()) return false;
            }
            if (validation < original.size()) {
                var row = original.get(validation);
                if (terms == null) terms = row.terms().entrySet().iterator();
                while (terms.hasNext()) {
                    budget.charge(1);
                    var term = terms.next();
                    sum = CountBounds.addProduct(sum, term.getValue(), candidate[term.getKey()]);
                    if (terms.hasNext() && budget.yieldRequested()) return false;
                }
                if (sum.compareTo(row.upper()) > 0) return done = true;
                terms = null;
                sum = BigInteger.ZERO;
                if (++validation < original.size()) return false;
            }
            result = candidate; done = true;
            budget.note(ID, "verified; variables=" + result.length + "; work=" + work);
            return true;
        } finally { work += charges.add(budget, start); }
    }

    @Override public BigInteger[] result() { return result; }

    @Override public void close() {
        if (allocation != null) allocation.close();
        allocation = null;
        budget.release(memory);
        memory = 0;
        candidate = null;
        done = true;
    }
}
