// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.*;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.ExecutionException;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.PrimitivePlanOracle.*;

/** Blind v2 replay. Only the model and limit reach this process. */
public final class PackedOrders {
    private static void solve(DataInputStream in, long limit, long bytes, PlanningScheduler scheduler) throws Exception {
        String name = string(in), target = string(in);
        long amount = in.readLong();
        var exact = new LinkedHashMap<String, BigInteger>();
        for (int n = in.readInt(); n > 0; n--)
            exact.put(string(in), new BigInteger(string(in)));
        var stock = PlanningInventory.exactSnapshot(exact);
        if (!PlanningInventory.exactAmounts(stock).equals(exact)) throw new AssertionError(name + " changed stock");
        var external = new LinkedHashSet<String>();
        for (int n = in.readInt(); n > 0; n--) external.add(string(in));
        int total = in.readInt();
        var entries = new ArrayList<CapturedCatalog.Entry<String>>(total);
        var primitives = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < total; i++) {
            String id = "r" + i;
            var slots = new ArrayList<GraphRecipe.Slot<String>>();
            var inputs = new ArrayList<Input<String>>();
            amounts(in).forEach((key, n) -> {
                slots.add(new GraphRecipe.Slot<>(key, n, slots.size()));
                inputs.add(new Input<>(1L, List.of(new Candidate<>(new Amount<>(key, n), null, false, false))));
            });
            var outputs = amounts(in);
            var items = new ArrayList<Amount<String>>();
            outputs.forEach((key, n) -> items.add(new Amount<>(key, n)));
            entries.add(new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs, items, true, false)));
            primitives.put(id + "#0", new GraphRecipe<>(id + "#0", id, slots, outputs));
        }
        var budget = new PlanningBudget(0, limit, bytes, () -> false, System::nanoTime);
        budget.enableMetrics();
        String status;
        GraphPlan<String> plan = null;
        PlanningSnapshot<String> snapshot;
        var catalog = new CapturedCatalog<>(entries);
        try (var work = catalog.begin(target, amount, stock, external, Map.of(), false, true, budget)) {
            try {
                if (scheduler == null) {
                    while (!work.step()) {}
                    plan = work.result().plan();
                } else {
                    try {
                        plan = scheduler.submit(work, budget).get().plan();
                    } catch (ExecutionException ex) {
                        if (ex.getCause() instanceof PlanningBudget.Exhausted stopped) throw stopped;
                        throw ex;
                    }
                }
                status = plan == null ? "EMPTY" : plan.result().name();
            } catch (PlanningBudget.Exhausted ex) {
                status = ex.limit().name();
            }
            snapshot = work.latest();
        }
        long elapsed = budget.elapsedNanos();
        if (budget.reservedBytes() != 0) throw new AssertionError(name + " retained " + budget.reservedBytes());
        if (plan == null && snapshot != null) plan = snapshot.plan();
        boolean proof = snapshot != null && snapshot.originalInfeasible();
        String bill = "-";
        String decision = proof ? "UNSAT" : "UNKNOWN";
        if (plan != null) {
            String evidence = GraphFixtureRegression.review(plan, snapshot, "UNKNOWN", target, amount,
                    false, true, stock, external, primitives);
            if (plan.feasible() && !GraphFixtureRegression.unresolved(evidence)) decision = "SAT";
            if (!plan.missingExact().isEmpty()) bill = new TreeMap<>(plan.missingExact()).toString();
        }
        System.out.printf("%s\t%s\t%s\t%d\t%d\t%d\t%d\t%d\t%d\t%s%n", name, decision, status,
                budget.searchWork(), budget.compilationWork(), budget.peakBytes(),
                budget.nextMetrics().firstVerifiedElapsedNanos(), elapsed, total, bill);
    }

    public static void main(String[] args) throws Exception {
        long work = Long.parseLong(args[0]);
        long memory = Long.parseLong(args[1]);
        int workers = Integer.parseInt(args[2]);
        try (var input = new DataInputStream(new BufferedInputStream(System.in));
             var scheduler = workers > 0 ? new PlanningScheduler(workers, 16, 4096, 2_000_000L) : null) {
            System.out.println("id\tdecision\tstatus\tsearch\tcompile\tpeak_bytes\tfirst_verified_ns\telapsed_ns\trows\tbill");
            int n = input.readInt();
            if (n <= 0) throw new IOException("Missing orders");
            for (int i = 0; i < n; i++) solve(input, work, memory, scheduler);
            if (input.read() != -1) throw new IOException("Trailing input");
        }
    }
}
