package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.cgse.core.CapturedRecipe.*;

/** Constraining each existing debit permits improvements without comparing unrelated units. */
public final class CapturedPaidSupportTest {
    public static void main(String[] args) {
        // Four indivisible choices per firing. Only key 9 needs external stock in this witness.
        // We give the engine the original stocks and price vectors, never the allocation.
        var stock = new int[]{239, 90, 24, 153, 84, 209, 48, 256, 0, 144};
        var prices = new int[][]{
                {8, 35, 5, 42, 9, 12, 2, 12},
                {6, 16, 0, 24, 5, 33, 8, 20, 7, 16, 2, 8},
                {9, 12, 1, 18, 7, 24, 8, 37, 4, 42},
                {3, 9, 8, 22, 0, 19}};
        var seed = new int[][]{{0, 4, 11, 2}, {3, 9, 1, 0, 4, 0}, {2, 5, 8, 0, 2}, {17, 0, 0}};
        var left = stock.clone();
        var inputs = new ArrayList<Input<Integer>>();
        for (int i = 0; i < prices.length; i++) {
            var row = new ArrayList<Candidate<Integer>>();
            int times = 0;
            for (int j = 0; j < prices[i].length; j += 2) {
                int key = prices[i][j], price = prices[i][j + 1], used = seed[i][j / 2];
                times += used;
                left[key] -= price * used;
                row.add(new Candidate<>(new Amount<>(key, price), null, false));
            }
            if (times != 17) throw new AssertionError("Broken independent assignment");
            inputs.add(new Input<>(1, row, InputMode.INDIVISIBLE));
        }
        Map<Integer, Long> initial = new LinkedHashMap<>();
        for (int i = 0; i < stock.length; i++) {
            if (i == 9 ? left[i] != -12 : left[i] < 0) throw new AssertionError("Broken witness");
            initial.put(i, (long) stock[i]);
        }
        var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>(10, 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("r", "r", recipe)));
        var budget = new PlanningBudget(0, 32768, 32768, 8192, 128L << 20, () -> false, System::nanoTime);
        budget.unitCompatibility(Objects::equals);
        try (var work = catalog.begin(10, 17, initial, false, true, budget)
                .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            PlanVerifier.verify(plan.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
            var bill = plan.missingExact();
            if (bill.size() != 1 || bill.containsKey(10) ||
                    bill.containsKey(9) && bill.get(9).longValueExact() > 12)
                throw new AssertionError("Dominated or unsupported payment " + bill);
            var proof = CapturedProof.verifyAgainst(work.certificate(5_000_000, 64L << 20),
                    work.proofTarget(5_000_000, 64L << 20), 5_000_000, 64L << 20);
            var verified = CountProof.Verdict.VERIFIED;
            if (!proof.anchored() || proof.coverage() != verified || proof.witnessPresent() ||
                    proof.execution() == verified || proof.conditional() != verified || proof.evidence() != verified ||
                    !proof.checked().containsAll(List.of(CapturedProof.Claim.ORIGINAL_INFEASIBLE,
                            CapturedProof.Claim.REFILL_TYPES, CapturedProof.Claim.REFILL_PARETO)))
                throw new AssertionError("Missing independent evidence " + proof.checked());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked terminal model");
    }
}
