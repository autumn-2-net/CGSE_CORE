// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;
import java.util.concurrent.CancellationException;

/** A paid display belongs to the final selected receipt. Frozen input and actual stock
 * are replayed here independently of the planner, including all published alternatives. */
public final class RefillDisplayCancellationTest {
    private static final List<GraphRecipe<String>> ROWS = List.of(
            new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("A",1),
                    new GraphRecipe.Slot<>("feed",1)),Map.of("B",1L)),
            new GraphRecipe<>("return","return",List.of(new GraphRecipe.Slot<>("B",1)),Map.of("A",2L)),
            new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("A",10)),Map.of("G",1L)),
            new GraphRecipe<>("fuel","fuel",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("feed",2L)));

    private static void run(PlanStep step,GraphPlan<String> plan,Map<String,BigInteger> stock) {
        if (step instanceof PlanStep.Sequence seq) {
            for (var child : seq.children()) run(child,plan,stock);
        } else if (step instanceof PlanStep.Repeat repeat) {
            for (long n=0;n<repeat.times();n++) run(repeat.body(),plan,stock);
        } else if (step instanceof PlanStep.Batch batch) {
            var row=plan.recipes().get(batch.recipe());
            if (row==null || !ROWS.contains(row)) throw new AssertionError("foreign binding "+batch.recipe());
            for (long n=0;n<batch.runs();n++) {
                for (var e : row.inputs().entrySet())
                    if (stock.merge(e.getKey(),BigInteger.valueOf(-e.getValue()),BigInteger::add).signum()<0)
                        throw new AssertionError("unfunded prefix "+batch.recipe());
                row.outputs().forEach((k,v)->stock.merge(k,BigInteger.valueOf(v),BigInteger::add));
            }
        } else throw new AssertionError("unexpected step");
    }

    private static void replay(GraphPlan<String> plan,Map<String,Long> stock,boolean force) {
        if (!plan.target().equals("G") || plan.amount()!=1) throw new AssertionError("foreign request");
        var debt=new HashMap<String,BigInteger>();
        plan.initialExact().forEach((key,n)->{
            var amount=n.subtract(BigInteger.valueOf(stock.getOrDefault(key,0L)));
            if (amount.signum()>0) debt.put(key,amount);
        });
        if (!debt.equals(plan.missingExact()) || debt.containsKey("G") || plan.feasible()!=debt.isEmpty())
            throw new AssertionError("stock mismatch "+debt+" vs "+plan.missingExact());
        var paid=new HashMap<>(plan.initialExact());
        run(plan.steps(),plan,paid);
        var output=paid.getOrDefault("G",BigInteger.ZERO);
        if (output.signum()<=0 || force && output.compareTo(plan.initialExact().getOrDefault("G",BigInteger.ZERO))<=0)
            throw new AssertionError("no net target");
        for (var path : plan.refillCycles())
            if (path.isEmpty() || !ROWS.containsAll(path)) throw new AssertionError("foreign cycle");
        PlanVerifier.verify(plan.feasible()?plan:plan.fundedForVerification());
    }

    @SuppressWarnings("unchecked")
    static void test(String mode) throws Exception {
        boolean force=!mode.contains("Free");
        boolean cancel=mode.startsWith("cancel"),cut=mode.startsWith("cut");
        boolean funded=mode.startsWith("funded");
        Map<String,Long> stock=mode.contains("Target")?Map.of("G",1L):
                mode.contains("Partial")?Map.of("B",2L):funded?Map.of("B",5L):Map.of();
        var b=new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,()->false,System::nanoTime,mode.endsWith("Next"));
        var compiler=new GraphCompiler<>(ROWS);
        boolean owner=mode.contains("Owner");
        var direct=owner?null:new GraphPlanningWork<>(compiler,"G",1,stock,false,force,b).catalysts(CatalystPolicy.MINIMAL);
        var parent=!owner?null:new CatalystPlanningWork<String>(CatalystPolicy.STOCK,b,
                policy->new GraphPlanningWork<>(compiler,"G",1,stock,false,force,b).catalysts(policy));
        PlanningScheduler.Work<GraphPlan<String>> work=owner?parent:direct;
        java.util.function.BooleanSupplier step=owner?parent::step:direct::step;
        var display=work.getClass().getDeclaredField("display");
        display.setAccessible(true);
        GraphPlan<String> paid=null,answer=null;
        try {
            while (!step.getAsBoolean()) {
                var view=(RefillBoundaryDiagnostics<String>)display.get(work);
                if (view==null || view.result().refillCycles().isEmpty()) continue;
                paid=view.result();
                if (cancel) {
                    b.cancel();
                    if (mode.contains("Limit"))
                        work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                    else step.getAsBoolean();
                    throw new AssertionError("cancellation lost");
                }
                if (cut) {
                    answer=work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                    break;
                }
            }
            if (answer==null) answer=work.result();
            System.out.println(mode+" stock="+stock+" display="+(paid!=null)+" force="+force+" bill="+answer.missingExact()+
                    " cycles="+answer.refillCycles().size()+" options="+answer.alternatives().size()+" result="+answer.result());
            replay(answer,stock,force);
            for (var option:answer.alternatives()) replay(option,stock,force);
            if (funded || !force && stock.containsKey("G")) {
                if (!answer.feasible() || !answer.refillCycles().isEmpty() || paid!=null)
                    throw new AssertionError("funded plan should not go through refill display");
            } else if (mode.contains("Partial")) {
                if (answer.missingExact().isEmpty() || answer.missingExact().getOrDefault("B",BigInteger.ZERO).compareTo(BigInteger.valueOf(3))>0)
                    throw new AssertionError("ignored existing stock");
            } else {
                if (paid==null || cancel) throw new AssertionError("final display not reached");
                if (!PlanRetention.sameWitness(paid,answer) || answer.refillCycles().size()!=1 ||
                        !answer.missingExact().equals(Map.of("B",BigInteger.valueOf(5))) ||
                        answer.missingBoundary("B").source()!=GraphPlan.MissingSource.CYCLE_BOUNDARY ||
                        answer.alternatives().size()!=2 || paid.alternatives().size()!=answer.alternatives().size())
                    throw new AssertionError("final receipt lost");
                for (int i=0;i<paid.alternatives().size();i++)
                    if (!PlanRetention.sameWitness(paid.alternatives().get(i),answer.alternatives().get(i)))
                        throw new AssertionError("alternative changed");
            }
        } catch (CancellationException stop) {
            if (!cancel || paid==null) throw stop;
        } finally {
            work.close();
            if (b.reservedBytes()!=0) throw new AssertionError("residual "+b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = ("cancelLimit cancelLimitNext cancelLimitOwner cancelLimitOwnerNext cancelStep cancelStepOwner " +
                "cut cutOwner whole wholeOwner").split(" ");
        for (String mode:args) test(mode);
    }
}
