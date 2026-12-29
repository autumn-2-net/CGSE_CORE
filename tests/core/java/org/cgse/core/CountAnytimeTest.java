// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.math.BigInteger;
import java.lang.reflect.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import static java.math.BigInteger.*;

/** Schedule controls only. No result, private proof, or branch terminal flag is assigned. */
public final class CountAnytimeTest {
    static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
    static Field field(String key) throws Exception {
        var f = IntegerCountSearch.class.getDeclaredField(key);
        f.setAccessible(true);
        return f;
    }
    @SuppressWarnings("unchecked")
    static Deque<IntegerCountBranch<String>> queue(IntegerCountSearch<String> s, String key) throws Exception {
        return (Deque<IntegerCountBranch<String>>)field(key).get(s);
    }
    static GraphRecipe<String> make(String id, String in, String out) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(in,1)),Map.of(out,1L));
    }
    static void odd(String mode) throws Exception {
        var rules = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String,Long>();
        var required = new LinkedHashMap<String,Long>();
        for (int i=0; i<3; i++) {
            int j=(i+1)%3;
            stock.put("r"+i,1L);
            if (i>0) required.put("p"+i,1L);
            rules.add(new GraphRecipe<>("make"+i,"make"+i,
                    List.of(new GraphRecipe.Slot<>("r"+i,1),new GraphRecipe.Slot<>("r"+j,1)),
                    Map.of(i==0 ? "part" : "p"+i,1L, j==0 ? "part" : "p"+j,1L)));
        }
        var b = new PlanningBudget(0,1_000_000,1_000_000,0,64L<<20,()->false,System::nanoTime,true);
        try (var s = new IntegerCountSearch<>(new GraphCompiler<>(rules),"part",1,stock,required,Set.of(),Set.of(),
                false,true,b,0)) {
            var pending = queue(s,"pending");
            var root = pending.getFirst();
            var split = IntegerCountBranch.class.getDeclaredMethod("splitPoint",ExactRational[].class,int.class);
            split.setAccessible(true);
            var point = new ExactRational[rules.size()];
            Arrays.fill(point,new ExactRational(ONE,TWO));
            split.invoke(root,point,0);
            check(!s.step() && pending.size()==2,"missing complementary guards");
            var first = pending.removeFirst();
            var last = pending.getFirst();
            if (mode.contains("deferred")) {
                last.deferredVisit=true;
                queue(s,"deferred").addLast(pending.removeFirst());
            }
            boolean live = mode.contains("live");
            boolean suspended = mode.contains("open");
            var wave = live ? List.of(first,pending.removeFirst()) : List.of(first);
            var join = new CompletableFuture<List<IntegerCountBranch<String>>>();
            field("dispatched").set(s,wave);
            field("running").set(s,join);
            do { first.run(List.of(),List.of(),List.of(),null,()->false); }
            while (!suspended && first.state == IntegerCountBranch.State.OPEN);
            check(!first.proofContradiction && (suspended ? first.state==IntegerCountBranch.State.OPEN :
                    first.state==IntegerCountBranch.State.DEAD && first.assumptionsClosed),"wrong first half "+first.state);
            if (!live) join.complete(wave);
            long memory = b.reservedBytes(), payment = b.searchWork();
            if (!mode.contains("control")) {
                if (mode.contains("legacy")) check(!s.infeasible() && s.result()==null,"premature outcome");
                else check(s.confirmedPlan()==null && !s.confirmedInfeasible(),"premature snapshot");
            }
            boolean untouched = field("running").get(s)==join && field("dispatched").get(s)==wave &&
                    memory==b.reservedBytes() && payment==b.searchWork() && !field("unresolved").getBoolean(s);
            boolean beforeJoin = true;
            if (live) {
                while (last.state == IntegerCountBranch.State.OPEN)
                    last.run(List.of(),List.of(),List.of(),null,()->false);
                check(last.assumptionsClosed && !last.proofContradiction,"bad opposite half");
                beforeJoin=s.confirmedInfeasible();
                join.complete(wave);
            }
            for (int i=0; i<1000 && !s.step(); i++) {}
            System.out.println(mode+" untouched="+untouched+" closedBeforeJoin="+beforeJoin+" final="+s.infeasible()
                    +" unknown="+field("unresolved").getBoolean(s)+" work="+b.searchWork());
            check(untouched && beforeJoin && s.infeasible() && s.result()==null,"read discarded half, leaked work, or delayed closure");
        } finally { check(b.reservedBytes()==0,"odd memory "+b.reservedBytes()); }
    }

    static final class Deadline implements LongSupplier {
        boolean armed, fired;
        IntegerCountBranch<String> owner;
        boolean decline;
        PlanningBudget budget;
        long held;
        public long getAsLong() {
            if (decline && owner.partitioned && !owner.children.isEmpty()) {
                decline=false;
                held=budget.availableBytes();
                budget.reserve(held);
            }
            if (armed && owner.scheduling != null && owner.scheduling.result()==CountSchedule.Result.DEAD)
                fired=true;
            return fired ? 2_000_000_000L : 1L;
        }
    }
    static void cursor(String mode) throws Exception {
        var clock = new Deadline();
        var b = new PlanningBudget(50,1_000_000,1_000_000,0,64L<<20,()->false,clock,!mode.contains("old"));
        var rules = List.of(make("press","blank","die"),make("roll","blank","strip"),
                new GraphRecipe<>("stamp","stamp",List.of(new GraphRecipe.Slot<>("die",1),
                        new GraphRecipe.Slot<>("strip",1),new GraphRecipe.Slot<>("flux",1)),
                        Map.of("die",1L,"blank",1L,"plate",1L)),make("press2","blank","die"));
        var stock=Map.of("blank",1L,"flux",1L);
        var need=Map.of("die",1L);
        // A complete original-state traversal can settle this example before
        // the manually split branches. Isolate the partition proof unless
        // explicitly exercising that independent route.
        boolean global=mode.equals("cursorglobal");
        var journal=global ? new CountProof.Journal(4L << 20) : null;
        if (global) b.proofJournal(journal);
        try (var s = new IntegerCountSearch<>(new GraphCompiler<>(rules),"plate",1,stock,need,Set.of(),Set.of(),
                false,false,b,0,null,global)) {
            var pending=queue(s,"pending");
            var root=pending.getFirst();
            clock.owner=root;
            root.initialized=true;
            root.counts=root.model.recipes.stream().map(r->r.id().equals("press2") ? ZERO : ONE).toArray(BigInteger[]::new);
            root.lower=root.model.recipes.stream().map(r->r.id().startsWith("press") ? ZERO : ONE).toArray(BigInteger[]::new);
            root.upper=root.model.recipes.stream().map(r->ONE).toArray(BigInteger[]::new);
            check(root.counts.length==4,"missing columns");
            root.scheduling=new CountSchedule<>(root.model,root.counts,b);
            // Observe the actual partition created by the suspended schedule.
            if (mode.contains("declined")) {
                clock.budget=b;
                clock.decline=true;
                try { while (!root.partitioned) check(!s.step(),"unexpected completion"); }
                finally { b.release(clock.held); }
                check(clock.held>0 && root.partitioned && pending.size()==1 && pending.getFirst()==root &&
                        field("unresolved").getBoolean(s),"no coverage refusal");
                clock.armed=true;
                while (root.scheduling != null && root.state == IntegerCountBranch.State.OPEN)
                    root.run(List.of(),List.of(),List.of(),null,()->false);
                check(clock.fired && !s.infeasible() && !s.confirmedInfeasible(),
                        "declined complement was counted as closed");
                return;
            }
            while (!root.partitioned) check(!s.step(), "No live schedule partition");
            check(pending.size()>=2 && pending.getLast()==root,
                    "missing lexicographic partition "+root.state+" "+pending.size()+" "+b.diagnostics());
            if (global) {
                while (!s.step()) {}
                check(s.infeasible() && s.result()==null,"missed original execution proof");
                check(journal.executions().stream().anyMatch(proof ->
                        proof.marked().isEmpty() && ExecutionProof.verify(proof, 1_000_000)==CountProof.Verdict.VERIFIED),
                        "original execution certificate did not replay");
                return;
            }
            int size=pending.size()-1;
            boolean partial=mode.contains("partial");
            boolean first=mode.contains("first");
            if (first) {
                for (int i=0; root.scheduling!=null && root.state==IntegerCountBranch.State.OPEN && i<4096; i++)
                    root.run(List.of(),List.of(),List.of(),null,()->false);
                check(root.scheduling==null && b.diagnostics().contains("result=DEAD") && !s.infeasible(),
                        "one vector cannot settle its own complement");
            }
            int closed=0;
            for (int turn=0; pending.size()>(partial ? 2:1) && turn<40; turn++) {
                if (pending.getFirst()==root) pending.addLast(pending.removeFirst());
                if (partial && turn==0) pending.addLast(pending.removeFirst());
                var child=pending.getFirst();
                check(child!=root,"cursor entered its own complement");
                // A child's propagator can now yield between accepted rows.
                // Keep the same proof obligation at the head until settled.
                do {
                    check(!s.step(),"frontier retired before the complement");
                    if (child.assumptionsClosed || child.state!=IntegerCountBranch.State.OPEN) break;
                    check(!s.infeasible() && pending.remove(child),"lost a suspended complement");
                    pending.addFirst(child);
                } while (true);
                check((child.assumptionsClosed ||
                        child.state==IntegerCountBranch.State.SPLIT) && !child.proofContradiction &&
                        (!s.infeasible() || first && pending.size()==1),
                        "unexpected complement "+child.state+" "+child.assumptionsClosed+" "+b.diagnostics());
                if (child.assumptionsClosed) closed++;
            }
            if (partial && pending.getFirst()!=root) pending.addLast(pending.removeFirst());
            if (first) {
                System.out.println(mode+" pending="+pending.size()+" proof="+s.infeasible()+" cursor="+root.state);
                check(s.confirmedInfeasible()!=partial && s.result()==null &&
                        !root.assumptionsClosed && !root.proofContradiction,"wrong earlier cursor proof");
                return;
            }
            check(!s.infeasible() && pending.size()==(partial?2:1) && closed>0 && pending.getFirst()==root
                    && queue(s,"deferred").isEmpty(),"cursor was already discharged "+b.diagnostics());
            boolean unknown=mode.contains("unknown"), changed=mode.contains("changed");
            if (unknown || changed) {
                root.scheduling.close();
                if (changed) root.counts=root.model.recipes.stream().map(r->r.id().equals("press") ? ZERO : ONE)
                        .toArray(BigInteger[]::new);
                long held=unknown ? b.availableBytes() : 0;
                b.reserve(held);
                try { root.scheduling=new CountSchedule<>(root.model,root.counts,b); }
                finally { b.release(held); }
                if (unknown) check(root.scheduling.result()==CountSchedule.Result.UNKNOWN,"expected workspace refusal");
            }
            // The retained vector uses its worker's earlier empty conflict snapshot.
            // New startup clauses from the complement would otherwise bypass scheduling.
            var wave=List.of(pending.removeFirst());
            var join=new CompletableFuture<List<IntegerCountBranch<String>>>();
            field("dispatched").set(s,wave);
            field("running").set(s,join);
            clock.armed=!mode.contains("control");
            try {
                for (int i=0; root.scheduling!=null && root.state==IntegerCountBranch.State.OPEN && i<4096; i++)
                    root.run(List.of(),List.of(),List.of(),null,()->false);
            } finally { join.complete(wave); }
            check(unknown || b.diagnostics().contains("result=DEAD"),"no physical rejection "+b.diagnostics());
            if (clock.armed && !clock.fired) b.charge(b.remainingWork());
            boolean immediate=s.confirmedInfeasible();
            System.out.println(mode+" children="+size+" deadline="+clock.fired+" cursor="+root.state+
                    " directRoot="+root.proofContradiction+" closed="+immediate+" work="+b.searchWork()+" "+b.diagnostics());
            check(!root.proofContradiction && !root.assumptionsClosed,"cursor claimed whole original guard");
            check(immediate==!(partial || unknown || changed) && s.infeasible()==immediate && s.result()==null,
                    "wrong cursor composition");
        } finally { check(b.reservedBytes()==0,"cursor memory "+b.reservedBytes()); }
    }

    static void witness(String mode) throws Exception {
        var cancel=new AtomicBoolean();
        var b=new PlanningBudget(0,1_000_000,1_000_000,0,64L<<20,cancel::get,System::nanoTime,true);
        var compiler=new GraphCompiler<>(List.of(make("press","blank","die")));
        var s=new IntegerCountSearch<>(compiler,"die",1,Map.of("blank",1L),Map.of(),Set.of(),Set.of(),false,true,b,0);
        var joined=new CompletableFuture<List<IntegerCountBranch<String>>>();
        try (s) {
            var root=queue(s,"pending").removeFirst();
            var wave=List.of(root);
            field("dispatched").set(s,wave);
            field("running").set(s,joined);
            try {
                root.compiledCandidate(new BigInteger[]{ONE},new PlanStep.Batch("press",1));
                int visits=0;
                while (root.state==IntegerCountBranch.State.OPEN && visits++<1000) {
                    check(s.confirmedPlan()==null && !s.confirmedInfeasible(),
                            "unverified plan became visible");
                    root.run(List.of(),List.of(),List.of(),null,()->false);
                }
                check(root.state==IntegerCountBranch.State.FOUND && root.plan.feasible(),"no physical plan");
                if (mode.contains("cancel")) cancel.set(true);
                if (mode.contains("fatal")) joined.completeExceptionally(new AssertionError("fatal sibling"));
                long bytes=b.reservedBytes(),work=b.searchWork();
                Object view;
                try { view=s.confirmedPlan(); }
                catch (CancellationException signal) { if (mode.contains("cancel")) return; throw signal; }
                catch (AssertionError signal) { if (mode.contains("fatal") && "fatal sibling".equals(signal.getMessage())) return; throw signal; }
                check(!mode.contains("cancel")&&!mode.contains("fatal"),"hard stop masked");
                System.out.println(mode+" visible="+(view==root.plan)+" live="+!joined.isDone()+" visits="+visits);
                check(view==root.plan && !joined.isDone() && bytes==b.reservedBytes() && work==b.searchWork() &&
                        field("running").get(s)==joined,"verified witness held behind join");
                PlanVerifier.verify(root.plan);
                PlanVerifier.verifyRuntimeInventory(root.plan);
                joined.complete(wave);
                while (!s.step()) {}
                check(s.result()==view && !s.infeasible(),"witness lost after merge");
            } finally { joined.complete(wave); }
        } finally { check(b.reservedBytes()==0,"witness memory "+b.reservedBytes()); }
    }
    static void improve() throws Exception {
        var rules=List.of(new GraphRecipe<>("costly","costly",List.of(new GraphRecipe.Slot<>("blank",2)),
                Map.of("die",1L)),make("cheap","blank","die"));
        var b=new PlanningBudget(0,1_000_000,1_000_000,0,64L<<20,()->false,System::nanoTime,true);
        try(var s=new IntegerCountSearch<>(new GraphCompiler<>(rules),"die",1,Map.of("blank",2L),Map.of(),
                Set.of(),Set.of(),false,true,b,0)) {
            var receipts = new PlanChannel<String>(1);
            s.forward(receipts, PlanChannel.Scope.EXACT);
            var q=queue(s,"pending");
            var root=q.getFirst();
            var other=new IntegerCountBranch<>(root.model,root.execution,root.target,root.amount,root.stock,root.seeds,
                    root.external,root.preserve,root.force,b,0,List.of());
            q.addLast(other);
            for(var branch:q){
                String id=branch==root ? "costly":"cheap";
                branch.compiledCandidate(root.model.recipes.stream().map(r->r.id().equals(id)?ONE:ZERO)
                        .toArray(BigInteger[]::new),new PlanStep.Batch(id,1));
            }
            while (s.result()==null) check(!s.step(),"retired without an incumbent");
            check(s.result().initial().equals(Map.of("blank",2L)),"lost first solution");
            var first=s.result();
            while (s.result()==first) check(!s.step(),"retired before improvement");
            check(s.result()!=null && s.result().initial().equals(Map.of("blank",1L)),"improvement not published");
            var best=s.result();
            var committed = receipts.latest();
            check(committed.plan() == best && !committed.originalInfeasible(), "better word not relayed");
            while(!s.step()) {}
            check(receipts.latest() == committed, "unchanged incumbent reissued");
            check(s.result()==best && s.result()!=first && !s.infeasible(),"incumbent regressed");
            PlanVerifier.verify(first);
            PlanVerifier.verify(best);
            PlanVerifier.verifyRuntimeInventory(best);
        }
        check(b.reservedBytes()==0,"improvement leak");
    }
    public static void main(String[] args) throws Exception {
        if (args.length==0) {
            args=("oddcontrol odd oddlegacydeferred oddopen oddlive cursor cursorpartial cursorold " +
                    "cursorcontrol cursorglobal witness cancel fatal cursorfirst cursorfirstpartial cursorchanged cursorunknown cursordeclined improve").split(" ");
        }
        for (var mode:args) {
            if (mode.startsWith("odd")) odd(mode);
            else if (mode.startsWith("cursor")) cursor(mode);
            else if (mode.equals("improve")) improve();
            else witness(mode);
        }
    }
}
