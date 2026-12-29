package org.gtlcore.gtlcore.integration.ae2.graph;

import org.gtlcore.gtlcore.config.ConfigHolder;
import org.cgse.core.*;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.crafting.pattern.AEProcessingPattern;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.item.Items;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Real host RequestWork, current binding maps and emitted/used accounting. */
final class GraphPlanReuseIntegrationTest {
    static void run(AEKey input, AEKey output) throws Exception {
        var priorConfig = ConfigHolder.INSTANCE;
        try {
            ConfigHolder.INSTANCE = new ConfigHolder();
            ConfigHolder.INSTANCE.diagnostics.ae2GraphDiagnosticLogging = false;
            ConfigHolder.INSTANCE.ae.ae2GraphFallback = false;
            ConfigHolder.INSTANCE.ae.ae2GraphPlannerThreads = 1;
            ConfigHolder.INSTANCE.ae.ae2GraphGlobalMemoryMiB = 32;
            ConfigHolder.INSTANCE.ae.ae2GraphPlannerMemoryMiB = 32;
            ConfigHolder.INSTANCE.ae.ae2GraphPlannerTimeoutMs = 0;
            ConfigHolder.INSTANCE.ae.ae2GraphPlannerMaxSteps = 1_000_000;
            var firstBinding = pattern(input, output);
            var currentBinding = pattern(input, output);
            check(firstBinding != currentBinding && PatternFingerprint.of(firstBinding).equals(PatternFingerprint.of(currentBinding)),
                    "fresh equivalent binding setup");
            var first = solve(input, output, firstBinding, 10, Set.of(input), 3, CalculationStrategy.REPORT_MISSING_ITEMS, null);
            check(!first.simulation() && first.reuseCandidate() != null, "full initial request must export handle");
            check(first.usedItems().get(input) == 6 && first.emittedItems().get(input) == 0, "initial extraction setup");
            var current = solve(input, output, currentBinding, 4, Set.of(input), 3, CalculationStrategy.REPORT_MISSING_ITEMS, first);
            check(current.reuseCandidate() != null, "new RequestWork must actually pass the opaque candidate to CGSE");
            check(current.graph().steps() == first.graph().steps(), "same immutable execution program");
            check(current.bindings().get(PatternFingerprint.of(currentBinding)) == currentBinding,
                    "assembly must bind current prepared snapshot, not old pattern objects");
            check(current.usedItems().get(input) == 4 && current.emittedItems().get(input) == 2,
                    "emission must be recalculated from current stock");
            check(current.patternTimes().get(currentBinding) == 3, "pattern counts use current binding");
            var removedEmission = solve(input, output, currentBinding, 4, Set.of(), 3,
                    CalculationStrategy.REPORT_MISSING_ITEMS, first);
            check(removedEmission.simulation() && removedEmission.reuseCandidate() == null,
                    "removed external supply must not retain previous emitted funding or handle");
            var reduced = solve(input, output, currentBinding, 4, Set.of(), 3, CalculationStrategy.CRAFT_LESS, first);
            check(!reduced.simulation() && reduced.finalOutput().amount() == 2 &&
                    reduced.reuseCandidate() == null, "craft-less quantity cannot export original full request handle");
            var changedAmount = solve(input, output, currentBinding, 10, Set.of(input), 4,
                    CalculationStrategy.REPORT_MISSING_ITEMS, first);
            check(changedAmount.graph().steps() != first.graph().steps() && changedAmount.finalOutput().amount() == 4, "new requested amount must search its own plan");
            changedBeforePublication(input, output, currentBinding);
            alternateStockBeforePublication(input, output, currentBinding);
            System.out.println("GraphPlanReuseIntegrationTest: PASS");
        } finally {
            GraphSnapshots.stop(null);
            CraftingEngineRouter.stop(null);
            ConfigHolder.INSTANCE = priorConfig;
        }
    }

    private static AeGraphPlan solve(AEKey input, AEKey output, IPatternDetails binding, long stock,
                                     Set<AEKey> external, long amount, CalculationStrategy strategy,
                                     AeGraphPlan previous) throws Exception {
        var grid = new GraphCaptureCacheTest(List.of(binding), external);
        grid.stock(input, stock);
        var result = grid.plan(amount, strategy, previous, ignored -> {});
        check(result.graph().target().equals(output), "wrong target");
        if (!result.simulation()) PlanVerifier.verify(result.graph());
        return result;
    }

    /** An initially absent ingredient arrives after capture but before server review. */
    private static void changedBeforePublication(AEKey input, AEKey output, IPatternDetails binding) throws Exception {
        var grid = new GraphCaptureCacheTest(List.of(binding), Set.of());
        grid.stock(input, 1);
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        var plan = grid.plan(3, CalculationStrategy.REPORT_MISSING_ITEMS, null, pass -> {
            checks.incrementAndGet();
            if (pass == 1) grid.stock(input, 6);
        });
        check(checks.get() == 2 && !plan.simulation() && plan.usedItems().get(input) == 6,
                "Stale shortage published after stock arrived");
        check(plan.useJit() && plan.graph().target().equals(output), "Lost executor or target");
        PlanVerifier.verify(plan.graph());
    }

