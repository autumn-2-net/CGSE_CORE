// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** Pigeon boards with independent integral and certificate checks. No
 * branch workspace is injected, shared or modified by these tests. */
public final class HistoricalAuxiliaryRetainedTest {
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    static List<ExactLinearProgram.Constraint> pigeon(int pigeons, int holes) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < pigeons; i++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < holes; j++) terms.put(i * holes + j, BigInteger.ONE.negate());
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.ONE.negate()));
        }
        for (int j = 0; j < holes; j++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int i = 0; i < pigeons; i++) terms.put(i * holes + j, BigInteger.ONE);
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.ONE));
        }
        return rows;
    }

    private static void retained(int p, int h, boolean transfer, boolean cancel) throws Exception {
        int n = p * h;
        var budget = new PlanningBudget(0, 20_000_000, 128L << 20, () -> false, System::nanoTime);
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.ONE);
        var worker = Executors.newSingleThreadExecutor();
        try (var search = new CountLcg(pigeon(p, h), low, high, budget, true)) {
            var queue = new AnytimeQueue(budget);
            queue.add(search);
            Callable<Boolean> visit = () -> {
                try (var turn = queue.select().begin()) {
                    do { if (search.step()) return true; } while (!turn.yielded());
                    return false;
                }
            };
            int turns = 0;
            while (true) {
                long before = budget.nodes();
                boolean done = transfer && turns++ == 1 ? worker.submit(visit).get() : visit.call();
                check(budget.nodes() >= before, "Work refunded by handoff");
                if (done) break;
                check(search.counts() == null && !search.infeasible(), "A yield settled the model");
                var prefix = search.certificate();
                if (prefix != null) {
                    check(!prefix.closed(), "Open board has a closed certificate");
                    check(CountProof.verify(prefix, 20_000_000) == CountProof.Verdict.VERIFIED, "Invalid prefix");
                }
                if (cancel) {
                    budget.cancel();
                    try {
                        while (!visit.call()) {}
                        throw new AssertionError("Ignored cancellation");
                    } catch (CancellationException expected) {
                        check(!search.infeasible() && search.counts() == null, "Cancellation made a result");
                        return;
                    }
                }
            }
            check(!cancel && (!transfer || turns >= 2), "No worker transfer");
            check(search.infeasible() == (p > h), "Wrong board verdict");
            if (p > h) {
                var proof = search.certificate();
                check(proof != null && proof.closed() && search.counts() == null, "Missing closure");
                check(CountProof.verify(proof, 20_000_000) == CountProof.Verdict.VERIFIED, "Invalid proof");
            } else {
                var x = Objects.requireNonNull(search.counts());
                var used = new BitSet(h);
                for (int i = 0; i < p; i++) {
                    int assignments = 0;
                    for (int j = 0; j < h; j++) if (x[i * h + j].signum() != 0) {
                        check(BigInteger.ONE.equals(x[i * h + j]) && !used.get(j), "Hole overbooked");
                        used.set(j);
                        assignments++;
                    }
                    check(assignments == 1, "Unassigned pigeon");
                }
            }
        } finally {
            worker.shutdownNow();
            check(budget.reservedBytes() == 0, "Pigeon workspace leak");
        }
    }

    public static void main(String[] args) throws Exception {
        retained(5, 4, false, false);
        retained(5, 4, true, false);
        retained(4, 4, true, false);
        retained(6, 5, true, false);
        retained(7, 6, true, false);
        retained(5, 4, true, true);
    }
}
