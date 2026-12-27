// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.GraphJobRuntime.Outcome;

/** No receipts are in flight to break a periodic service deadlock. */
public final class ProviderRetryProgressTest {
    private static final int PERIOD = GraphJobRuntime.PROVIDER_RETRY_TICKS;

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        int first;
        final int period, phase;
        final boolean refuses;
        GraphJobRuntime<String> job;
        int now, probes, last = Integer.MIN_VALUE, delivered, issued, refused, lane;

        Host(Backend backend, int period, int phase, boolean refuses) {
            this.period = period;
            this.phase = phase;
            this.refuses = refuses;
            var recipe = new GraphRecipe<>("P", "P", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("out", 1L));
            var plan = new GraphPlan<>("out", 1, false, new PlanStep.Batch("P", 1), Map.of("P", recipe),
                    Map.of("raw", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(plan);
            job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        }

        int tick(int credit) { return job.tick(this, now, credit, () -> 0L); }

        public long capacity(GraphRecipe<String> recipe, long runs) {
            check(now != last, "duplicate capacity probe");
            if (probes > 0) check(now - last >= PERIOD && now - last <= PERIOD + 1, "retry cadence");
            check(now - first >= probes * PERIOD, "advanced normal polling interval");
            last = now;
            probes++;
            if (period < 0) return now % 17 < 12 ? 1 : 0;
            return refuses || now % period == phase ? 1 : 0;
        }

        public Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
            check(runs == 1 && inputs.equals(Map.of("raw", 1L)), "wrong escrow");
            if (period < 0 ? (now + 12 + lane++ % 6) % 17 < 7 : now % period != phase) {
                refused++;
                return Outcome.REJECTED;
            }
            check(++issued == 1, "second handoff");
            return Outcome.ACCEPTED;
        }

        public long deliver(String key, long n) {
            check(key.equals("out") && n == 1 && ++delivered == 1, "duplicate credit");
            return n;
        }

        public long refund(String key, long n) { throw new AssertionError(key); }

        void run(int bound) {
            first = now;
            while (now < bound && issued == 0) {
                check(tick(0) == 0, "spent zero credit");
                int count = tick(1);
                if (count != 0) {
                    check(issued == 1 && job.owned().isEmpty() && job.waiting("out") == 1, "committed handoff");
                } else {
                    check(job.held("raw") == 1 && job.expected().isEmpty(), "lost refundable inputs");
                    check(tick(1) == 0, "repeat turn");
                }
                now++;
            }
            check(issued == 1 && job.rejections() == refused, "permanent stall " + period + "/" + phase);
            job = new GraphJobRuntime<>(job.snapshot());
            check(tick(1) == 0 && job.accept("out", 1, false) == 1, "reload lost owner");
            now++;
            check(tick(1) == 0 && job.state() == GraphJobRuntime.State.COMPLETED &&
                    job.expected().isEmpty() && job.owned().isEmpty() && delivered == 1, "stale deadline");
        }
    }

    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }

    public static void main(String[] args) {
        for (var backend : Backend.values()) {
            for (boolean refusal : new boolean[]{false, true}) {
                for (int p = 2; p <= 37; p++) {
                    for (int phase = 0; phase < p; phase++) {
                        var h = new Host(backend, p, phase, refusal);
                        h.run(4000);
                    }
                }
                var stopped = new Host(backend, PERIOD, -1, refusal);
                for (; stopped.now < 10_000; stopped.now++) stopped.tick(1);
                check(stopped.issued == 0 && stopped.job.held("raw") == 1 && stopped.job.expected().isEmpty() &&
                        stopped.probes <= 10_000 / PERIOD && stopped.probes >= 10_000 / (PERIOD + 1), "outage spin");
            }
            // 12 powered turns per 17, exactly two rotations of 6 lanes.
            // At fixed stride five, a full 85-tick orbit selects only refusals.
            var lanes = new Host(backend, -1, 0, true);
            lanes.now = 4;
            lanes.lane = 1;
            lanes.run(256);
        }
    }
}
