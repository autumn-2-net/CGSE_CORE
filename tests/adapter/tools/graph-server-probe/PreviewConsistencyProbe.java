package org.gtlcore.test;

import org.gtlcore.gtlcore.integration.ae2.graph.*;
import org.cgse.core.*;
import org.gtlcore.gtlcore.config.AEGraphInventoryLockBehavior;
import org.gtlcore.gtlcore.integration.ae2.common.IConfirmStartMenu;
import org.gtlcore.gtlcore.integration.ae2.common.ILongCraftConfirmMenu;
import org.gtlcore.gtlcore.integration.ae2.crafting.ManualCraftingInventoryLock;
import appeng.api.config.Actionable;
import appeng.api.crafting.*;
import appeng.api.networking.*;
import appeng.api.networking.crafting.*;
import appeng.api.networking.security.IActionSource;
import appeng.api.networking.storage.IStorageService;
import appeng.api.stacks.*;
import appeng.api.storage.MEStorage;
import appeng.menu.me.crafting.*;
import appeng.me.service.CraftingService;
import appeng.crafting.execution.CraftingSubmitResult;
import com.google.common.collect.ImmutableSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Items;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.concurrent.CompletableFuture;
import java.math.BigInteger;
import java.util.*;

public final class PreviewConsistencyProbe {
    static int problems, queries, mutations, submissions, calculations;
    static long stock;
    static boolean strict;
    static IGridNode actualNode;
    static AEKey raw=AEItemKey.of(Items.f_42416_), output=AEItemKey.of(Items.f_42597_);
    static void check(boolean ok,String name){ if(!ok)problems++; System.out.println("[Preview Consistency] "+(ok?"PASS ":"BUG ")+name); }
    static Object proxy(Class<?> type, InvocationHandler h){return Proxy.newProxyInstance(type.getClassLoader(),new Class[]{type},h);}
    public static void run(ServerLevel level, boolean fixed, IGridNode fixtureNode) {
        actualNode=fixtureNode;
        strict=fixed; problems=queries=mutations=submissions=calculations=0;
        com.neuvillette.ae2ct.Config.CONFIG.setConfig(com.electronwill.nightconfig.core.CommentedConfig.inMemory());
        var storage=new MEStorage(){
            public net.minecraft.network.chat.Component getDescription(){return raw.getDisplayName();}
            public void getAvailableStacks(KeyCounter counter){queries++;counter.add(raw,stock);}
            public long extract(AEKey key,long amount,Actionable mode,IActionSource source){queries++;if(mode==Actionable.MODULATE)mutations++; return key.equals(raw)?Math.max(0,Math.min(stock,amount)):0;}
        };
        var service=(IStorageService)proxy(IStorageService.class,(p,m,x)->{
            if(m.getName().equals("getInventory"))return storage;
            if(m.getName().equals("getCachedInventory")){var counter=new KeyCounter();storage.getAvailableStacks(counter);return counter;}
            return null;
        });
        var crafting = new Service(service, storage);
        var grid=(IGrid)proxy(IGrid.class,(p,m,x)->m.getName().equals("getStorageService")?service:m.getName().equals("getCraftingService")?crafting:m.invoke(actualNode.getGrid(),x));
        var source=(IActionSource)proxy(IActionSource.class,(p,m,x)->Optional.empty());
        var max=BigInteger.valueOf(Long.MAX_VALUE);
        for(int kind=0;kind<3;kind++) {
            long in=kind==0?2:1, out=kind==0?3:1;
            var count=kind==0?max:BigInteger.valueOf(100);
            var initial=count.multiply(BigInteger.valueOf(in));
            var used=kind==0?max:BigInteger.TEN;
            var missing=initial.subtract(used);
            boolean emitted=kind==2;
            var pattern=PatternDetailsHelper.decodePattern(PatternDetailsHelper.encodeProcessingPattern(new GenericStack[]{new GenericStack(raw,in)},new GenericStack[]{new GenericStack(output,out)}),level);
            var recipe=new GraphRecipe<AEKey>("r","r",List.of(new GraphRecipe.Slot<>(raw,in)),Map.of(output,out));
            var graph=new GraphPlan<AEKey>(output,count.longValueExact(),true,PlanStep.batch("r",count),Map.of("r",recipe),Map.of(raw,initial),Map.of(),emitted?Map.of():Map.of(raw,missing),emitted?GraphPlan.Result.FEASIBLE:GraphPlan.Result.MISSING_INPUT,0,0);
            var plan=new AeGraphPlan(graph,Map.of("r",pattern),emitted?Set.of(raw):Set.of(),Map.of(raw,used.longValueExact()));
            stock=kind==0?Long.MAX_VALUE:0;
            int before=queries;
            var summary=CraftingPlanSummary.fromJob(grid,source,plan);
            var rawEntry=summary.getEntries().stream().filter(e->e.getWhat().equals(raw)).findFirst().orElseThrow();
            var outputEntry=summary.getEntries().stream().filter(e->e.getWhat().equals(output)).findFirst().orElseThrow();
            check(rawEntry.getStoredAmount()==used.longValueExact(),"snapshot stored kind="+kind+" got="+rawEntry.getStoredAmount()+" expected="+used);
            check(rawEntry.getMissingAmount()==(emitted?0:ExactAmounts.capped(missing)),"snapshot missing kind="+kind+" got="+rawEntry.getMissingAmount());
            check(outputEntry.getCraftAmount()==ExactAmounts.capped(count.multiply(BigInteger.valueOf(out))),"exact output multiplication kind="+kind+" got="+outputEntry.getCraftAmount());
            check(queries==before,"summary does not resample inventory kind="+kind+" queries="+(queries-before));
            GraphPacketProbe.roundTrip(summary);
        }
        if(strict)try { menu(level,grid,storage,source,crafting); } catch(Throwable e){e.printStackTrace();throw new RuntimeException(e);}
        check(mutations==(strict?1:0),"only the accepted submission transfers inventory");
        System.out.println("[Preview Consistency] COMPLETE problems="+problems+" strict="+strict);
        if(strict&&problems>0)throw new AssertionError("preview inconsistencies="+problems);
    }
    // Confirmation validates registered providers through CraftingService. Keep that
    // real service and control only asynchronous planning and physical acceptance.
    static final class Service extends CraftingService {
        private final MEStorage inventory;
        private CompletableFuture<ICraftingPlan> pending;
        private ICraftingSubmitResult forcedError;
        private long requestedAmount;
        private CalculationStrategy requestedStrategy;

