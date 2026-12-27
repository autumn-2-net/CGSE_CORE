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
        int first, step = 1;
        boolean heartbeat;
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
            if (probes > 0) {
                int slots = (PERIOD + step - 1) / step;
                check(now - last >= PERIOD && now - last <= (slots + 1) * step, "retry cadence");
            }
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
                if (heartbeat && issued == 0) {
                    int previous = probes;
                    for (int k = 1; k < step; k++)
                        check(job.tick(this, now + k, 0, () -> 0L) == 0 && probes == previous, "empty heartbeat");
                }
                now += step;
            }
            check(issued == 1 && job.rejections() == refused, "permanent stall " + period + "/" + phase);
            job = new GraphJobRuntime<>(job.snapshot());
            check(tick(1) == 0 && job.accept("out", 1, false) == 1, "reload lost owner");
            now += step;
            check(tick(1) == 0 && job.state() == GraphJobRuntime.State.COMPLETED &&
                    job.expected().isEmpty() && job.owned().isEmpty() && delivered == 1, "stale deadline");
        }
    }

    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }

    // B has a separate machine and a continuous supply. Its progress
    // must not keep A from ever seeing its one open tick per period.
    private static void siblings(Backend backend, boolean refuses) {
        int n = 256;
        var a = new GraphRecipe<>("A", "A", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("part", 1L));
        var b = new GraphRecipe<>("B", "B", List.of(new GraphRecipe.Slot<>("dust", 1)), Map.of("plate", 1L));
        var join = new GraphRecipe<>("T", "T", List.of(new GraphRecipe.Slot<>("part", 1),
                new GraphRecipe.Slot<>("plate", n)), Map.of("out", 1L));
        var steps = new PlanStep.Sequence(List.of(new PlanStep.Batch("A", 1), new PlanStep.Batch("B", n),
                new PlanStep.Batch("T", 1)));
        var plan = new GraphPlan<>("out", 1, false, steps, Map.of("A", a, "B", b, "T", join),
                Map.of("ore", 1L, "dust", (long) n), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        var job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        job.intelligentScheduling(true);
        var host = new GraphJobRuntime.Adapter<String>() {
            int now, parts, plates, delivered;
            boolean busy;

            public long capacity(GraphRecipe<String> recipe, long runs) {
                if (recipe == a && !refuses && now % PERIOD != 1) return 0;
                return recipe == b && busy ? 0 : 1;
            }

            public Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
                check(runs == 1 && inputs.equals(recipe.inputs()), "wrong sibling payment");
                if (recipe == a) {
                    if (now % PERIOD != 1) return Outcome.REJECTED;
                    check(plates < n && ++parts == 1, "unrelated work starved A");
                } else if (recipe == b) {
                    check(!busy && ++plates <= n, "duplicate B");
                    busy = true;
                } else check(recipe == join && parts == 1 && plates == n && !busy, "premature join");
                return Outcome.ACCEPTED;
            }

            public long deliver(String key, long count) {
                check(key.equals("out") && count == 1 && ++delivered == 1, "duplicate delivery");
                return count;
            }

            public long refund(String key, long count) { throw new AssertionError(key); }
        };
        for (; host.now < n * (PERIOD + 2) && job.state() == GraphJobRuntime.State.RUNNING; host.now++) {
            host.busy = false;
            for (String key : List.of("part", "plate", "out"))
                if (job.waiting(key) > 0) check(job.accept(key, 1, false) == 1, "lost sibling output");
            job.tick(host, host.now, 2, () -> 0L);
        }
        check(host.delivered == 1 && job.state() == GraphJobRuntime.State.COMPLETED &&
                job.owned().isEmpty() && job.expected().isEmpty(), "sibling order stalled");
    }

    // An idle span must leave exactly the same retry clock as explicit calls,
    // including when a pause follows immediately after the span.
    private static void rejoin(Backend backend, boolean refusal) {
        var slow = new Host(backend, 100, 70, refusal);
        var fast = new Host(backend, 100, 70, refusal);
        slow.step = fast.step = 4;
        for (int i = 0; i <= 56; i += 4) {
            slow.now = fast.now = i;
            slow.tick(1);
            fast.tick(1);
        }
        for (int i = 57; i <= 60; i++) {
            slow.now = i;
            slow.tick(1);
        }
        long skip = fast.job.skipIdleTicks(56, 61);
        check(skip == 4, "idle span " + backend + " " + skip);
        for (int i = 64; i <= 70; i++) {
            slow.now = fast.now = i;
            slow.tick(1);
            fast.tick(1);
            check(slow.probes == fast.probes && slow.issued == fast.issued, "skipped cadence " + backend + " " + i);
        }
        check(slow.issued == 1 && fast.issued == 1, "opening lost after idle");
    }

    public static void main(String[] args) {
        for (var backend : Backend.values()) {
            rejoin(backend, false);
            rejoin(backend, true);
            siblings(backend, false);
            siblings(backend, true);
            for (boolean refusal : new boolean[]{false, true}) {
                for (int p = 2; p <= 37; p++) {
                    for (int phase = 0; phase < p; phase++) {
                        var h = new Host(backend, p, phase, refusal);
                        h.run(4000);
                    }
                }
                // A serviced CPU can be called every second or fourth server
                // tick. Both P and P+1 then land on the same host update.
                for (int step : new int[]{2, 4}) {
                    int slots = (PERIOD + step - 1) / step;
                    for (int phase = 1; phase < slots; phase++) {
                        var sparse = new Host(backend, slots * step, phase * step, refusal);
                        sparse.step = step;
                        sparse.run(4000);
                        var interrupted = new Host(backend, slots * step, phase * step, refusal);
                        interrupted.step = step;
                        interrupted.heartbeat = true;
                        interrupted.run(4000);
                    }
                }
                // No probe opportunities elapse while this CPU is offline.
                // A very old wall time must not make a fresh phase rotation
                // depend on the next square of that wall time.
                for (int phase = 1; phase < PERIOD; phase++) {
                    var paused = new Host(backend, PERIOD, phase, refusal);
                    check(paused.tick(1) == 0 && paused.probes == 1, "expected a missed opening");
                    paused.job.suspend(true);
                    paused.now = PERIOD * (1024 * 1024 + 1);
                    check(paused.tick(1) == 0 && paused.probes == 1, "polled while suspended");
                    paused.job.suspend(false);
                    paused.probes = 0; // measure the active interval from resume
                    paused.run(paused.now + 4000);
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
