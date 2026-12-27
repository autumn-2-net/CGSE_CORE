// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public final class RestartLeaseTest {
    private static GraphRecipe<String> r(String name, String source, String product) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(source, 1, 0)), Map.of(product, 1L));
    }

    private static List<GraphRecipe<String>> graph(String form, int length) {
        var list = new ArrayList<GraphRecipe<String>>();
        list.add(new GraphRecipe<>("growth", "growth", List.of(
                new GraphRecipe.Slot<>("B", 2, 0, form.equals("config"), false),
                new GraphRecipe.Slot<>("P" + length, 1, 1)), Map.of("B", 3L, "W", 1L)));
        for (int i = 1; i <= length; i++) list.add(r("up"+i,"P"+(i-1),"P"+i));
        list.add(r("raw","ore","P0"));
        if (form.equals("cross")) list.add(r("feedback","B","P0"));
        if (form.equals("partial")) list.add(r("other","ore","B"));
        if (form.equals("return")) list.add(new GraphRecipe<>("return", "return",
                List.of(new GraphRecipe.Slot<>("B", 1, 0)), Map.of("B", 1L, "X", 1L)));
        return list;
    }

    private static void run(String form, int length, long cap, long work, boolean cancel, boolean migrate,
                            boolean expected) throws Exception {
        var list = graph(form, length);
        var compiler = form.equals("subset") ? new GraphCompiler<>(list, GraphMode.FULL, graph("partial", length)) :
                form.equals("acyclic") ? new GraphCompiler<>(list, GraphMode.ACYCLIC, null) : new GraphCompiler<>(list);
        var m = new BalancedFlow.Material<>("B");
        var signal = new AtomicBoolean();
        var budget = new PlanningBudget(0, work, cap, signal::get, System::nanoTime);
        int slices = 0;
        boolean cancelled = false, stopped = false;
        try (var scan = new CountSeedFloor<>(List.of(m), Map.of("B", 2L), Set.of(), compiler, budget)) {
            while (true) {
                boolean done;
                if (migrate && (slices & 1) == 1) {
                    var call = new FutureTask<>(scan::step);
                    var thread = new Thread(call);
                    thread.start();
                    thread.join();
                    done = call.get();
                } else done = scan.step();
                slices++;
                if (done) break;
                if (slices == 1 && cancel) signal.set(true);
            }
        } catch (CancellationException ok) {
            cancelled = true;
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw limit;
            stopped = true;
        }
        if (m.retainLot != expected || cancel != cancelled || (work == 100) != stopped || budget.reservedBytes() != 0)
            throw new AssertionError(form + "/" + m.retainLot + "/" + budget.reservedBytes());
        System.out.println(form + "\t" + length + "\t" + cap + "\t" + work + "\t" + cancel + "\t" + migrate +
                "\t" + slices + "\t" + budget.nodes() + "\t" + budget.reservedBytes() + "\t" + m.retainLot);
    }

    public static void main(String[] args) throws Exception {
        for (String mode : List.of("ok", "cross", "partial", "return", "config", "subset", "acyclic"))
            run(mode, 192, 65536, 100000, false, false, mode.equals("ok"));
        run("ok", 192, 65536, 100000, false, true, true);
        run("ok", 192, 65536, 100000, true, false, false);
        run("ok", 192, 65536, 100, false, false, false);
        for (long bytes : new long[]{128, 512, 624, 1024, 16384})
            run("ok", 192, bytes, 100000, false, false, false);
    }
}
