// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CountProof.Verdict.*;

/**
 * Exact small-order oracle independent of the planner and verifier.
 * Inputs are generated together with every physical transition. For
 * a nonnegative transition pre -> post, the upward set above d has
 * minimal predecessor pre + max(0, d - post). Close to a fixed point.
 * Dominance removes only contained upward sets. The stock order on a
 * finite number of keys is a well-quasi-order, so this terminates.
 */
public final class CapturedPredecessorOracleTest {
    private static final int COUNT = 7, GOAL = 0, TOOL = 5;
    private static final long WORK = 2_000_000, MEMORY = 64L << 20;

    private record Move(int[] pre, int[] post) {}
    private final List<Move> moves = new ArrayList<>();
    private final List<CapturedCatalog.Entry<Integer>> rules = new ArrayList<>();
    private final List<int[]> minimum = new ArrayList<>();
    private final Map<Integer, Long> inventory = new LinkedHashMap<>();
    private final int n;
    private final boolean tools;
    private String label;

    private CapturedPredecessorOracleTest(long seed, int index) {
        var random = new Random(seed + index * 104729L);
        n = 1 + random.nextInt(3);
        tools = (index & 1) != 0;
        label = seed + "/" + index;
        for (int k = 1; k < COUNT; k++) inventory.put(k, (long) random.nextInt(k < TOOL ? 4 : 2));
        for (int i = 0, count = 2 + random.nextInt(3); i < count; i++) {
            int output = 1 + random.nextInt(tools ? 2 : 4);
            rule(random, output, tools ? 3 : 1, tools && random.nextBoolean());
        }
        rule(random, GOAL, 1, tools);
        if (random.nextBoolean()) rule(random, GOAL, 1, tools && random.nextBoolean());
        close();
    }

