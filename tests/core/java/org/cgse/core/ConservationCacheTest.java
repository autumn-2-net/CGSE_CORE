// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.util.*;
import java.util.concurrent.CancellationException;

/** The cache records an already checked nonnegative conservation ray.
 * Its optional write must not be a prerequisite to delivering the proof.
 */
public final class ConservationCacheTest {
    private static void set(Object o,String key,Object value) throws Exception {
        var f=o.getClass().getDeclaredField(key); f.setAccessible(true); f.set(o,value);
    }
    private static final class Cache extends ArrayList<GraphCompiler.QuantityCertificate<String>> {
        final String mode;
        int calls;
        Cache(String mode) { this.mode=mode; }
        @Override public boolean remove(Object entry) {
            calls++;
            if (mode.contains("cancel")) throw new CancellationException("cancel on cache insertion");
            if (mode.contains("error")) throw new LinkageError("fatal cache insertion");
            if (mode.contains("limit")) throw new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT);
            if (mode.contains("fault")) throw new IllegalStateException("cache insert fault");
            return super.remove(entry);
        }
    }
    private static GraphRecipe<String> arc(String id,String in,long a,String out,long b) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(in,a)),Map.of(out,b));
    }
    private static void run(String mode) throws Exception {
        var c=new GraphCompiler<>(List.of(arc("split","A",1,"B",2),arc("join","B",2,"A",1),arc("make","B",1,"T",1)));
        var stock=Map.of("A",1L);
        var cache=new Cache(mode);
        set(c,"quantityCertificates",cache);
        var b=new PlanningBudget(0,2_000_000,2_000_000,mode.contains("disabled") ? 0 : 2_000_000,64L<<20,()->false,System::nanoTime);
        var work=new GraphPlanningWork<>(c,"T",3,stock,Set.of(),Map.of(),false,true,b).missingPreview(false);
        boolean signal=false;
        try {
            if (mode.startsWith("natural")) {
                while(!work.step()) {}
                if(work.result().result()!=GraphPlan.Result.INFEASIBLE || !work.originalProofComplete())
                    throw new AssertionError("lost certificate on optional insertion");
            } else {
                var q = new QuantityAnalysis<>(c,"T",3,stock,Set.of(),Map.of(),Set.of(),b,true);
                try {
                    while (!q.step()) {}
                    if (!q.blocked()) throw new AssertionError("lost original deficit");
                } finally { q.discard(); }
            }
        } catch(CancellationException ex) {
            if (!mode.contains("cancel")) throw ex;
            signal=true;
        } catch(LinkageError ex) {
            if (!mode.contains("error")) throw ex;
            signal=true;
        } finally { work.close(); }
        if (cache.calls!=(mode.contains("disabled") ? 0 : 1)) throw new AssertionError("cache injection count="+cache.calls);
        if (signal!=(mode.contains("cancel") || mode.contains("error"))) throw new AssertionError("signal lost");
        if (b.reservedBytes()!=0) throw new AssertionError("retained="+b.reservedBytes());
    }
    public static void main(String[] args) throws Exception {
        for (var mode:args.length==0?"disabled control limit fault cancel error naturalcontrol naturallimit naturalfault".split(" "):args) run(mode);
    }
}