        Service(IStorageService storage, MEStorage inventory) {
            super(actualNode.getGrid(), storage, actualNode.getGrid().getEnergyService());
            this.inventory = inventory;
        }

        @Override public ImmutableSet<ICraftingCPU> getCpus() { return ImmutableSet.of(); }

        @Override
        public CompletableFuture<ICraftingPlan> beginCraftingCalculation(net.minecraft.world.level.Level level,
                ICraftingSimulationRequester requester, AEKey key, long amount, CalculationStrategy strategy) {
            check(output.equals(key) && (pending == null || pending.isDone()), "one active calculation for the requested output");
            calculations++;
            requestedAmount = amount;
            requestedStrategy = strategy;
            return pending = new CompletableFuture<>();
        }

        @Override
        public ICraftingSubmitResult submitJob(ICraftingPlan plan, ICraftingRequester requester,
                ICraftingCPU cpu, boolean prioritizePower, IActionSource source) {
            submissions++;
            if (forcedError != null) return forcedError;
            long need = plan.usedItems().get(raw);
            long available = ManualCraftingInventoryLock.limitExtraction(inventory, raw, Math.min(stock, need), source);
            if (available < need) return CraftingSubmitResult.missingIngredient(new GenericStack(raw, need - available));
            stock -= need;
            mutations++;
            return CraftingSubmitResult.successful(null);
        }

        void finishProviderScan(CraftConfirmMenu menu) {
            // A cold provider check may span broadcasts. Stop as soon as the menu
            // requests fresh stock or the provider check releases the submission.
            long start = System.nanoTime();
            while (pending.isDone() && ((IConfirmStartMenu) menu).gtlcore$isSubmitting()) {
                if (System.nanoTime() - start > 5_000_000_000L) throw new AssertionError("Provider scan stalled");
                menu.m_38946_();
            }
        }

