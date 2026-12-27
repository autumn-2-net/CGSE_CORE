// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** A sparse permutation basis has a long prepaid back substitution and no fill. */
public final class ExactBasisTailTest {
    private static final int N = 31;
    private static final long MEMORY = 2L << 20;
    private final List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
    private final BigInteger[] cost = new BigInteger[N];
    private final int[] basis = new int[N];

    private ExactBasisTailTest() {
        for (int i = 0; i < N; i++) {
            rows.add(new ExactLinearProgram.Constraint(Map.of((i + 5) % N, TWO), valueOf(2L * i + 1)));
            cost[i] = valueOf(2L * i + 1);
            basis[i] = (i + 7) % N;
        }
    }

    public static void main(String[] args) {
        var test = new ExactBasisTailTest();
        long paid = test.run(100_000, Long.MAX_VALUE, MEMORY, false, true);
        test.run(paid, 1, MEMORY, false, true);
        test.run(paid, 7, MEMORY, false, true);
        test.run(paid - 1, 1, MEMORY, false, false);
        test.run(paid, 1, 1024, false, false);
        test.run(paid, 1, MEMORY, true, false);
    }

    private long run(long work, long quantum, long memory, boolean interrupt, boolean optimal) {
        var cancelled = new AtomicBoolean();
        var budget = new PlanningBudget(0, work, memory, cancelled::get, System::nanoTime);
        boolean prepaid = false;
        try (var test = ExactBasisCheck.checking(N, rows, cost, basis, -1, budget, work)) {
            if (test == null) throw new AssertionError("Missing exact verification");
            while (true) {
                long mark = budget.serviceTicks(), before = budget.searchTicks();
                var result = test.advance(quantum);
                long service = budget.serviceSince(mark);
                if (service > quantum) throw new AssertionError("Visit exceeded its service");
                if (result != null) {
                    if (interrupt) throw new AssertionError("Cancellation did not stop the tail");
                    if (optimal) {
                        checkPoint(result);
                        if (quantum == 1 && !prepaid) throw new AssertionError("Prepaid tail never yielded");
                    } else if (result.status() != ExactLinearProgram.Result.UNKNOWN ||
                            result.point() != null || result.dual() != null)
                        throw new AssertionError("Incomplete replay produced evidence");
                    break;
                }
                if (service == 0) throw new AssertionError("No progress");
                if (budget.searchTicks() == before) {
                    prepaid = true;
                    if (interrupt) cancelled.set(true);
                }
            }
        } catch (CancellationException stop) {
            if (!interrupt || !cancelled.get()) throw stop;
        }
        if (budget.reservedBytes() != 0 || budget.searchWork() > work)
            throw new AssertionError("Unbalanced exact verification");
        return budget.searchWork();
    }

    private void checkPoint(ExactBasisCheck.Result result) {
        if (result.status() != ExactLinearProgram.Result.OPTIMAL) throw new AssertionError("Lost optimum");
        for (int i = 0; i < N; i++) {
            int j = (i + 5) % N;
            if (!result.point()[j].equals(new ExactRational(rows.get(i).upper(), TWO)) ||
                    !result.dual()[i].equals(new ExactRational(cost[j], TWO)))
                throw new AssertionError("Wrong permutation at row " + i);
        }
    }
}
