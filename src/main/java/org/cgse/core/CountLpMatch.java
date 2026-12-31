// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static org.cgse.core.ExactLinearProgram.Constraint;

/** Compatibility of completed LP inputs. No remapping, pivot or reduced-cost arithmetic. */
final class CountLpMatch {
    private CountLpMatch() {}

    static boolean objective(BigInteger[] saved, BigInteger[] current, PlanningBudget budget) {
        budget.cacheScan();
        if (saved == current) return true;
        if (saved.length != current.length) return false;
        for (int i = 0; i < saved.length; i++) {
            budget.cacheScan();
            if (!Objects.equals(saved[i], current[i])) return false;
        }
        return true;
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

    /** RHS admissibility differs between completed and suspended bases. */
    static boolean coefficients(Constraint saved, Constraint current, PlanningBudget budget) {
        var left = saved.terms();
        var right = current.terms();
        if (left == right) return true;
        if (left.size() != right.size()) return false;
        for (var term : left.entrySet()) {
            budget.cacheScan();
            if (!term.getValue().equals(right.get(term.getKey()))) return false;
        }
        return true;
    }

    /** The projected old columns must occur in the same order. Check the
     * entire restriction, including new nonzeros in formerly empty slots,
     * before allocating a lifted tableau or adjusting any numerical value. */
    static boolean extension(List<Constraint> saved, BigInteger[] objective, List<Constraint> current,
                             BigInteger[] costs, int[] oldToNew, PlanningBudget budget) {
        int last = -1;
        for (int i = 0; i < oldToNew.length; i++) {
            budget.cacheScan();
            int next = oldToNew[i];
            if (next <= last || next >= costs.length || !objective[i].equals(costs[next])) return false;
            last = next;
        }
        for (int r = 0; r < saved.size(); r++) {
            budget.cacheScan();
            var prior = saved.get(r);
            var row = current.get(r);
            if (!prior.upper().equals(row.upper()) || row.terms().size() < prior.terms().size()) return false;
            int matched = 0;
            for (var term : row.terms().entrySet()) {
                budget.cacheScan();
                int column = term.getKey();
                if (column < 0 || column >= costs.length) return false;
                int old = Arrays.binarySearch(oldToNew, column);
                if (old < 0) continue;
                if (!term.getValue().equals(prior.terms().get(old))) return false;
                matched++;
            }
            if (matched != prior.terms().size()) return false;
        }
        return true;
    }
}