        void deliver(CraftConfirmMenu menu, AeGraphPlan plan) {
            if (pending == null || plan.finalOutput().amount() != requestedAmount || !pending.complete(plan))
                throw new AssertionError("Menu lost, cancelled, or resized its pending request");
            menu.m_38946_();
        }
    }

    static final class Host extends appeng.api.implementations.menuobjects.ItemMenuHost implements appeng.api.storage.ISubMenuHost,appeng.api.networking.security.IActionHost {
        final IGridNode node;
        Host(net.minecraft.world.entity.player.Player player,IGrid grid){super(player,null,((AEItemKey)raw).toStack());node=(IGridNode)proxy(IGridNode.class,(p,m,x)->m.getName().equals("getGrid")?grid:m.invoke(actualNode,x));}
        public IGridNode getActionableNode(){return node;}
        public void returnToMainMenu(net.minecraft.world.entity.player.Player p,appeng.menu.ISubMenu m){}
        public net.minecraft.world.item.ItemStack getMainMenuIcon(){return getItemStack();}
        public boolean onBroadcastChanges(net.minecraft.world.inventory.AbstractContainerMenu m){return true;}
    }
    static AeGraphPlan plan(ServerLevel level,long used,long missing) {
        var pattern=PatternDetailsHelper.decodePattern(PatternDetailsHelper.encodeProcessingPattern(new GenericStack[]{new GenericStack(raw,1)},new GenericStack[]{new GenericStack(output,1)}),level);
        var recipe=new GraphRecipe<AEKey>("r","r",List.of(new GraphRecipe.Slot<>(raw,1)),Map.of(output,1L));
        var graph=new GraphPlan<AEKey>(output,used+missing,true,new PlanStep.Batch("r",used+missing),Map.of("r",recipe),Map.of(raw,used+missing),Map.of(),missing==0?Map.of():Map.of(raw,missing),missing==0?GraphPlan.Result.FEASIBLE:GraphPlan.Result.MISSING_INPUT,0,0);
        return new AeGraphPlan(graph,Map.of("r",pattern),Set.of(),Map.of(raw,used));
    }
    static void menu(ServerLevel level, IGrid grid, MEStorage storage, IActionSource source, Service crafting) {
        var cfg = org.gtlcore.gtlcore.config.ConfigHolder.INSTANCE.ae;
        boolean previousLock = cfg.enableAe2ManualCraftingInventoryLock;
        boolean previousMissing = cfg.enableAe2MissingCrafting;
        var behavior = cfg.ae2GraphInventoryLockBehavior;
        var player = net.minecraftforge.common.util.FakePlayerFactory.getMinecraft(level);
        var previousMenu = player.f_36096_;
        var menu = new CraftConfirmMenu(991, player.m_150109_(), new Host(player, grid));
        var planner = (ILongCraftConfirmMenu) menu;
        var view = (GraphPlanMenu) menu;
        var confirmation = (IConfirmStartMenu) menu;
        player.f_36096_ = menu;
        stock = 10;
        var request = new KeyCounter();
        request.add(raw, 7);
        var lock = ManualCraftingInventoryLock.tryAcquire(storage, request, source);
        try {
            if (lock == null) throw new AssertionError("Foreign reservation failed");
            cfg.enableAe2ManualCraftingInventoryLock = true;
            cfg.ae2GraphInventoryLockBehavior = AEGraphInventoryLockBehavior.DYNAMIC;
            cfg.enableAe2MissingCrafting = false;
            var strategy = CalculationStrategy.REPORT_MISSING_ITEMS;
            check(planner.gtlcore$planLongAmountJob(output, 10, strategy), "menu accepted initial order");
            var graph = plan(level, 10, 0);
            crafting.deliver(menu, graph);
            var originalSummary = menu.getPlan();
            check(originalSummary != null && view.gtlcore$graphPlan() == graph, "conflicting reservation does not block graph preview");
            int previewReads = queries;
            for (long available : new long[]{0, 3, 10, Long.MAX_VALUE, 10}) {
                stock = available;
                for (int i = 0; i < 25; i++) menu.m_38946_();
            }
            check(menu.getPlan() == originalSummary && calculations == 1 && submissions == 0 && mutations == 0,
                    "preview remains stable and never recalculates, submits, or extracts");
            check(previewReads == queries && confirmation.gtlcore$getLiveStored() == null,
                    "graph preview does not stream changing live inventory");
            check(view.gtlcore$planningFailure().isEmpty(), "no reservation planning error");
            check(ManualCraftingInventoryLock.limitExtraction(storage, raw, 10, source) == 3, "preview does not acquire a lock");
            menu.startJob();
            crafting.finishProviderScan(menu);
            check(submissions == 1 && calculations == 2 && mutations == 0,
                    "only clicking Start checks stock and requests one refresh");
            check(!crafting.pending.isDone() && menu.getPlan() == null && !menu.isAutoStart() && view.gtlcore$planningFailure().isEmpty(),
                    "short submit refreshes instead of showing a planning error or auto-starting");
            var pending = crafting.pending;
            menu.startJob();
            menu.m_38946_();
            check(pending == crafting.pending && !pending.isDone() && calculations == 2 && submissions == 1,
                    "duplicate Start does not cancel the active refresh");
            graph = plan(level, 3, 7);
            crafting.deliver(menu, graph);
            check(view.gtlcore$graphPlan() == graph && menu.getPlan() != null && !confirmation.gtlcore$isSubmitting(),
                    "refreshed missing preview publishes normally");
            check(((GraphPlanSummaryView) menu.getPlan()).gtlcore$graphPlanId().equals(graph.id()),
                    "menu result and summary share one identity");
            var entry = menu.getPlan().getEntries().stream().filter(e -> e.getWhat().equals(raw)).findFirst().orElseThrow();
            check(entry.getStoredAmount() == 3 && entry.getMissingAmount() == 7, "locked preview preserves captured available/missing split");
            check(ManualCraftingInventoryLock.limitExtraction(storage, raw, 10, source) == 3, "missing preview does not hold inventory");

            stock = 20;
            check(planner.gtlcore$planLongAmountJob(output, 10, strategy), "menu accepted replenished order");
            crafting.deliver(menu, plan(level, 10, 0));
            crafting.forcedError = CraftingSubmitResult.CPU_BUSY;
            menu.startJob();
            crafting.finishProviderScan(menu);
            crafting.forcedError = null;
            check(submissions == 2 && calculations == 3 && mutations == 0, "CPU errors do not consume inventory or force a refresh");
            menu.clearError();
            menu.startJob();
            crafting.finishProviderScan(menu);
            check(stock == 10 && submissions == 3 && mutations == 1 && calculations == 3,
                    "successful Start consumes exactly once without recalculation");
            check(ManualCraftingInventoryLock.limitExtraction(storage, raw, 10, source) == 3,
                    "submission lock is released while foreign reservation remains");

            stock = 0;
            check(planner.gtlcore$planLongAmountJob(output, Long.MAX_VALUE, strategy), "menu accepted long order");
            menu.setAutoStart(true);
            crafting.deliver(menu, plan(level, Long.MAX_VALUE, 0));
            crafting.finishProviderScan(menu);
            check(submissions == 4 && calculations == 5 && !crafting.pending.isDone() && !menu.isAutoStart(),
                    "auto-start shortage retains one refresh and disables further auto-start");
            check(crafting.requestedAmount == Long.MAX_VALUE && crafting.requestedStrategy == strategy,
                    "refresh preserves long order and strategy");
            crafting.deliver(menu, plan(level, 0, Long.MAX_VALUE));
            for (int i = 0; i < 30; i++) menu.m_38946_();
            check(calculations == 5 && submissions == 4 && !confirmation.gtlcore$isSubmitting() && menu.getPlan().isSimulation(),
                    "refreshed missing preview requires confirmation and remains stable");
        } finally {
            try { menu.m_6877_(player); }
            finally {
                player.f_36096_ = previousMenu;
                cfg.enableAe2ManualCraftingInventoryLock = previousLock;
                cfg.ae2GraphInventoryLockBehavior = behavior;
                cfg.enableAe2MissingCrafting = previousMissing;
                try {
                    stock = 10;
                    check(ManualCraftingInventoryLock.limitExtraction(storage, raw, 10, source) == 3,
                            "close releases own reservation and keeps foreign reservation");
                } finally { if (lock != null) lock.close(); }
            }
        }
    }
}
