package org.gtlcore.test;

import org.gtlcore.gtlcore.integration.ae2.graph.*;
import org.cgse.core.*;

import net.minecraft.server.level.ServerLevel;
import org.gtlcore.gtlcore.integration.ae2.common.ILongCraftConfirmMenu;
import net.minecraftforge.common.util.FakePlayerFactory;

import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.ICraftingService;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.menu.me.crafting.*;

import java.lang.reflect.Proxy;
import java.util.*;

/** Actual menu injections and addon summary serialization on isolated Forge. */
public final class PlanningUiProbe {

    static final class Host extends appeng.api.implementations.menuobjects.ItemMenuHost implements appeng.api.storage.ISubMenuHost, appeng.api.networking.security.IActionHost {

        private final IGridNode node;
        private GraphPlanningRequest failure;
        private GraphPlanningRequest retry;
        private int requests;

        Host(net.minecraft.world.entity.player.Player player, ReturnRoutingProbe fixture) {
            super(player, null, fixture.patterns.get(0).getDefinition().toStack());
            var loader = getClass().getClassLoader();
            var service = Proxy.newProxyInstance(loader, new Class<?>[]{ICraftingService.class}, (p, method, args) -> {
                if (!method.getName().equals("beginCraftingCalculation"))
                    return method.invoke(fixture.grid.getCraftingService(), args);
                check(fixture.target.equals(args[2]) && (long) args[3] == Long.MAX_VALUE, "menu changed long order");
                check(args[4] == CalculationStrategy.REPORT_MISSING_ITEMS, "menu changed missing strategy");
                if (++requests == 1) return failure;
                check(requests == 2, "duplicate retry launched another calculation");
                return retry = (GraphPlanningRequest) method.invoke(fixture.grid.getCraftingService(), args);
            });
            var grid = Proxy.newProxyInstance(loader, new Class<?>[]{IGrid.class}, (p, method, args) ->
                    method.getName().equals("getCraftingService") ? service : method.invoke(fixture.grid, args));
            node = (IGridNode) Proxy.newProxyInstance(loader, new Class<?>[]{IGridNode.class}, (p, method, args) ->
                    method.getName().equals("getGrid") ? grid : method.invoke(fixture.mounted, args));
        }

        @Override public IGridNode getActionableNode() { return node; }
        @Override public void returnToMainMenu(net.minecraft.world.entity.player.Player player, appeng.menu.ISubMenu menu) {}
        @Override public net.minecraft.world.item.ItemStack getMainMenuIcon() {return getItemStack();}
        @Override public boolean onBroadcastChanges(net.minecraft.world.inventory.AbstractContainerMenu menu) {return true;}
    }

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void run(ServerLevel level, ReturnRoutingProbe fixture) throws Exception {
        var player = FakePlayerFactory.getMinecraft(level);
        var previous = player.f_36096_;
        // Only a GraphPlanningRequest exercises the host's classified failure path.
        // Script its first failure, then forward the retry to the actual AE planner.
        var constructor = GraphPlanningRequest.class.getDeclaredConstructor(PlanningBudget.class);
        constructor.setAccessible(true);
        for (var error : List.of(new GraphPlanningFailure(PlanningStatus.infeasible(), "checked"),
                new GraphPlanningFailure(PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE), "unresolved"),
                new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT))) {
            var host = new Host(player, fixture);
            var menu = new CraftConfirmMenu(991, player.m_150109_(), host);
            var budget = new PlanningBudget(0, 1_000_000, () -> false);
            player.f_36096_ = menu;
            try {
                host.failure = constructor.newInstance(budget);
                host.failure.completeExceptionally(error);
                check(((ILongCraftConfirmMenu) menu).gtlcore$planLongAmountJob(
                        fixture.target, Long.MAX_VALUE, CalculationStrategy.REPORT_MISSING_ITEMS), "menu rejected long order");
                menu.m_38946_();
                var view = (GraphPlanMenu) menu;
                check(view.gtlcore$planningFailure().equals(GraphPlanningFailure.messageKey(error)), "menu lost classified failure");
                check(host.requests == 1 && menu.getPlan() == null && view.gtlcore$graphPlan() == null,
                        "failed calculation remained submit-ready");
                view.gtlcore$retryPlanning();
                check(host.requests == 2 && host.retry != null && host.retry != host.failure,
                        "retry did not restart calculation");
                view.gtlcore$retryPlanning();
                check(!host.retry.isCancelled() && host.requests == 2, "duplicate retry cancelled new job");
                menu.clearError();
                check(view.gtlcore$planningFailure().isEmpty(), "failure not reset");
            } finally {
                try { menu.m_6877_(player); }
                finally {
                    player.f_36096_ = previous;
                    if (host.retry != null) host.retry.cancel(true);
                    budget.closeMemory();
                }
            }
        }

        var pattern = fixture.patterns.get(0);
        String binding = PatternFingerprint.of(pattern);
        var recipe = new GraphRecipe<>(binding, binding, List.of(new GraphRecipe.Slot<>(fixture.raw, 1)), Map.of(fixture.plate, 1L, fixture.target, 1L));
        var original = new GraphPlan<>(fixture.target, 1, true, new PlanStep.Batch(binding, 1), Map.of(binding, recipe), Map.of(fixture.raw, 1L), Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        com.neuvillette.ae2ct.Config.CONFIG.setConfig(com.electronwill.nightconfig.core.CommentedConfig.inMemory());
        for (boolean fallback : new boolean[]{false,true}) for (var proof : Arrays.asList(null, new GraphPlan.SeedOptimality(0, 0, true, true, false), new GraphPlan.SeedOptimality(0, 0, false, false, true))) {
            var plan = new AeGraphPlan(original.withSeedOptimality(proof), Map.of(binding, pattern), Set.of(), Map.of(fixture.raw, 1L), fallback);
            var summary = CraftingPlanSummary.fromJob(fixture.grid, fixture.array.getActionSource(), plan);
            var copy = GraphPacketProbe.roundTrip(summary);
            check(Objects.equals(((GraphPlanSummaryView) copy).gtlcore$seedOptimality(), proof), "actual addon packet changed optimality");
            check(((GraphPlanSummaryView) copy).gtlcore$fallback() == fallback, "actual addon packet lost fallback marker");
            var legacy = CraftingPlanSummary.fromJob(fixture.grid, fixture.array.getActionSource(), plan.summaryView());
            var legacyCopy = GraphPacketProbe.roundTrip(legacy);
            check(((GraphPlanSummaryView) legacyCopy).gtlcore$graphPlanId() == null, "Legacy summary acquired graph identity");
            var tree = ((com.neuvillette.ae2ct.api.ICraftingPlanSummary) legacyCopy).getJob();
            check(tree.recipes.size() == 1 && !tree.recipes.get(0).inputs().isEmpty(), "Legacy tree lost recipes");
        }
        ReturnRoutingProbe.log("[Planning UI] PASS actual menu classified failure/retry/duplicate/long/strategy; GRAPH normal/fallback stub, LEGACY real recipes and packets");
    }
}
