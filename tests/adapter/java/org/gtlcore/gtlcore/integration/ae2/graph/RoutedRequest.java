package org.gtlcore.gtlcore.integration.ae2.graph;

import org.cgse.core.GraphJobRuntime;
import org.cgse.core.PlanningBudget;
import org.cgse.core.PlanningScheduler;
import org.cgse.core.RequestPlanningWork;

import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.pattern.AEProcessingPattern;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.item.Items;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Exercise the host contract between capture and publication on a test-owned scheduler.
 * Router.begin owns its scheduler and world callbacks, so a single constructor bridge
 * admits the same job here for deterministic failures. GraphCaptureCacheTest covers begin.
 */
class RoutedRequest implements PlanningScheduler.Work<ICraftingPlan> {
    private final PlanningScheduler.Work<ICraftingPlan> work;
    final GraphPlanningRequest request;

    @SuppressWarnings("unchecked")
    RoutedRequest(CompletableFuture<GtlPatternCatalog.Snapshot> capture, AEKey target, long amount,
                  PlanningBudget budget) throws ReflectiveOperationException {
        request = new GraphPlanningRequest(budget);
        var constructor = Class.forName(CraftingEngineRouter.class.getName() + "$RequestWork")
                .getDeclaredConstructor(IGrid.class, CompletableFuture.class, AEKey.class, long.class,
                        CalculationStrategy.class, PlanningBudget.class, GraphJobRuntime.ReplanCheckpoint.class,
                        boolean.class, GraphPlanningRequest.class, RequestPlanningWork.ReuseCandidate.class);
        constructor.setAccessible(true);
        work = (PlanningScheduler.Work<ICraftingPlan>) constructor.newInstance(null, capture, target, amount,
                CalculationStrategy.REPORT_MISSING_ITEMS, budget, null, true, request, null);
    }

    static AEProcessingPattern pattern(AEKey input, long consumed, AEKey output, long produced) {
        var tag = new CompoundTag();
        var inputs = new ListTag();
        var outputs = new ListTag();
        inputs.add(GenericStack.writeTag(new GenericStack(input, consumed)));
        outputs.add(GenericStack.writeTag(new GenericStack(output, produced)));
        tag.put("in", inputs);
        tag.put("out", outputs);
        return new AEProcessingPattern(AEItemKey.of(Items.PAPER, tag));
    }

    static CompletableFuture<GtlPatternCatalog.Snapshot> capture(AEProcessingPattern pattern,
            Map<AEKey, Long> stock, boolean bounded, PlanningBudget budget) {
        var available = new KeyCounter();
        stock.forEach(available::add);
        var values = PatternFingerprint.capture(pattern);
        var capture = new GtlPatternCatalog.CandidateCapture(pattern, values, available, null, budget);
        while (!capture.step()) {}
        var entry = new CapturedPatternCatalog.Entry(pattern, values, 0, capture.result());
        var catalog = new CapturedPatternCatalog(List.of(entry), entry.pattern().size());
        var keys = Set.of(values.inputs().get(0).choices().get(0).stack().what(), pattern.getPrimaryOutput().what());
        var structure = new GtlPatternCatalog.Structure(catalog, keys, Set.of(), Set.of(), bounded, Map.of(), 0);
        return CompletableFuture.completedFuture(new GtlPatternCatalog.Snapshot(structure, stock, Set.of(), 0, false));
    }

    @Override public boolean advance(PlanningScheduler.Slice slice) { return work.advance(slice); }
    @Override public ICraftingPlan limited(PlanningBudget.Exhausted limit) { return work.limited(limit); }
    @Override public PlanningBudget activeBudget() { return work.activeBudget(); }
    @Override public CompletableFuture<?> waitingFor() { return work.waitingFor(); }
    @Override public ICraftingPlan result() { return work.result(); }
    @Override public void close() { work.close(); }
}