    private void rule(Random random, int output, int first, boolean tool) {
        int keys = TOOL - first;
        int count = 1 + random.nextInt(2);
        var costs = new ArrayList<List<int[]>>();
        var inputs = new ArrayList<Input<Integer>>();
        for (int slot = 0; slot < count + (tool ? 1 : 0); slot++) {
            boolean catalyst = slot == count;
            int base = catalyst ? TOOL : first, size = catalyst ? 2 : keys;
            int start = random.nextInt(size);
            int width = 1 + random.nextInt(Math.min(3, size));
            var candidates = new ArrayList<Candidate<Integer>>();
            var debits = new ArrayList<int[]>();
            for (int j = 0; j < width; j++) {
                int k = base + (start + j) % size;
                int amount = catalyst ? 1 : 1 + random.nextInt(2);
                candidates.add(new Candidate<>(new Amount<>(k, amount), catalyst ? k : null, false));
                int[] debit = new int[COUNT];
                debit[k] = amount;
                debits.add(debit);
            }
            inputs.add(new Input<>(1, candidates, InputMode.INDIVISIBLE));
            costs.add(debits);
        }
        String id = "r" + rules.size();
        rules.add(new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                List.of(new Amount<>(output, 1)), true, false)));
        expand(output, costs, 0, new int[COUNT]);
    }

    // Tiny reference model only. The planner receives the original symbolic slots.
    private void expand(int output, List<List<int[]>> slots, int i, int[] pre) {
        if (i < slots.size()) {
            for (var debit : slots.get(i)) {
                var next = pre.clone();
                for (int k = 0; k < COUNT; k++) next[k] += debit[k];
                expand(output, slots, i + 1, next);
            }
        } else {
            int[] post = new int[COUNT];
            post[output] = 1;
            for (int k = TOOL; k < COUNT; k++) post[k] = pre[k];
            moves.add(new Move(pre, post));
        }
    }

    private static boolean le(int[] left, int[] right) {
        for (int k = 0; k < COUNT; k++) if (left[k] > right[k]) return false;
        return true;
    }

    private void close() {
        int[] demand = new int[COUNT];
        demand[GOAL] = n;
        var todo = new ArrayDeque<int[]>();
        todo.add(demand);
        minimum.add(demand);
        while (!todo.isEmpty()) {
            var goal = todo.removeFirst();
            if (!minimum.contains(goal)) continue;
            for (var edge : moves) {
                var start = new int[COUNT];
                for (int k = 0; k < COUNT; k++)
                    start[k] = Math.addExact(edge.pre[k], Math.max(0, goal[k] - edge.post[k]));
                boolean known = false;
                for (var bound : minimum) if (le(bound, start)) { known = true; break; }
                if (!known) {
                    minimum.removeIf(covered -> le(start, covered));
                    todo.addLast(start);
                    minimum.add(start);
                }
            }
        }
        // This is a production request. Supplying the target is forbidden.
        minimum.removeIf(d -> d[GOAL] != 0);
        check(!minimum.isEmpty(), "generator feasibleWithoutDelivery terminal route");
    }

    private int cost(int[] d, boolean starters) {
        int total = 0;
        for (int k = starters ? TOOL : 1; k < COUNT; k++)
            if (d[k] > (starters ? 0L : inventory.get(k))) total++;
        return total;
    }

    private void check(boolean ok, Object info) {
        if (!ok) throw new AssertionError(label + " stock=" + inventory + " goal=" + n + " " + info);
    }

    private void judge(GraphPlan<Integer> plan, Set<Claim> claims) {
        int support = Integer.MAX_VALUE;
        boolean funded = false;
        var bill = plan.missingExact();
        for (int[] d : minimum) {
            int types = cost(d, false);
            support = Math.min(support, types);
            boolean payable = true, reduced = false;
            for (int k = 1; k < COUNT; k++) {
                int deficit = Math.max(0, d[k] - inventory.get(k).intValue());
                var unit = bill.getOrDefault(k, BigInteger.ZERO);
                int diff = unit.compareTo(BigInteger.valueOf(deficit));
                payable &= diff >= 0;
                reduced |= diff > 0;
            }
            if (!payable) continue;
            funded = true;
            check(!claims.contains(REFILL_PARETO) || !reduced, "strictly cheaper " + Arrays.toString(d) + bill);
            if (tools && claims.contains(SEED_TYPES))
                check(cost(d, true) >= plan.seeds().size(), "seed support " + Arrays.toString(d) + plan.seeds());
            if (tools && claims.contains(SEED_PARETO)) {
                boolean lower = false, allowed = true;
                for (int k = TOOL; k < COUNT; k++) {
                    long cap = plan.seeds().getOrDefault(k, 0L);
                    lower |= cap > d[k];
                    allowed &= cap >= d[k];
                }
                check(!lower || !allowed, "excess seed " + Arrays.toString(d) + plan.seeds());
            }
        }
        check(funded, "unpayable execution " + bill);
        check(!claims.contains(REFILL_TYPES) || bill.size() == support, "invoice " + bill + " min " + support);
        check(!claims.contains(ORIGINAL_INFEASIBLE) || support > 0, "stock falsely rejected " + bill);
        check(!bill.containsKey(GOAL), bill);
    }

    private static int orders, funded, conditional, verified, blocked, original, opt, seeds, lost, skipped;
    private void exercise(long limit, boolean reversed) {
        var entries = new ArrayList<>(rules);
        if (reversed) Collections.reverse(entries);
        boolean possible = minimum.stream().anyMatch(d -> cost(d, false) == 0);
        var budget = new PlanningBudget(0, limit, limit, 8192, MEMORY, () -> false, System::nanoTime);
        var work = new CapturedCatalog<>(entries).begin(GOAL, n, inventory, tools, true, budget);
        var input = work.proofTarget(WORK, MEMORY);
        orders++;
        if (possible) funded++;
        try {
            PlanRetention.solve(work, budget);
        } catch (PlanningBudget.Exhausted limited) {
            check(limited.limit() != null, limited);
        }
        check(budget.reservedBytes() == 0, budget.reservedBytes());
        var event = work.latest();
        check(!event.status().originalInfeasible() || !possible, "false inventory cut " + event);
        if (event.status().originalInfeasible()) blocked++;
        if (event.plan() == null) {
            skipped++;
            if (possible) lost++;
            return;
        }
        var plan = event.plan();
        check(!plan.status().executable() || possible, "false delivery");
        if (possible && !plan.status().executable()) lost++;
        if (plan.status().executable()) verified++;
        else conditional++;
        check(event.receipt() != null, "no receipt");
        var proof = event.receipt().certificate(WORK, MEMORY);
        for (int stage = 0; stage < 2; stage++) {
            var checked = verifyAgainst(proof, input, WORK, MEMORY);
            check(checked.anchored() && checked.evidence() == VERIFIED &&
                    (plan.status().executable() ? checked.execution() : checked.conditional()) == VERIFIED, proof + " " + checked);
            var claims = checked.checked();
            judge(plan, claims);
            if (stage == 0) {
                var fees = new PlanningBudget(0, 20_000, 20_000, 8192, MEMORY, () -> false, System::nanoTime);
                try (var certification = new CapturedProofWork(input, proof, fees, WORK, MEMORY)) {
                    try { while (!certification.step()) {} }
                    catch (PlanningBudget.Exhausted exhausted) { /* earlier facts survive */ }
                    proof = certification.latest();
                    check(proof.evidence().claims().containsAll(claims), "discarded proof");
                }
                check(fees.reservedBytes() == 0, "detached account");
            } else {
                if (claims.contains(ORIGINAL_INFEASIBLE)) original++;
                if (claims.contains(REFILL_PARETO) && claims.contains(REFILL_TYPES)) opt++;
                if (claims.contains(SEED_PARETO) && claims.contains(SEED_TYPES)) seeds++;
            }
        }
    }

    private static void run(int first, int end, long seed, long cap) {
        for (int i = first; i < end; i++) for (boolean reverse : List.of(false, true)) {
            var model = new CapturedPredecessorOracleTest(seed, i);
            model.label += "/" + reverse;
            model.exercise(cap, reverse);
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) {
            run(0, 120, 248813, 30000);
            if (lost != 0 || skipped != 0 || funded == 0 || conditional == 0 || opt == 0 || seeds == 0)
                throw new AssertionError("expected complete stock coverage and non-vacuous optimality checks");
            // Short runs exercise partial proofs and continuation. An unresolved
            // stock question remains legal here, a false claim never does.
            run(0, 128, 115, 4000);
        } else {
            run(Integer.parseInt(args[0]), Integer.parseInt(args[1]),
                    Long.parseLong(args[2]), Long.parseLong(args[3]));
        }
        System.out.println("orders " + orders + " possible " + funded + " delivered " + verified +
                " previews " + conditional + " noWord " + skipped + " proof " + blocked + " stockAfterContinuation " +
                original + " opt " + opt + " seed " + seeds + " feasibleWithoutDelivery " + lost);
    }
}
