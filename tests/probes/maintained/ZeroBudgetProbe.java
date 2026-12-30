// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from ZeroBudgetProbe-2e11ad9058d5. The untouched source is in probes/java.

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Five pigeons in four holes, the original LcgLifecycleProbe input. */
public final class ZeroBudgetProbe {
    private static List<Constraint> rows() {
        var rows = new ArrayList<Constraint>();
        for (int p = 0; p < 5; p++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int h = 0; h < 4; h++) terms.put(4 * p + h, ONE.negate());
            rows.add(new Constraint(terms, ONE.negate()));
        }
        for (int h = 0; h < 4; h++)
            for (int p = 0; p < 5; p++)
                for (int q = p + 1; q < 5; q++) {
                    var terms = new LinkedHashMap<Integer, BigInteger>();
                    terms.put(4 * p + h, ONE);
                    terms.put(4 * q + h, ONE);
                    rows.add(new Constraint(terms, ONE));
                }
        return rows;
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void run(boolean exhaust) {
        var low = new BigInteger[20];
        var high = new BigInteger[20];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ONE);
        var budget = new PlanningBudget(0, 8_000_000, () -> false);
        try (var search = new CountLcg(rows(), low, high, budget)) {
            var queue = new AnytimeQueue(budget);
            queue.add(search, 1024L * PlanningBudget.WORK_SCALE, 0);
            try (var turn = queue.select().begin()) {
                do {
                    check(!search.step(), "fixture did not leave a live frontier");
                } while (!turn.yielded());
            }
            check(search.counts() == null && !search.infeasible(), "premature conclusion");
            if (exhaust) {
                budget.charge(budget.remainingWork());
                long cap = 8_000_000L * PlanningBudget.WORK_SCALE;
                while (budget.searchTicks() < cap) budget.operation(PlanningBudget.Operation.SCAN, 0);
                check(budget.searchTicks() == cap && !budget.workRejected(), "failed to fill ledger");
                try {
                    while (!search.step()) {}
                    throw new AssertionError("exhausted search reported completion");
                } catch (PlanningBudget.Exhausted expected) {
                    check(expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "wrong limit");
                }
                check(budget.workRejected() && search.counts() == null && !search.infeasible(),
                        "rejected work produced a conclusion");
                long attempted = budget.searchTicks();
                for (int i = 0; i < 3; i++) {
                    try {
                        budget.checkPartition(PlanningBudget.Phase.SOLVE);
                        throw new AssertionError("zero work readmitted");
                    } catch (PlanningBudget.Exhausted expected) {
                        check(expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "wrong retry limit");
                    }
                    check(attempted == budget.searchTicks(), "readmission spent work");
                }
            } else {
                while (!search.step()) {}
                check(search.infeasible() && search.counts() == null, "pigeonhole contradiction missed");
            }
        }
        check(budget.reservedBytes() == 0, "LCG leak");
    }

    public static void main(String[] args) {
        run(true);
        run(false);
        System.out.println("ZeroBudgetProbe PASS rejected continuation, three retries and funded control");
    }
}
