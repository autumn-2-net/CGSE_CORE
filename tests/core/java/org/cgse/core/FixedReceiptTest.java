// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.IOException;
import java.nio.file.Files;
import java.util.*;

import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Singleton graph receipts preserve physical slot numbers and need no rank encoding. */
public final class FixedReceiptTest {
    private static final long WORK = 1_000_000, MEMORY = 32L << 20;
    private static final String NAME = "press#0";
    private static final String PRODUCT = "plate";

    private static void check(boolean ok, Object reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime);
    }

    private static GraphRecipe<String> recipe(boolean tool, String binding, int slot) {
        var slots = new ArrayList<>(List.of(new GraphRecipe.Slot<>("ore", 2, slot),
                new GraphRecipe.Slot<>("foil", 2, slot), new GraphRecipe.Slot<>("flux", 1)));
        var out = new LinkedHashMap<String, Long>();
        out.put(PRODUCT, 3L);
        if (tool) {
            slots.add(new GraphRecipe.Slot<>("press", 1, 9, true, true));
            out.put("press", 1L);
        }
        return new GraphRecipe<>(NAME, binding, slots, out);
    }

    private static Target goal(GraphCompiler<String> catalog, Map<String, Long> stock, boolean complete) {
        return fixedTarget(catalog, PRODUCT, 6, stock, Set.of(), Map.of(), false, true, GraphMode.FULL,
                complete, WORK, MEMORY);
    }

    private static void zeroAmounts(boolean emitted) {
        var graph = new GraphCompiler<>(List.of(recipe(false, "machine-A", 4)));
        // An emitted target has no catalog ID. A zero initial entry must
        // not claim a new ID before the retained item and external inputs.
        String target = emitted ? "emitted" : PRODUCT;
        var external = Set.of(emitted ? target : "foil");
        var stock = new LinkedHashMap<String, Long>();
        stock.put("unused", 0L);
        stock.put(target, 0L);
        stock.put("held", 1L);
        stock.put("ore", 4L);
        stock.put("flux", 2L);
        var required = Map.of("held", 1L, "unused-seed", 0L);
        var b = budget();
        var task = new GraphPlanningWork<>(graph, target, 6, stock, external, required, false, !emitted, b);
        try {
            while (!task.step()) {}
            var receipt = task.latest().receipt();
            check(task.result().status().executable() && receipt != null, task.latest());
            var proof = receipt.certificate(WORK, MEMORY);
            var input = fixedTarget(graph, target, 6, stock, external, required, false, !emitted,
                    GraphMode.FULL, true, WORK, MEMORY);
            var replay = verifyAgainst(proof, input, WORK, MEMORY);
            check(replay.anchored() && replay.execution() == VERIFIED, replay);
            var clean = Map.of("held", 1L, "ore", 4L, "flux", 2L);
            check(input.equals(fixedTarget(graph, target, 6, clean, external, Map.of("held", 1L),
                    false, !emitted, GraphMode.FULL, true, WORK, MEMORY)), "Changed zero-amount order");
            stock.put("unused", 1L);
            for (var changed : List.of(
                    fixedTarget(graph, target, 6, stock, external, required, false, !emitted, GraphMode.FULL, true, WORK, MEMORY),
                    fixedTarget(graph, target, 6, clean, Set.of(), required, false, !emitted, GraphMode.FULL, true, WORK, MEMORY),
                    fixedTarget(graph, target, 6, clean, external, Map.of("held", 2L), false, !emitted, GraphMode.FULL, true, WORK, MEMORY),
                    fixedTarget(graph, "ore", 6, clean, external, required, false, !emitted, GraphMode.FULL, true, WORK, MEMORY)))
                check(!verifyAgainst(proof, changed, WORK, MEMORY).anchored(), "Accepted changed order " + changed);
        } finally { task.close(); }
        check(b.reservedBytes() == 0, "Leaked fixed receipt");
    }

    private static void emittedOrder() {
        var graph = new GraphCompiler<String>(List.of());
        var catalog = new CapturedCatalog<String>(List.of());
        var stock = new LinkedHashMap<String, Long>();
        stock.put("spare", 2L);
        stock.put("held", 3L);
        // Both targets are absent from the catalog and stock. Their IDs
        // come only from the supplied encounter order. They must not alias.
        for (var order : List.of(List.of("wind", "tide"), List.of("tide", "wind"))) {
            var external = new LinkedHashSet<>(order);
            var input = fixedTarget(graph, "wind", 1, stock, external, Map.of(), false, false,
                    GraphMode.FULL, true, WORK, MEMORY);
            var other = fixedTarget(graph, "tide", 1, stock, external, Map.of(), false, false,
                    GraphMode.FULL, true, WORK, MEMORY);
            check(input.request().target() == stock.size() + order.indexOf("wind"), "Unstable target ID");
            var b = budget();
            var task = new GraphPlanningWork<>(graph, "wind", 1, stock, external, false, false, b);
            var request = new RequestPlanningWork<>(graph, "wind", 1, stock, external, null,
                    false, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, false, false, b,
                    () -> false, ignored -> {});
            try (var captured = catalog.begin("wind", 1, stock, external, Map.of(), false, false, b)) {
                external.clear();
                check(captured.proofTarget(WORK, MEMORY).equals(input), "Captured external order changed");
                while (!task.step()) {}
                while (!request.advance(null)) {}
                for (var snapshot : List.of(task.latest(), request.latest())) {
                    check(snapshot.receipt() != null, snapshot);
                    var proof = snapshot.receipt().certificate(WORK, MEMORY);
                    var replay = verifyAgainst(proof, input, WORK, MEMORY);
                    check(replay.anchored() && replay.execution() == VERIFIED, replay);
                    check(!verifyAgainst(proof, other, WORK, MEMORY).anchored(), "Changed emitted target");
                }
            } finally { task.close(); request.close(); }
            check(b.reservedBytes() == 0, "Leaked emitted receipt");
        }
    }

    private static void test(boolean tool, boolean paid, boolean request) throws Exception {
        var selected = recipe(tool, "machine-A", 4);
        var compiler = new GraphCompiler<>(List.of(selected));
        var stock = Map.of("ore", paid ? 3L : 4L, "foil", 4L, "flux", 2L, "press", 1L);
        var b = budget();
        PlanningSnapshot<String> head;
        if (request) {
            var x = new RequestPlanningWork<>(compiler, PRODUCT, 6, stock, Set.of(), null, false, false,
                    "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, false, false, b, () -> false, r -> {});
            try {
                while (!x.advance(null)) {}
                head = x.latest();
                check(x.result() == head.plan(), head);
            } finally { x.close(); }
        } else {
            var work = new GraphPlanningWork<>(compiler, PRODUCT, 6, stock, false, true, b);
            try {
                while (!work.step()) {}
                head = work.latest();
                check(work.result() == head.plan(), head);
            } finally { work.close(); }
        }
        long ticks = b.serviceTicks();
        var receipt = head.receipt();
        check(receipt != null && receipt.amount() == 6, head);
        try {
            receipt.certificate(1, MEMORY);
            throw new AssertionError("unbounded fixed export");
        } catch (CapturedProof.Limit expected) {}
        var proof = receipt.certificate(WORK, MEMORY);
        var input = goal(compiler, stock, true);
        check(proof.coverage().domains().isEmpty() && !proof.coverage().complete(), proof.coverage());
        var file = Files.createTempFile("fixed-proof-", ".bin");
        try {
            write(file, proof);
            proof = read(file);
        } finally {
            Files.deleteIfExists(file);
        }
        var replay = verifyAgainst(proof, input, WORK, MEMORY);
        check(replay.anchored() && replay.coverage() == VERIFIED && replay.evidence() == VERIFIED, replay);
        check(paid ? replay.conditional() == VERIFIED && replay.execution() == INCOMPLETE :
                replay.execution() == VERIFIED && replay.conditional() == INCOMPLETE, replay);
        var word = paid ? proof.evidence().conditional() : proof.witness();
        var record = word.recipes().get(NAME);
        check(record.binding().equals("machine-A"), word);
        check(record.slots().stream().map(GraphRecipe.Slot::inputSlot).toList()
                .equals(tool ? List.of(4, 4, -1, 9) : List.of(4, 4, -1)), word);
        for (var other : List.of(recipe(tool, "machine-B", 4), recipe(tool, "machine-A", 3))) {
            var changed = goal(new GraphCompiler<>(List.of(other)), stock, true);
            check(!verifyAgainst(proof, changed, WORK, MEMORY).anchored(), "accepted different fixed binding");
            var forged = new Certificate(changed.snapshot(), changed.request(), proof.coverage(), proof.witness(), proof.evidence());
            var rejected = verifyAgainst(forged, changed, WORK, MEMORY);
            check((paid ? rejected.conditional() : rejected.execution()) == INVALID, rejected);
        }
        check(!verifyAgainst(proof, goal(compiler, stock, false), WORK, MEMORY).anchored(), "catalog scope");
        var fees = budget();
        try (var search = new CapturedProofWork(input, proof, fees, WORK, MEMORY)) {
            while (!search.step()) {}
            var promoted = verifyAgainst(search.latest(), input, WORK, MEMORY);
            check(promoted.anchored() && promoted.evidence() == VERIFIED, promoted);
            if (paid) check(promoted.checked().containsAll(Set.of(Claim.ORIGINAL_INFEASIBLE,
                    Claim.REFILL_TYPES, Claim.REFILL_PARETO)), promoted);
            else check(promoted.checked().isEmpty() && promoted.execution() == VERIFIED, promoted);
        }
        check(fees.reservedBytes() == 0, "portable proof leak");
        check(b.reservedBytes() == 0 && b.serviceTicks() == ticks, "receipt affected closed owner");
    }

    public static void main(String[] args) throws Exception {
        zeroAmounts(false);
        zeroAmounts(true);
        emittedOrder();
        for (boolean tool : List.of(false, true)) for (boolean paid : List.of(false, true))
            for (boolean request : List.of(false, true)) test(tool, paid, request);
    }
}
