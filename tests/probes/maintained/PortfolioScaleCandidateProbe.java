// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Reproduce the archived scale-policy experiment and feed its observations
 * to the live queue. These are scheduling inputs, never solver certificates. */
public final class PortfolioScaleCandidateProbe {
    private static long assertions;

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("Scale replay at check " + assertions);
        assertions++;
    }

    private static final class Replay {
        final PlanningBudget budget = new PlanningBudget(0, 110_000_000, () -> false);
        final AnytimeQueue queue = new AnytimeQueue(budget);

        boolean observe(AnytimeQueue.Ticket ticket, long spent, long progress) {
            try (var turn = ticket.begin()) {
                budget.charge(spent);
                if (progress > 0) turn.progress();
                return turn.yielded();
            }
        }
    }

    private static void replay(int seed) {
        var left = new CountPortfolioScalePolicy();
        var right = new CountPortfolioScalePolicy();
        var a = new ArrayList<CountPortfolioScalePolicy.Arm>();
        var b = new ArrayList<CountPortfolioScalePolicy.Arm>();
        var base = new Replay();
        var scaled = new Replay();
        var random = new Random(seed);
        int size = 2 + random.nextInt(30);
        long[] scale = new long[size], work = new long[size];
        for (int i = 0; i < size; i++) {
            long startup = random.nextInt(100);
            a.add(left.add(startup));
            b.add(right.add(startup));
            base.queue.add(i, startup, 0);
            scaled.queue.add(i, startup, 0);
            scale[i] = 1 + random.nextInt(1_000_000_000);
        }
        for (int t = 0; t < 3000; t++) {
            var x = left.select();
            var y = right.select();
            int id = a.indexOf(x);
            require(id == b.indexOf(y));
            long q = left.quantum(x, 100_000);
            require(q == right.quantum(y, 100_000));
            left.selected(x);
            right.selected(y);
            long signal = random.nextInt(5) == 0 ? 0 : random.nextInt(10000);
            long spent = q + random.nextInt(1500);
            left.feedback(x, spent, signal);
            right.feedback(y, spent, Math.multiplyExact(signal, scale[id]));
            require(Double.doubleToLongBits(x.reward) == Double.doubleToLongBits(y.reward));
            require(x.work == y.work && x.idleSlices == y.idleSlices && x.productiveSlices == y.productiveSlices);
            require(x.reward >= 0 && x.reward <= 1 && Double.isFinite(x.reward));

            // Each scheduler has its own selection order. The same stream of
            // positive, zero and overshooting samples must respect paid service.
            var first = base.queue.select();
            var second = scaled.queue.select();
            int current = (int) first.key();
            require(first.key().equals(second.key()));
            for (long paid : work) require(work[current] <= paid);
            require(base.observe(first, spent, signal) ==
                    scaled.observe(second, spent, Math.multiplyExact(signal, scale[current])));
            work[current] += spent;
        }
        require(Arrays.stream(work).allMatch(x -> x > 0));
        require(Arrays.stream(work).sum() == base.budget.searchWork());
        require(base.budget.searchWork() == scaled.budget.searchWork());
    }

    private static void coldStart() {
        var p = new CountPortfolioScalePolicy();
        var arms = new ArrayList<CountPortfolioScalePolicy.Arm>();
        for (int i = 0; i < 12; i++) arms.add(p.add(11 - i));
        for (int i = 0; i < 12; i++) {
            var a = p.select();
            require(a == arms.get(11 - i));
            p.selected(a);
            p.feedback(a, 4096, Long.MAX_VALUE);
        }
        require(arms.stream().allMatch(a -> a.selections == 1));
        var previous = new long[12];
        Arrays.fill(previous, 11);
        for (int turn = 12; turn < 500; turn++) {
            var a = p.select();
            int i = arms.indexOf(a);
            require(turn - previous[i] <= 36);
            previous[i] = turn;
            p.selected(a);
            p.feedback(a, 4096, i == 0 ? Long.MAX_VALUE : 0);
        }
        require(arms.stream().allMatch(a -> a.selections > 1));
    }

    private static void stoppedObservations() {
        var p = new CountPortfolioScalePolicy();
        var arms = new ArrayList<CountPortfolioScalePolicy.Arm>();
        for (int i = 0; i < 4; i++) arms.add(p.add(1));
        for (int i = 0; i < 200; i++) {
            var a = p.select();
            p.selected(a);
            p.feedback(a, 4096, 0);
        }
        require(arms.stream().allMatch(a -> a.idleSlices >= 2 && a.productiveSlices == 0 && a.reward == 0));
        require(arms.stream().allMatch(a -> p.quantum(a, 100_000) == 4096));
        var lone = new CountPortfolioScalePolicy();
        var a = lone.add(1);
        require(lone.quantum(a, 100_000) == 32768);
        a.retired = true;
        require(lone.select() == null);
    }

    private static void extremes() {
        var p = new CountPortfolioScalePolicy();
        var a = p.add(1);
        p.selected(a);
        p.feedback(a, Long.MAX_VALUE, Long.MAX_VALUE);
        require(a.reward == 1 && a.work == Long.MAX_VALUE);
        p.selected(a);
        p.feedback(a, Long.MAX_VALUE, Long.MAX_VALUE - 1);
        require(a.reward > 0 && a.reward <= 1 && a.work == Long.MAX_VALUE);
        p.selected(a);
        p.feedback(a, 0, Long.MAX_VALUE);
        require(Double.isFinite(a.reward) && a.reward <= 1);
        p.selected(a);
        p.feedback(a, Long.MAX_VALUE, 1);
        require(Double.isFinite(a.reward) && a.reward >= 0);
        p.selected(a);
        p.feedback(a, 1, Long.MIN_VALUE);
        require(a.idleSlices == 1);
        var q = new CountPortfolioScalePolicy();
        var b = q.add(1);
        q.selected(b);
        q.feedback(b, Long.MAX_VALUE, 1);
        q.selected(b);
        q.feedback(b, Long.MAX_VALUE - 1, 1);
        require(b.reward == 1);
    }

    private static void cancelled() {
        var p = new CountPortfolioScalePolicy();
        var a = p.add(1);
        p.selected(a);
        p.feedback(a, 4096, 4);
        double reward = a.reward;
        long work = a.work, best = a.bestProgress;
        p.selected(a);
        require(a.reward == reward && a.work == work && a.bestProgress == best);
        try {
            p.feedback(a, -1, 5);
            throw new AssertionError("Negative work accepted");
        } catch (IllegalArgumentException expected) {
            require(a.reward == reward && a.work == work && a.bestProgress == best);
        }
        p.feedback(a, 4096, 4);
        require(a.work == 8192 && a.reward == reward);

        var replay = new Replay();
        var ticket = replay.queue.add("first");
        replay.queue.add("peer");
        require(replay.queue.select() == ticket);
        ticket.release();
        try {
            ticket.account(-1);
            throw new AssertionError("Negative service accepted");
        } catch (IllegalArgumentException expected) {
            require(replay.queue.select() == ticket);
            ticket.release();
        }
        ticket.account(Long.MAX_VALUE);
        ticket.account(Long.MAX_VALUE);
        require(replay.queue.select().key().equals("peer") && replay.budget.searchWork() == 0);
    }

    private static long cost(boolean archived, int rounds) {
        long start = System.nanoTime();
        if (archived) {
            var p = new CountPortfolioScalePolicy();
            for (int i = 0; i < 12; i++) p.add(i);
            for (int t = 0; t < rounds; t++) {
                var x = p.select();
                p.selected(x);
                p.feedback(x, 4096 + t % 30000, t % 100 + 1);
            }
        } else {
            var b = new PlanningBudget(0, 34_096L * rounds, () -> false);
            var queue = new AnytimeQueue(b);
            for (int i = 0; i < 12; i++) queue.add(i, i, 0);
            for (int t = 0; t < rounds; t++) {
                try (var turn = queue.select().begin()) {
                    b.charge(4096 + t % 30000);
                    turn.progress();
                }
            }
        }
        return System.nanoTime() - start;
    }

    public static void main(String[] args) {
        for (int seed = 0; seed < 100; seed++) replay(seed);
        coldStart();
        stoppedObservations();
        extremes();
        cancelled();
        cost(false, 20_000);
        cost(true, 20_000);
        long queue = cost(false, 200_000);
        long reference = cost(true, 200_000);
        System.out.println("{\"assertions\":" + assertions + ",\"replayed_decisions\":300000,\"replay_seeds\":100," +
                "\"timed_updates\":200000,\"queue_milliseconds\":" + queue / 1e6 +
                ",\"archived_candidate_milliseconds\":" + reference / 1e6 + "}");
    }
}
