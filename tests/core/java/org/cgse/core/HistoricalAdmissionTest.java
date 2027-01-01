// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Migrated from AdmissionLifecycleChecks-57a0f0140426; original source remains in tests/probes.
package org.cgse.core;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
public final class HistoricalAdmissionTest {
 static GraphRecipe<String> recipe(String id,String input,String output){return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(input,1)),Map.of(output,1L));}
 static GraphCompiler<String> compiler(int n){var recipes=new ArrayList<GraphRecipe<String>>();recipes.add(recipe("cycle-t","X","T"));recipes.add(recipe("cycle-x","T","X"));recipes.add(recipe("good-t","c0","T"));for(int i=0;i<n;i++)recipes.add(recipe("chain-"+i,"c"+(i+1),"c"+i));return new GraphCompiler<>(recipes);}
 static void run(int n,long limit,long memory,long cancelAt,boolean mustDeliver){
  var c=compiler(n);final PlanningBudget[] ref=new PlanningBudget[1];
  var cancelled=new AtomicBoolean();
  var budget=new PlanningBudget(0,limit,memory,()->{
   if(ref[0].nodes()>=cancelAt)cancelled.set(true);
   return cancelled.get();
  },System::nanoTime);ref[0]=budget;
  var work=new GraphPlanningWork<>(c,"T",1,Map.of("c"+n,1L),true,true,budget);
  GraphPlan<String> plan=null;
  try{
   while(!work.step()) {}
   plan=Objects.requireNonNull(work.result(),"Missing completed result");
  }catch(CancellationException expected){
   if(!cancelled.get())throw new AssertionError("Cancellation without a caller request",expected);
  }finally{work.close();work.close();}
  // chain-(n-1) ... chain-0, good-t spends only cN. The X/T cycle is unused.
  if(work.latest().status().originalInfeasible()||plan!=null&&plan.status().proof() == PlanningStatus.Proof.INFEASIBLE)
   throw new AssertionError("Funded chain reported infeasible n="+n+" memory="+memory);
  if(plan!=null&&plan.status().executable()){
   if(!"T".equals(plan.target())||plan.amount()!=1||!plan.preserveSeeds()||!plan.missingExact().isEmpty()
           ||!plan.initialExact().equals(Map.of("c"+n,BigInteger.ONE)))
    throw new AssertionError("Wrong chain order or initial inventory n="+n);
   var counts=plan.patternTimesExact();
   if(counts.size()!=n+1||!BigInteger.ONE.equals(counts.get("good-t")))throw new AssertionError("Missing delivery");
   for(int i=0;i<n;i++)if(!BigInteger.ONE.equals(counts.get("chain-"+i)))throw new AssertionError("Missing step "+i);
   PlanVerifier.verify(plan);PlanVerifier.verifyRuntimeInventory(plan);
  }
  if(budget.reservedBytes()!=0)throw new AssertionError("leak n="+n+" bytes="+budget.reservedBytes()+" cancelAt="+cancelAt);
  if(mustDeliver&&(plan==null||!plan.status().executable()))throw new AssertionError("funded chain missed " + (plan==null?"null":plan.status())+" "+budget.diagnostics());
  System.out.println("n="+n+" memory="+memory+" cancelAt="+cancelAt+" result="+(plan==null?"CANCELLED":plan.status())+" work="+budget.nodes()+" bytes="+budget.reservedBytes());
 }
 public static void main(String[]args){
  run(800,500_000,128L<<20,Long.MAX_VALUE,true);run(2000,2_000_000,128L<<20,Long.MAX_VALUE,true);run(7000,4_000_000,128L<<20,Long.MAX_VALUE,true);
  for(int n:new int[]{800,2000})for(long point:new long[]{0,1_000,10_000,50_000,105_000,150_000,210_000,250_000,500_000})run(n,4_000_000,128L<<20,point,false);
  for(long memory:new long[]{128L<<10,512L<<10,2L<<20,16L<<20})run(2000,2_000_000,memory,Long.MAX_VALUE,false);
 }
}
