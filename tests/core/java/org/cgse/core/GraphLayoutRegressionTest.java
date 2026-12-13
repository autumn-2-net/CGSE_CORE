package org.cgse.core;

import org.cgse.core.*;
import java.util.*;

/** Local-only geometry and wire regression matrix; never distribute this fixture. */
public final class GraphLayoutRegressionTest {
    private static int checks;
    private static void check(boolean condition, String why) {
        checks++;
        if (!condition) throw new AssertionError(why);
    }
    private static GraphRecipe<String> recipe(String id, Map<String,Long> inputs, String output) {
        return new GraphRecipe<>(id,id,inputs.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(),e.getValue())).toList(),Map.of(output,1L));
    }
    public static void layouts() {
        var recipes = List.of(recipe("goal",Map.of("left",1L,"right",1L),"goal"),
                recipe("left",Map.of("shared",1L),"left"),recipe("right",Map.of("shared",1L),"right"),
                recipe("back",Map.of("goal",1L),"shared"));
        var topology = new PlanTopology<>(recipes);
        branchAndLoopLayouts(topology);
        var layout = new PlanDependencyLayout<>(topology);
        int root = topology.nodes().stream().filter(n -> "goal".equals(n.resource())).findFirst().orElseThrow().id();
        var view = layout.focus(root,0);
        check(view.entries().stream().anyMatch(e -> e.kind() == PlanDependencyLayout.Kind.CYCLE),"Cycle reference absent");
        check(view.entries().stream().anyMatch(e -> e.kind() == PlanDependencyLayout.Kind.SHARED),"Shared reference absent");
        for (var e : view.entries()) if (e.edge() >= 0) {
            var original = topology.edges().get(e.edge());
            check(original.from() == e.node() && original.to() == view.entries().get(e.parent()).node(),"Invented dependency");
        }
        recipes = new ArrayList<>();
        for (int i=0;i<6527;i++) recipes.add(recipe("chain"+i,Map.of("k"+i,1L),"k"+(i+1)));
        topology = new PlanTopology<>(recipes);
        layout = new PlanDependencyLayout<>(topology);
        root = topology.nodes().stream().filter(n -> "k6527".equals(n.resource())).findFirst().orElseThrow().id();
        long start=System.nanoTime();
        view = layout.focus(root,0);
        check(view.entries().size() == 9,"Long chain expanded more than bounded view");
        check(view.entries().get(8).kind() == PlanDependencyLayout.Kind.COLLAPSED,"Deep chain missing continuation");
        System.out.println("UI deep chain 6527 recipes: displayed="+view.entries().size()+" focus_us="+(System.nanoTime()-start)/1000);
        Map<String,Long> inputs = new LinkedHashMap<>();
        for(int i=0;i<1000;i++) inputs.put("wide"+i,1L);
        topology = new PlanTopology<>(List.of(recipe("wide",inputs,"goal")));
        layout = new PlanDependencyLayout<>(topology);
        Set<Integer> shown = new HashSet<>();
        int offset=0;
        do {
            view = layout.focus(0,offset);
            int next=-1;
            for(var e:view.entries()) {
                if(e.kind()==PlanDependencyLayout.Kind.MORE) next=e.offset();
                else if(e.parent()>=0) shown.add(e.node());
            }
            check(view.entries().size()<=PlanDependencyLayout.MAX_NODES,"Wide view not bounded");
            if(next<0)break;
            check(next>offset,"Pagination failed to advance");
            offset=next;
        } while(true);
        check(shown.size()==1000,"Paging hid legal dependencies");
        view = layout.complete(0, null, true);
        check(view.entries().size() == 1001, "Complete view hid wide dependencies");
        check(view.entries().stream().noneMatch(e -> e.kind() == PlanDependencyLayout.Kind.COLLAPSED || e.kind() == PlanDependencyLayout.Kind.MORE), "Complete tree still paged");
        view = layout.complete(0, k -> k.equals("wide990"), true);
        check(view.entries().size() == 2, "Missing filter lost path or retained unrelated branch");
        recipes = new ArrayList<>();
        for (int i=0;i<6527;i++) recipes.add(recipe("deep"+i,Map.of("d"+i,1L),"d"+(i+1)));
        topology = new PlanTopology<>(recipes);
        layout = new PlanDependencyLayout<>(topology);
        root = topology.nodes().stream().filter(n -> "d6527".equals(n.resource())).findFirst().orElseThrow().id();
        start = System.nanoTime();
        view = layout.complete(root, null, true);
        check(view.entries().size() == 13055, "Complete chain missing dependencies");
        check(view.visibleEntries(new PlanGraphLayout.Box(0,0,320,160)).size() < 10, "Viewport did not cull deep chain");
        check(view.visibleConnections(new PlanGraphLayout.Box(0,0,320,160)).size() < 10, "Viewport did not cull deep connections");
        System.out.println("UI complete 6527-recipe tree: nodes="+view.entries().size()+" build_ms="+(System.nanoTime()-start)/1e6);
        var standalone = new PlanTopology<String>(List.of(), List.of("missing"));
        view = new PlanDependencyLayout<>(standalone).complete(0, k -> true, true);
        check(view.entries().size() == 1, "Missing-only target disappeared without producer");
        System.out.println("UI layout: "+checks+" checks passed");
    }

    private static void branchAndLoopLayouts(PlanTopology<String> diamond) {
        for (var topology : List.of(diamond, diamond.recipesOnly())) {
            var layout = verifyGeometry(topology);
            var nodes = new HashMap<String, PlanGraphLayout.Point>();
            for (var v : topology.nodes()) nodes.put(v.recipe() == null ? "item:" + v.resource() : v.recipe(),
                    layout.points().get(v.id()));
            var left = nodes.get("left");
            var right = nodes.get("right");
            var fork = nodes.get(topology == diamond ? "item:shared" : "back");
            var join = nodes.get("goal");
            check(fork.x() < left.x() && left.x() < join.x() && left.x() == right.x(), "Branches not between fork and join");
            check(left.y() < fork.y() && right.y() > fork.y() || right.y() < fork.y() && left.y() > fork.y(),
                    "Parallel paths did not split into separate rows");
            check(layout.links().stream().anyMatch(link -> link.path().stream()
                    .anyMatch(p -> p.y() > Math.max(left.y(), right.y()) + 20)), "No exterior return path");
        }

        var self = new PlanTopology<>(List.of(recipe("copy", Map.of("seed", 1L), "seed"))).recipesOnly();
        var single = verifyGeometry(self);
        check(single.rings().size() == 1 && single.points().size() == 1 && single.links().size() == 1, "Lost single-recipe loop");
        var path = single.links().get(0).path();
        var center = single.points().get(0);
        check(path.size() >= 5 && path.get(0).x() > center.x() && path.get(path.size() - 1).y() < center.y(),
                "Self-loop must leave and enter on distinct sides");
        check(single.links().get(0).bounds().width() >= 24 && single.links().get(0).bounds().height() >= 24,
                "Self-loop hidden by recipe icon");

        // Independent self-loop and a tall fan of alternative production paths.
        var alternatives = new ArrayList<GraphRecipe<String>>();
        alternatives.add(recipe("copy", Map.of("seed", 1L), "seed"));
        alternatives.add(recipe("fork", Map.of("end", 1L), "branch"));
        for (int i = 0; i < 13; i++) alternatives.add(recipe("p" + i, Map.of("branch", 1L), "merged"));
        alternatives.add(recipe("join", Map.of("merged", 1L), "end"));
        var fan = new PlanTopology<>(alternatives).recipesOnly();
        var mixed = verifyGeometry(fan);
        check(mixed.rings().stream().map(PlanGraphLayout.Ring::group).toList().equals(
                fan.groups().stream().filter(PlanTopology.Group::cyclic).map(PlanTopology.Group::id).toList()),
                "Ring page order changed");
        for (var link : mixed.links()) for (int i = 1; i < link.path().size(); i++) {
            var a = link.path().get(i - 1);
            var b = link.path().get(i);
            for (var v : fan.nodes()) {
                if (v.id() == link.edge().from() || v.id() == link.edge().to()) continue;
                var p = mixed.points().get(v.id());
                double dx = b.x() - a.x(), dy = b.y() - a.y();
                double t = ((p.x() - a.x()) * dx + (p.y() - a.y()) * dy) / (dx * dx + dy * dy);
                t = Math.min(1, Math.max(0, t));
                check(Math.hypot(a.x() + t * dx - p.x(), a.y() + t * dy - p.y()) >= 17, "Fan edge crossed an icon");
            }
        }

        // A long path in parallel with one direct branch should not require recursion.
        var deep = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 2048; i++) deep.add(recipe("deep" + i, Map.of("k" + i, 1L), "k" + (i + 1)));
        deep.add(recipe("shortcut", Map.of("k0", 1L), "k2048"));
        deep.add(recipe("return", Map.of("k2048", 1L), "k0"));
        var graph = new PlanTopology<>(deep).recipesOnly();
        var longLoop = new PlanGraphLayout<>(graph);
        check(longLoop.rings().size() == 1 && longLoop.points().size() == deep.size(), "Deep loop lost nodes");
        check(longLoop.visibleNodes(new PlanGraphLayout.Box(0, 0, 360, 240)).size() < 16, "Deep loop not culled");
    }

    private static PlanGraphLayout<String> verifyGeometry(PlanTopology<String> topology) {
        var layout = new PlanGraphLayout<>(topology);
        check(layout.points().size() == topology.nodes().size() && layout.links().size() == topology.edges().size(),
                "Changed topology size");
        for (int i = 0; i < layout.points().size(); i++) {
            var a = layout.points().get(i);
            for (int j = 0; j < i; j++) {
                var b = layout.points().get(j);
                check(Math.max(Math.abs(a.x() - b.x()), Math.abs(a.y() - b.y())) >= 24, "Overlapping icons");
            }
        }
        for (int i = 0; i < layout.links().size(); i++) {
            var link = layout.links().get(i);
            check(link.edge().equals(topology.edges().get(i)), "Edge order changed");
            int group = topology.groupOf(link.edge().from());
            for (var p : link.path()) {
                var query = new PlanGraphLayout.Box(p.x(), p.y(), 0, 0);
                check(Double.isFinite(p.x()) && Double.isFinite(p.y()), "Nonfinite path");
                check(layout.visibleLinks(query).contains(i) && layout.bounds().intersects(query) &&
                                layout.visibleRings(query).stream().anyMatch(id -> layout.rings().get(id).group() == group),
                        "Lost visible segment");
            }
        }
        return layout;
    }
}
