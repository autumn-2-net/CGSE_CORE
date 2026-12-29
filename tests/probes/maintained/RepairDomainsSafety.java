// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/** The archived mixed signed-domain generator, including the original stop and memory cases. */
public final class RepairDomainsSafety {
    public static void main(String[] args) {
        int stopped = 0, released = 0;
        for (int sample = 0; sample < 4096; sample++) {
            Random random = new Random(sample + 777);
            int n = 2 + random.nextInt(12);
            var lower = new BigInteger[n];
            var upper = new BigInteger[n];
            var localLower = new BigInteger[n];
            var localUpper = new BigInteger[n];
            var fixed = new BitSet();
            for (int i = 0; i < n; i++) {
                lower[i] = BigInteger.valueOf(random.nextInt(3));
                upper[i] = sample % 3 == 0 ? null : lower[i].add(BigInteger.valueOf(1 + random.nextInt(12)));
                if (i != 0 && random.nextBoolean()) {
                    int width = upper[i] == null ? 8 : upper[i].subtract(lower[i]).intValueExact() + 1;
                    localLower[i] = localUpper[i] = lower[i].add(BigInteger.valueOf(random.nextInt(width)));
                    fixed.set(i);
                } else {
                    localLower[i] = lower[i];
                    localUpper[i] = upper[i];
                }
            }
            var beforeLower = localLower.clone();
            var beforeUpper = localUpper.clone();
            var original = (BitSet) fixed.clone();
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int j = 0; j < n + 3; j++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                var rhs = BigInteger.valueOf(random.nextInt(16) - 8);
                for (int i = 0; i < n; i++) if (random.nextBoolean())
                    terms.put(i, BigInteger.valueOf(random.nextInt(19) - 9).shiftLeft(sample % 11 == 0 ? 128 : 0));
                rows.add(new ExactLinearProgram.Constraint(terms, rhs));
            }
            var calls = new AtomicInteger();
            int stop = sample % 13 == 0 ? 1 + random.nextInt(90) : Integer.MAX_VALUE;
            var budget = new PlanningBudget(0, sample % 7 == 0 ? 64 : 1_000_000,
                    sample % 5 == 0 ? 1024 : 1L << 20, () -> calls.incrementAndGet() > stop, System::nanoTime);
            try (var probe = new CountRepairDomains(rows, lower, upper, localLower, localUpper, fixed, budget)) {
                if (sample % 17 != 0) while (!probe.step()) {}
            } catch (CancellationException | PlanningBudget.Exhausted expected) {
                stopped++;
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Probe leaked in sample " + sample);
            for (int i = 0; i < n; i++) {
                boolean freed = original.get(i) && !fixed.get(i);
                if (freed) released++;
                if (fixed.get(i) && !original.get(i)
                        || !localLower[i].equals(freed ? lower[i] : beforeLower[i])
                        || !Objects.equals(localUpper[i], freed ? upper[i] : beforeUpper[i]))
                    throw new AssertionError("Invalid domain transfer in sample " + sample + ", variable " + i);
            }
        }
        if (stopped == 0 || released == 0) throw new AssertionError("Expected both interrupted and widened repairs");
        System.out.println("Repair-domain scope cases=4096 cancellations/limits=" + stopped + " released=" + released);
    }
}
