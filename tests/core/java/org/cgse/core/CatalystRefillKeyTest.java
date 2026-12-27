// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;

/** All arithmetic, plan assembly and verification use a well-behaved key.
 * Simulate a provider's ordinary failure only when the optional post-cut tie-break re-reads it. */
public final class CatalystRefillKeyTest {
    private static final class Gate implements LongSupplier {
        final String mode;
        PlanningBudget b;
        boolean stopped,hit;
        Gate(String mode) { this.mode=mode; }
        @Override public long getAsLong() {
            if (!stopped && b!=null && b.diagnostics().contains("attempt=2; extra=0;") &&
                    StackWalker.getInstance().walk(s->s.anyMatch(f->f.getClassName().equals(RefillPreviewSelection.class.getName()) &&
                            f.getMethodName().equals("step")))) stopped=true;
            return stopped?1_000_000_000L:0;
        }
        void lookup() {
            if (!stopped || hit || !StackWalker.getInstance().walk(s->s.anyMatch(f->
                    f.getClassName().equals(PlanRetention.class.getName())&&f.getMethodName().equals("interruptedRefill")))) return;
            hit=true;
            switch(mode) {
                case "ordinary" -> throw new IllegalStateException("optional key lookup");
                case "cancel" -> throw new CancellationException("optional key lookup");
                case "fatal" -> throw new AssertionError("optional key lookup");
            }
        }
    }
    private record Key(String id,Gate gate) {
        @Override public String toString() {return id;}
        @Override public int hashCode() {if(gate!=null)gate.lookup();return id.hashCode();}
        @Override public boolean equals(Object other) {if(gate!=null)gate.lookup();return other instanceof Key k && k.id.equals(id);}
    }
    private static void probe(String mode) {
        var gate=new Gate(mode);
        var b=new PlanningBudget(1000,1_000_000,1_000_000,8192,64L<<20,()->false,gate,false);
        gate.b=b;
        var raw=new Key("R",gate);
        var goal=new Key("C",null);
        // The two immutable catalogs have equal raw keys with distinct identities in the fault cases.
        var shared=new GraphCompiler<>(List.of(new GraphRecipe<>("make","make",
                List.of(new GraphRecipe.Slot<>(raw,1)),Map.of(goal,1L))));
        var trials=new ArrayList<GraphPlanningWork<Key>>();
        var owner=new CatalystPlanningWork<Key>(new CatalystPolicy(16,10),b,policy->{
            var inventory = trials.isEmpty() || mode.equals("plain") ? shared :
                    new GraphCompiler<>(List.of(new GraphRecipe<>("make", "make",
                            List.of(new GraphRecipe.Slot<>(new Key("R", gate), 1)), Map.of(goal, 1L))));
            var child=new GraphPlanningWork<>(inventory,goal,1,Map.of(),true,true,b).catalysts(policy);
            trials.add(child);
            return child;
        });
        try {
            Throwable fault=null;
            try { while(!owner.step()) {} }
            catch(RuntimeException|Error e){fault=e;}
            System.out.println(mode+" done="+trials.size()+" stop="+gate.stopped+" lookup="+gate.hit+" fault="+fault);
            if (!gate.stopped || trials.size()!=2) throw new AssertionError("cut missed "+b.diagnostics());
            for(var trial:trials) {
                var p=trial.result();
                if(!p.missingExact().equals(Map.of(raw,BigInteger.ONE)))throw new AssertionError("trial "+p.missingExact());
                PlanVerifier.verify(p.fundedForVerification());
            }
            if (gate.hit == mode.equals("plain")) throw new AssertionError("wrong key comparison path");
            if(gate.hit && (mode.equals("cancel") || mode.equals("fatal"))) {
                if (!((mode.equals("cancel") && fault instanceof CancellationException) ||
                        (mode.equals("fatal") && fault instanceof AssertionError)) ||
                        !"optional key lookup".equals(fault.getMessage())) throw new AssertionError("lost signal",fault);
                return;
            }
            if(fault!=null)throw new AssertionError("post-cut read dropped both verified witnesses",fault);
            var answer=owner.result();
            if(answer.target()!=goal || answer.amount()!=1 || answer.feasible() ||
                    !answer.missingExact().equals(Map.of(raw,BigInteger.ONE))) throw new AssertionError("lost verified bill");
            PlanVerifier.verify(answer.fundedForVerification());
        } finally {
            owner.close();
            if (b.reservedBytes()!=0) throw new AssertionError("reserved="+b.reservedBytes());
        }
    }
    public static void main(String[] args) {
        for (String mode:args.length==0?new String[]{"plain","fatal","cancel","ordinary"}:args)probe(mode);
    }
}
