// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Observe a real suspended state-tool recovery. No solver field is written. */
public final class CapturedSourceTransferTest {
    private static CapturedRecipe.Input<String> ordinary(String key, long amount) {
        return new CapturedRecipe.Input<>(amount, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>(key, 1), null, false)));
    }

    private static CapturedRecipe.Input<String> tool(String key, StateFamily<String> family) {
        return new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>(key, 1), family.nominalAfterOne(key), false, false, family)),
                CapturedRecipe.InputMode.INDIVISIBLE);
    }

    private static CapturedCatalog.Entry<String> entry(String id, List<CapturedRecipe.Input<String>> inputs, String output) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                List.of(new CapturedRecipe.Amount<>(output, 1)), false, false));
    }

    private record Worn() implements StateFamily<String> {
        public String id() { return "finite-tool"; }
        public boolean accepts(String key) { return key.startsWith("tool:"); }
        public long capacity(String key) { return accepts(key) ? Long.parseLong(key.substring(5)) : 0; }
        public String nominalAfterOne(String key) { return capacity(key) <= 1 ? null : "tool:" + (capacity(key) - 1); }
    }

    private static Object read(Object owner,String field) throws ReflectiveOperationException {
        var f=owner.getClass().getDeclaredField(field);
        f.setAccessible(true);
        return f.get(owner);
    }

    @SuppressWarnings("unchecked")
    private static void test(String mode) throws ReflectiveOperationException {
        boolean next=mode.endsWith("Next"),whole=mode.startsWith("whole"),early=mode.startsWith("early");
        boolean cancel=mode.startsWith("cancel"),preserve=mode.startsWith("guard");
        var ring=entry("ring",List.of(ordinary("raw",2),tool("tool:3",new Worn())),"ring");
        var inputs=new ArrayList<CapturedRecipe.Input<String>>();
        inputs.add(ordinary("ring",3));
        inputs.add(ordinary("other",4));
        var missing=new LinkedHashMap<String,BigInteger>();
        missing.put("raw",BigInteger.TWO);
        missing.put("other",BigInteger.ONE);
        // Additional distinct terminal keys force at least one cooperative yield.
        for (int i=0;i<68;i++) {
            String key="raw"+i;
            inputs.add(ordinary(key,1));
            missing.put(key,BigInteger.ONE);
        }
        var bundle=entry("bundle",inputs,"book");
        var stock=Map.of("raw",4L,"other",3L,"tool:3",1L);
        var catalog=new CapturedCatalog<>(List.of(ring,bundle));
        var b=new PlanningBudget(0,4_000_000,4_000_000,8192,64L<<20,()->false,System::nanoTime,next);
        try (var work=catalog.begin("book",1,stock,preserve,true,b).conditionalPreviews(true)) {
            boolean reached=false;
            Map<String,GraphPlan.MissingSource> paid=Map.of();
            while (!work.step()) {
                var recovery=read(work,"refillRecovery");
                if (recovery==null) continue;
                var source=read(recovery,"sources");
                if (source==null) continue;
                var labels=(Map<String,GraphPlan.MissingSource>)read(source,"labels");
                if (!early && labels.isEmpty()) continue;
                paid=Map.copyOf(labels);
                reached=true;
                if (!whole) break;
            }
            if (!reached) throw new AssertionError(mode+" incomplete fixture "+b.diagnostics());
            if (cancel) b.cancel();
            var answer=whole?work.result():work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
            if (cancel) throw new AssertionError("cancellation suppressed");
            var plan=answer.plan();
            int seen=0;
            for (String key:plan.missingExact().keySet()) {
                var label=plan.missingBoundary(key).source();
                if (label==GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE) seen++;
                else if (label!=GraphPlan.MissingSource.UNASSESSED) throw new AssertionError("unsupported source "+label);
            }
            System.out.println(mode+" paid="+paid.size()+" seen="+seen+" keys="+plan.missingExact().size()+
                    " status="+plan.result()+" diagnosticWork="+b.refillDiagnosticWork());
            if (answer.coverage().complete()||plan.feasible()) throw new AssertionError("conditional scope");
            if (preserve) {
                if (!plan.missingExact().isEmpty()) throw new AssertionError("unverified startup bill");
                return;
            }
            if (!plan.conditionalPreview()||!plan.missingExact().equals(missing)) throw new AssertionError("wrong bill "+plan.missingExact());
            PlanVerifier.verify(plan.fundedForVerification());
            for (var e:paid.entrySet())
                if (plan.missingBoundary(e.getKey()).source()!=e.getValue()) throw new AssertionError("paid label lost: "+e.getKey());
            if (!whole && seen!=paid.size()) throw new AssertionError("invented label");
            if (whole && seen!=missing.size()) throw new AssertionError("incomplete full refresh");
        } catch (CancellationException cancelled) {
            if (!cancel) throw cancelled;
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("residual state memory "+b.reservedBytes());
        }
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        for (String mode:args.length==0?"whole cut wholeNext cutNext early guard cancel".split(" "):args) test(mode);
    }
}
