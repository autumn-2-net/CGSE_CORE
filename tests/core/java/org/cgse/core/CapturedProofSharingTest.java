// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.nio.file.Files;
import java.util.*;

import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Memory guards bound construction and replay separately. Sharing storage
 * must preserve all physical debits, instruction order and slot identities. */
public final class CapturedProofSharingTest {
    private static final long WORK = 1_000_000, MEMORY = 1 << 20;

    private static void check(boolean ok, Object detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static Certificate verify(PlanStep program, int stages, long quantity, CountProof.Verdict expected) {
        var rows = new LinkedHashMap<String, GraphRecipe<Integer>>();
        for (int k = 0; k < stages; k++) {
            String id = "step-" + k;
            rows.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(k, 1)), Map.of(k + 1, 1L)));
        }
        var compiler = new GraphCompiler<>(List.copyOf(rows.values()));
        var stock = Map.of(0, quantity);
        var order = new CapturedBounds.Order<>(stages, quantity, stock, Set.of(), Map.of(), true);
        var source = Subject.fixed(compiler, order, false, GraphMode.FULL, true);
        var plan = new GraphPlan<>(stages, quantity, false, program, rows, stock, Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
        var result = new CapturedCatalog.Result<>(plan, new CapturedCatalog.Coverage(0, List.of(), false));
        var receipt = new Receipt<>(source, result, CapturedBounds.Facts.empty());
        var target = fixedTarget(compiler, stages, quantity, stock, Set.of(), Map.of(), false, true,
                GraphMode.FULL, true, WORK, MEMORY);
        var proof = receipt.certificate(WORK, MEMORY);
        var replay = verifyAgainst(proof, target, WORK, MEMORY);
        check(replay.anchored() && replay.coverage() == VERIFIED && replay.execution() == expected, replay);
        check(verifyAgainst(proof, target, WORK, 1).execution() == INCOMPLETE, "memory stop");
        check(verifyAgainst(proof, target, 1, MEMORY).execution() == INCOMPLETE, "work stop");
        check(verifyAgainst(proof, target, WORK, MEMORY).equals(replay), "replay mutated source");
        return proof;
    }

    private static PlanStep batch(int i) { return new PlanStep.Batch("step-" + i, 1); }

    private static PlanStep join(PlanStep... steps) { return new PlanStep.Sequence(List.of(steps)); }

    private static void programs() {
        int n = 192;
        PlanStep left = batch(0), right = batch(n - 1);
        for (int i = 1; i < n; i++) {
            left = join(left, batch(i));
            right = join(batch(n - 1 - i), right);
        }
        verify(left, n, 1, VERIFIED);
        verify(right, n, 1, VERIFIED);

        PlanStep ab = join(batch(0), batch(1));
        PlanStep shared = join(new PlanStep.Repeat(ab, 1));
        PlanStep c = batch(2);
        verify(join(ab, c, shared, c, ab, new PlanStep.Repeat(c, 0), c), 3, 3, VERIFIED);
        verify(join(ab, c, c, shared, ab, c), 3, 3, INVALID);
        verify(join(shared, c, shared, c, shared, c), 3, 2, INVALID);
        verify(join(shared, c, shared, c), 3, 3, INVALID);
        var copies = new ArrayList<PlanStep>();
        for (int i = 0; i < 8192; i++) copies.add(batch(0));
        verify(new PlanStep.Sequence(copies), 1, copies.size(), VERIFIED);
    }

    private static CapturedRecipe.Candidate<Integer> choice(int resource, long amount, Integer returned,
                                                             boolean configured, boolean reusable) {
        return new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(resource, amount),
                returned, configured, reusable);
    }

    private static void slots() throws Exception {
        var inputs = new ArrayList<CapturedRecipe.Input<Integer>>();
        for (int i = 0; i < 300; i++) {
            var domain = new ArrayList<CapturedRecipe.Candidate<Integer>>();
            for (int j = 0; j < 160; j++) domain.add(choice(j, 1, null, false, false));
            switch (i) {
                case 1 -> domain.set(31, choice(31, 2, null, false, false));
                case 2 -> domain.set(31, choice(31, 2, 0, false, false));
                case 3 -> domain.set(31, choice(31, 2, 0, true, false));
                case 4 -> domain.set(31, choice(31, 2, 0, true, true));
                case 5 -> Collections.swap(domain, 30, 31);
                case 6 -> domain.remove(31);
                case 7, 8 -> domain.set(159, choice(159, 9, 158, false, false));
                case 9 -> domain.set(159, choice(159, 9, 159, false, false));
            }
            inputs.add(new CapturedRecipe.Input<>(i + 1L, domain, i % 2 == 0
                    ? CapturedRecipe.InputMode.MIXED : CapturedRecipe.InputMode.INDIVISIBLE));
        }
        var outputs = List.of(new CapturedRecipe.Amount<>(160, 1));
        var entry = new CapturedCatalog.Entry<>("s", "b", new CapturedRecipe<>(inputs, outputs, true, false));
        var proof = CapturedProof.capture(List.of(entry), true, 160, 1, Map.of(), Set.of(), Map.of(), false,
                true, GraphMode.FULL, null, CapturedBounds.Facts.empty(), WORK, MEMORY);
        var expected = new Pattern("s", "b", inputs, outputs, true, true);
        check(proof.snapshot().patterns().equals(List.of(expected)), "different normalized domain");
        var file = Files.createTempFile("cgse-shared-slots", ".cgd");
        try {
            write(file, proof);
            check(read(file).equals(proof), "slot round trip");
        } finally {
            Files.deleteIfExists(file);
        }
    }

    public static void main(String[] args) throws Exception {
        programs();
        slots();
    }
}