    /** The previous preview used two ingots. Three logs can fund the same output independently. */
    private static void alternateStockBeforePublication(AEKey input, AEKey output, IPatternDetails binding) throws Exception {
        AEKey log = AEItemKey.of(Items.OAK_LOG), unrelated = AEItemKey.of(Items.STICK);
        var second = pattern(log, 3, output);
        var catalog = new CapturedPatternCatalog(List.of(), 0);
        var structure = new GtlPatternCatalog.Structure(catalog, Set.of(input, log, output), Set.of(), Set.of(), false, Map.of(), 0);
        var initial = new GtlPatternCatalog.Snapshot(structure, Map.of(input, 1L, log, 1L), Set.of(), 0, false);
        var enough = new GtlPatternCatalog.Snapshot(structure, Map.of(input, 1L, log, 3L), Set.of(), 0, true);
        var partial = new GtlPatternCatalog.Snapshot(structure, Map.of(input, 1L, log, 2L), Set.of(), 0, true);
        var noise = new GtlPatternCatalog.Snapshot(structure, Map.of(input, 1L, log, 1L, unrelated, 9L), Set.of(), 0, true);
        var preview = new GraphPlan<>(output, 1, true, new PlanStep.Sequence(List.of()), Map.of(),
                Map.of(input, 2L), Map.of(), Map.of(input, 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        check(initial.sameSources(enough) && initial.affectsPreview(enough, preview), "existing alternative grew from 1 to 3");
        check(!enough.affectsPreview(initial, preview) && !initial.affectsPreview(noise, preview), "unselected shrink or noise");
        var shared = new GraphPlan<>(output, 1, true, new PlanStep.Sequence(List.of()), Map.of(),
                Map.of(input, 2L, log, 1L), Map.of(), Map.of(input, 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        check(initial.affectsPreview(enough, shared) && !enough.affectsPreview(initial, shared),
                "the second route needs more of the same already-funded input");
        var max = BigInteger.valueOf(Long.MAX_VALUE);
        var wide = new GtlPatternCatalog.Snapshot(structure, PlanningInventory.exactSnapshot(
                Map.of(input, BigInteger.ONE, log, max.add(BigInteger.ONE))), Set.of(), 0, true);
        var wider = new GtlPatternCatalog.Snapshot(structure, PlanningInventory.exactSnapshot(
                Map.of(input, BigInteger.ONE, log, max.add(BigInteger.TWO))), Set.of(), 0, true);
        check(wide.stock().equals(wider.stock()) && wide.affectsPreview(wider, preview) &&
                !wider.affectsPreview(wide, preview), "saturated long views hid the exact stock change");

        for (var update : List.of(enough, noise, partial)) {
            var grid = new GraphCaptureCacheTest(List.of(binding, second), Set.of());
            initial.stock().forEach(grid::stock);
            var checks = new java.util.concurrent.atomic.AtomicInteger();
            var plan = grid.plan(1, CalculationStrategy.REPORT_MISSING_ITEMS, null, pass -> {
                checks.incrementAndGet();
                if (pass == 1) {
                    if (update == noise) grid.stock(unrelated, 9);
                    else grid.stock(log, update.stock().get(log));
                } else if (update == partial) grid.stock(log, 3);
            });
            check(checks.get() == (update == noise ? 1 : 2), "Stock must trigger at most one retry and unrelated changes none");
            if (update == enough) {
                check(!plan.simulation() && plan.usedItems().get(log) == 3 && plan.usedItems().get(input) == 0,
                        "old bill survived a funded alternative");
                PlanVerifier.verify(plan.graph());
            } else {
                check(plan.simulation() && plan.graph().missingExact().size() == 1 &&
                        plan.graph().missingExact().containsValue(BigInteger.ONE), "lost the one-item shortage");
                if (update == noise) check(plan.missingItems().get(input) == 1, "initial bill must miss an ingot");
                var order = plan.graph();
                PlanVerifier.verify(new GraphPlan<>(order.target(), order.amount(), order.preserveSeeds(), order.steps(),
                        order.recipes(), order.initialExact(), order.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
                for (var entry : order.initialExact().entrySet()) {
                    BigInteger funded = BigInteger.valueOf(update.stock().getOrDefault(entry.getKey(), 0L));
                    check(entry.getValue().subtract(funded).max(BigInteger.ZERO)
                            .equals(order.missingExact().getOrDefault(entry.getKey(), BigInteger.ZERO)),
                            "Preview does not match the captured stock");
                }
            }
        }
        System.out.println("Preview stock passed, alternate=1->3, unrelated=0 retries, churn=1 retry, exact wide amounts");
    }

    private static IPatternDetails pattern(AEKey input, AEKey output) {
        return pattern(input, 2, output);
    }

    private static IPatternDetails pattern(AEKey input, long count, AEKey output) {
        var nbt = new CompoundTag();
        var inputs = new ListTag();
        var outputs = new ListTag();
        inputs.add(GenericStack.writeTag(new GenericStack(input, count)));
        outputs.add(GenericStack.writeTag(new GenericStack(output, 1)));
        nbt.put("in", inputs);
        nbt.put("out", outputs);
        return new AEProcessingPattern(AEItemKey.of(Items.PAPER, nbt));
    }

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
