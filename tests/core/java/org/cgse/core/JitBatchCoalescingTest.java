// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A one-item remainder on one arm can cost a full extra service interval at a join. */
public final class JitBatchCoalescingTest {
    private enum Supply { ON_TIME, LATE, SPLIT, SHRINK, COPRODUCT }
    private record Push(int tick, long runs) {}

    public static void main(String[] args) {
        for (var supply : Supply.values()) new Host(supply).run();
        System.out.println("JitBatchCoalescingTest PASS");
    }

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        final Supply supply;
        final GraphJobRuntime<String> job;
        final Map<String, Long> stock, pending = new LinkedHashMap<>();
        final Map<String, Integer> busy = new LinkedHashMap<>();
        final Map<Integer, List<Runnable>> returns = new LinkedHashMap<>();
        final List<Push> middle = new ArrayList<>();
        int now, feeds, joins;
        long delivered, grant;
        String authorized;

        Host(Supply supply) {
            this.supply = supply;
            int runs = supply == Supply.SPLIT ? 10 : 8;
            var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
            recipes.put("feed", recipe("feed", "raw"));
            recipes.put("side", recipe("side", "other"));
            recipes.put("middle", recipe("middle", "feed"));
            recipes.put("out", supply == Supply.COPRODUCT ? recipe("out", "middle", "side", "extra") :
                    recipe("out", "middle", "side"));
            var steps = new ArrayList<PlanStep>();
            recipes.keySet().forEach(id -> steps.add(new PlanStep.Batch(id, runs)));
            var initial = Map.of("raw", (long) runs, "other", (long) runs);
            var plan = new GraphPlan<>("out", runs, false, new PlanStep.Sequence(steps), recipes, initial,
                    Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            stock = new LinkedHashMap<>(initial);
            job = new GraphJobRuntime<>(plan, initial, Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        }

        private GraphRecipe<String> recipe(String id, String... keys) {
            var slots = new ArrayList<GraphRecipe.Slot<String>>();
            for (String key : keys) slots.add(new GraphRecipe.Slot<>(key, 1, slots.size()));
            var outputs = new LinkedHashMap<String, Long>();
            outputs.put(id, 1L);
            if (supply == Supply.COPRODUCT && id.equals("feed")) outputs.put("extra", 1L);
            return new GraphRecipe<>(id, id, slots, outputs);
        }

        void run() {
            for (; !job.finished() && now < 160; now++) {
                var due = returns.remove(now);
                if (due != null) due.forEach(Runnable::run);
                if (supply == Supply.LATE && now == 37)
                    check(job.accept("feed", 1, true) == 1, "simulate unavailable feed");
                job.tick(this, now, 16, () -> 0L);
                check(authorized == null, "lost capacity grant");
                check(stock.equals(job.owned()) && pending.equals(job.expected()), "inventory or receipt mismatch");
            }
            check(job.state() == GraphJobRuntime.State.COMPLETED && delivered == job.plan().amount() &&
                    pending.isEmpty() && stock.isEmpty() && returns.isEmpty(), "settlement");
            check(job.committedRuns().equals(job.plan().patternTimes()), "recipe bill");
            System.out.printf("GATHER supply=%s ticks=%d joins=%d middle=%s%n", supply, now - 1, joins, middle);
            // The third delivery contains three units. At t=36 one remains and the next is due at t=40.
            check(middle.subList(0, 3).equals(List.of(new Push(10, 2), new Push(20, 2), new Push(30, 2))),
                    "initial cadence");
            var next = middle.get(3);
            switch (supply) {
                case ON_TIME -> check(next.equals(new Push(40, 2)) && middle.size() == 4 && joins == 4,
                        "avoidable fragmented handoff");
                case LATE, COPRODUCT -> check(next.runs() == 1 && next.tick() <= 36 + GraphJobRuntime.PROVIDER_RETRY_TICKS &&
                        middle.get(4).equals(new Push(100, 1)), "missed estimate stranded a funded run");
                case SPLIT -> check(next.equals(new Push(37, 2)) && middle.get(4).equals(new Push(100, 2)),
                        "partial receipt should release the funded batch immediately");
                case SHRINK -> check(next.equals(new Push(40, 1)) && middle.size() == 5, "partial grant ignored");
            }
        }

        public long capacity(GraphRecipe<String> recipe, long requested) {
            check(authorized == null, "replaced unused grant");
            String id = recipe.id();
            if (busy.getOrDefault(id, 0) > now) return 0;
            long limit = switch (id) {
                case "feed" -> feeds < 2 ? 2 : 3;
                case "middle" -> supply == Supply.SHRINK && middle.size() == 3 ? 1 : 2;
                case "out" -> 2;
                default -> requested;
            };
            authorized = id;
            return grant = Math.min(limit, requested);
        }

        public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
            String id = recipe.id();
            check(id.equals(authorized) && runs == grant && runs > 0, "ungranted push");
            authorized = null;
            check(inputs.size() == recipe.slots().size(), "unexpected input");
            for (var slot : recipe.slots()) {
                check(inputs.get(slot.key()) == runs, "wrong input");
                debit(stock, slot.key(), runs);
            }
            pending.merge(id, runs, Long::sum);
            int due = now + 6;
            if (id.equals("feed")) {
                due = now + 10;
                if (++feeds == 4 && (supply == Supply.LATE || supply == Supply.SPLIT || supply == Supply.COPRODUCT))
                    due = 100;
                if (supply == Supply.COPRODUCT) {
                    pending.merge("extra", runs, Long::sum);
                    // Receipt of the other key cannot pay for the missing feed.
                    receive(feeds == 4 ? 37 : due, "extra", runs);
                }
            } else if (id.equals("middle")) middle.add(new Push(now, runs));
            else if (id.equals("out")) joins++;
            busy.put(id, due);
            if (id.equals("feed") && feeds == 4 && supply == Supply.SPLIT) {
                receive(37, id, 1);
                receive(due, id, runs - 1);
            } else receive(due, id, runs);
            return GraphJobRuntime.Outcome.ACCEPTED;
        }

        private void receive(int tick, String id, long count) {
            returns.computeIfAbsent(tick, k -> new ArrayList<>()).add(() -> {
                debit(pending, id, count);
                check(job.accept(id, count, false) == count, "lost receipt");
                stock.merge(id, count, Long::sum);
            });
        }

        public long deliver(String key, long amount) {
            check(key.equals("out"), "wrong target");
            debit(stock, key, amount);
            delivered += amount;
            return amount;
        }

        public long refund(String key, long amount) { throw new AssertionError("unexpected surplus " + key); }

        private void debit(Map<String, Long> ledger, String key, long amount) {
            long left = ledger.getOrDefault(key, 0L) - amount;
            check(left >= 0 && amount > 0, "unfunded " + key);
            if (left == 0) ledger.remove(key);
            else ledger.put(key, left);
        }

        private void check(boolean ok, String detail) {
            if (!ok) throw new AssertionError(supply + " tick " + now + " " + detail + " " + middle);
        }
    }
}
