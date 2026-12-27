// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Observe a real suspended state-tool recovery. No solver field is written. */
public final class CapturedTransferFaultTest {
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
        boolean handoff=mode.startsWith("handoff") || preserve || cancel;
        class Clock implements java.util.function.LongSupplier {
            boolean armed, fired;
            public long getAsLong() {
                if (armed && !fired && (handoff || Arrays.stream(Thread.currentThread().getStackTrace())
                        .anyMatch(x->x.getClassName().equals("org.cgse.core.CapturedRefillSources")))) {
                    fired=true;
                    if (mode.equals("wrappedCancel")) throw new java.util.concurrent.CompletionException(new CancellationException("transfer-cancel"));
                    if (mode.equals("fatal")) throw new java.util.concurrent.CompletionException(new AssertionError("transfer-fatal"));
                    if (mode.startsWith("wrapped")) throw new java.util.concurrent.CompletionException(new IllegalStateException("transfer-wrap"));
                    throw new IllegalStateException(handoff?"unneeded clock at handoff":"transfer-fault");
                }
                return 1;
            }
        }
        var clock=new Clock();
        var b=new PlanningBudget(1,4_000_000,4_000_000,8192,64L<<20,()->false,clock,next);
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
            clock.armed=true;
            if (mode.startsWith("guardFail")) {
                // The child's bill still needs a full-catalog startup check.
                // A fault here must not leave a provisional UNKNOWN in result().
                try {
                    work.step();
                    throw new AssertionError("Missing startup failure");
                } catch (IllegalStateException expected) {
                    if (!clock.fired || !"unneeded clock at handoff".equals(expected.getMessage())) throw expected;
                }
                try {
                    throw new AssertionError("Published failed startup " + work.result().plan().result());
                } catch (IllegalStateException expected) { /* no receipt */ }
                return;
            }
            if (cancel) b.cancel();
            if (!handoff) {
                while (!work.step()) {}
                if (!clock.fired) throw new AssertionError("no callback");
                if (mode.equals("fatal") || mode.equals("wrappedCancel")) throw new AssertionError("swallowed exception");
            }
            var answer=!handoff?work.result():work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
            if (handoff && clock.fired) throw new AssertionError("unexpected terminal clock");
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
        if (args.length == 0) args = ("fault faultNext wrapped wrappedNext handoff handoffNext guard guardFail guardFailNext cancel fatal wrappedCancel").split(" ");
        for (String mode:args) {
            try { test(mode); }
            catch (RuntimeException | AssertionError fault) {
                Throwable cause=fault;
                while (cause instanceof java.util.concurrent.CompletionException && cause.getCause()!=null) cause=cause.getCause();
                if (mode.equals("fatal") && cause instanceof AssertionError && "transfer-fatal".equals(cause.getMessage())) continue;
                if (mode.equals("wrappedCancel") && cause instanceof CancellationException && "transfer-cancel".equals(cause.getMessage())) continue;
                throw fault;
            }
        }
    }
}
