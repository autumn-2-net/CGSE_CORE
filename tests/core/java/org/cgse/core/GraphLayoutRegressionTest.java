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
        trackRouting();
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

    // Each string names one producer followed by the consumers of its output.
    private static PlanTopology<String> network(String... rows) {
        Map<String,Map<String,Long>> inputs = new LinkedHashMap<>();
        for (String row : rows) inputs.put(row.substring(0, 1), new LinkedHashMap<>());
        for (String row : rows) for (int i = 1; i < row.length(); i++)
            inputs.get(row.substring(i, i + 1)).put(row.substring(0, 1), 1L);
        return new PlanTopology<>(inputs.entrySet().stream().map(e -> recipe(e.getKey(), e.getValue(), e.getKey())).toList());
    }

    private static void trackRouting() {
        var fork = network("ABCH", "BDE", "CF", "DG", "EG", "FI", "GJ", "HJ", "IJ", "JA");
        var join = network("ABEF", "BCFG", "CDG", "DE", "EF", "FG", "GA");
        var dag = network("ABCDG", "BF", "CEG", "DF", "EG", "FG", "G");
        var mixed = network("ABCDG", "BF", "CEG", "DF", "EG", "FBG", "G");
        var fan = network("RABCDE", "ABCDE", "BFT", "CFT", "DFT", "EFT", "FAT", "T");
        for (var graph : List.of(fork, join, dag, mixed, fan)) for (var view : List.of(graph, graph.recipesOnly())) {
            var layout = new PlanGraphLayout<>(view);
            var tips = new HashSet<PlanGraphLayout.Point>();
            int crossings = 0;
            for (int i = 0; i < layout.links().size(); i++) {
                var link = layout.links().get(i);
                var path = link.path();
                check(link.edge().equals(view.edges().get(i)), "Changed link identity");
                check(tips.add(path.get(path.size() - 1)), "Stacked arrow tips");
                for (int s = 1; s < path.size(); s++) {
                    var a = path.get(s - 1);
                    var b = path.get(s);
                    check(layout.bounds().intersects(new PlanGraphLayout.Box(b.x(), b.y(), 0, 0)), "Track cropped");
                    for (var node : view.nodes()) {
                        if (node.id() == link.edge().from() || node.id() == link.edge().to()) continue;
                        var p = layout.points().get(node.id());
                        if (Math.min(a.x(), b.x()) > p.x() + 11 || Math.max(a.x(), b.x()) < p.x() - 11) continue;
                        double dx = b.x() - a.x(), dy = b.y() - a.y();
                        double t = ((p.x() - a.x()) * dx + (p.y() - a.y()) * dy) / (dx * dx + dy * dy);
                        t = Math.min(1, Math.max(0, t));
                        check(Math.hypot(a.x() + t * dx - p.x(), a.y() + t * dy - p.y()) > 11, "Line through another slot");
                    }
                    for (int j = 0; j < i; j++) {
                        var other = layout.links().get(j);
                        for (int k = 1; k < other.path().size(); k++) {
                            var c = other.path().get(k - 1);
                            var d = other.path().get(k);
                            if (a.y() == b.y() && c.y() == a.y() && d.y() == a.y())
                                check(disjoint(a.x(), b.x(), c.x(), d.x()), "Shared horizontal track");
                            if (a.x() == b.x() && c.x() == a.x() && d.x() == a.x())
                                check(disjoint(a.y(), b.y(), c.y(), d.y()), "Shared vertical turn");
                            if (side(a,b,c) * side(a,b,d) < 0 && side(c,d,a) * side(c,d,b) < 0) {
                                crossings++;
                                check(other.edge().to() != link.edge().to(), "Crossed incoming links " + other.edge() + " and " + link.edge() +
                                        " at " + a + " -> " + b + " and " + c + " -> " + d);
                            }
                        }
                    }
                }
            }
            if (graph == fork || graph == dag) check(crossings == 0, "Avoidable branch crossing");
        }
    }

    private static boolean disjoint(double a, double b, double c, double d) {
        return Math.max(Math.min(a,b), Math.min(c,d)) >= Math.min(Math.max(a,b), Math.max(c,d));
    }

    private static double side(PlanGraphLayout.Point a, PlanGraphLayout.Point b, PlanGraphLayout.Point c) {
        return (b.x() - a.x()) * (c.y() - a.y()) - (b.y() - a.y()) * (c.x() - a.x());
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
