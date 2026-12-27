// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Full terminal fields leave no artificial credit. Exact reachability still applies.
 * The reference run uses ordinary integer debits and receipts, not packed markings. */
public final class StockSaturationTest {
    enum Verdict { FUNDED, LOCKED, OVERFLOW, OMITTED }
    static int checked, funded, blocked, lost, overflow, omitted;
    static long work;

    private static GraphRecipe<String> row(String id,String in,String out) {
        var slots=new ArrayList<GraphRecipe.Slot<String>>();
        var outputs=new LinkedHashMap<String,Long>();
        for (int i=0;i<in.length();i++) slots.add(new GraphRecipe.Slot<>(in.substring(i,i+1),1L));
        for (int i=0;i<out.length();i++) outputs.merge(out.substring(i,i+1),1L,Long::sum);
        return new GraphRecipe<>(id,id,slots,outputs);
    }

    private static void replay(List<GraphRecipe<String>> word,Map<String,Long> stock) {
        var have=new HashMap<>(stock);
        for (var recipe:word) {
            for (var slot:recipe.slots()) {
                long amount=have.getOrDefault(slot.key(),0L)-slot.amount();
                if (amount<0) throw new AssertionError("unfunded slot "+slot+" in "+word);
                have.put(slot.key(),amount);
            }
            recipe.outputs().forEach((k,v)->have.merge(k,v,Math::addExact));
        }
        if (have.getOrDefault("T",0L)<1) throw new AssertionError("not delivered "+word);
    }

    private static void run(String label, List<GraphRecipe<String>> rows, Map<String,Long> stock,
                            Verdict expected, boolean full) {
        var b=new PlanningBudget(0,500_000,500_000,0,4L<<20,()->false,System::nanoTime,true);
        var compiler=new GraphCompiler<>(rows);
        checked++;
        try (var f=CapturedStockFrontier.priced(compiler,"T",1,stock,b)) {
            if (f==null) throw new AssertionError("unexpected decline");
            int slices=0;
            boolean done;
            do {
                done=f.step();
                if (expected!=Verdict.LOCKED && f.stockExhausted())
                    throw new AssertionError("false negative on reachable target at slice "+slices);
                if (++slices>50_000) throw new AssertionError("stalled");
            } while(!done);
            if (expected==Verdict.FUNDED) {
                if (!f.refill().isEmpty() || f.path().isEmpty()) throw new AssertionError("no funded witness");
                var word=new ArrayList<GraphRecipe<String>>();
                for (var step:f.path()) {
                    if (step.width()!=0 || !step.firings().equals(BigInteger.ONE) || step.ordinal().signum()!=0)
                        throw new AssertionError("unexpected non-fixed binding "+step);
                    word.add(rows.get(step.entry()));
                }
                replay(word,stock);
                funded++;
            } else {
                if (!f.path().isEmpty()) throw new AssertionError("claimed a route through unavailable transition");
                switch (expected) {
                    case LOCKED -> {
                        if (f.stockExhausted()) blocked++;
                        else if (full) lost++;
                        else throw new AssertionError("lost ordinary credit case");
                    }
                    case OVERFLOW -> overflow++;
                    case OMITTED -> omitted++;
                    default -> throw new AssertionError("fixture");
                }
            }
        } catch (AssertionError | RuntimeException e) {
            throw new AssertionError(label+" inv="+stock+" work="+b.searchWork()+" "+e.getMessage(),e);
        } finally {
            work+=b.searchWork();
            if (b.reservedBytes()!=0 || compiler.cacheMetrics().activeSearches()!=0)
                throw new AssertionError("leak "+label+" "+b.reservedBytes());
        }
    }

    private static void orders(String label,List<GraphRecipe<String>> rows,Map<String,Long> stock,
                               Verdict expected,boolean full) {
        var order=new ArrayList<>(rows);
        run(label,order,stock,expected,full);
        Collections.reverse(order);
        run(label+" reverse",order,stock,expected,full);
        Collections.rotate(order,Math.max(1,rows.size()/2));
        run(label+" rotate",order,stock,expected,full);
    }

    private static void lots(boolean pair) {
        // Four fields if unlinked (A B T R), five if linked (A B T R S).
        // The optional second raw input shares every purchase. Exercise ignored residues too.
        int bits=63/(pair?5:4);
        long max=(1L<<bits)-1;
        var start=row("start",pair?"RRSSSB":"RB","AB");
        var sink=row("sink","A","T");
        var rows=List.of(start,sink);
        for (int offset=-1;offset<=1;offset++) for (int seed=0;seed<=1;seed++) {
            long n=max+offset;
            var stock=new LinkedHashMap<String,Long>();
            stock.put("R",pair?2*n+1:n);
            if (pair) stock.put("S",3*n+2);
            if (seed==1) stock.put("B",1L);
            // Without B no recipe can create the first B, independent of raw funding.
            if (seed==1) replay(rows,stock);
            orders((pair?"linked":"atomic")+" offset="+offset,rows,stock,
                    seed==1?Verdict.FUNDED:Verdict.LOCKED,offset==0);
        }
    }

    private static void narrow(Verdict expected,boolean pair) {
        // One terminal leaves 62 bits for 32 products. Two terminals leave 61
        // bits for 31 products. Both give exactly one bit to each product.
        // A and C are tracked internal keys. The raw row requires B and cannot
        // generate the initial B. Its price is irrelevant to the physical route.
        var path=row("grow","A",expected==Verdict.OMITTED?"BBC":"BC");
        var sink=row("sink","B","T");
        var rows=new ArrayList<>(List.of(row("keep","A","A"),path,sink,
                row("raw",pair?"RRSSSB":"RB","B")));
        for(int i=pair?6:5;i<33;i++) {
            String key="spare"+i;
            rows.add(new GraphRecipe<>(key,key,List.of(new GraphRecipe.Slot<>(key,1L)),Map.of(key,1L)));
        }
        var inv=new LinkedHashMap<String,Long>();
        inv.put("R",pair?3L:1L);
        if (pair) inv.put("S",5L);
        if (expected!=Verdict.LOCKED) inv.put("A",1L);
        // In OVERFLOW the encoded row itself fits, but the actual output
        // creates a second C. In OMITTED, BB does not fit the row's B field.
        // A->BC or A->BBC, then B->T works in unbounded arithmetic.
        if (expected==Verdict.OVERFLOW) inv.put("C",1L);
        if (expected!=Verdict.LOCKED) replay(List.of(path,sink),inv);
        // Without A the only way to create A already requires it, so T is unreachable.
        orders("narrow "+expected+" pair="+pair,rows,inv,expected,true);
    }

    public static void main(String[] args) {
        String mode=args.length==0?"strict":args[0];
        for (boolean pair:new boolean[]{false,true}) {
            if (!mode.equals("narrow")) lots(pair);
            if (!mode.equals("lots")) for (Verdict v:Verdict.values()) narrow(v,pair);
        }
        System.out.printf(Locale.ROOT,"mode=%s runs=%d funded=%d blocked=%d lost=%d overflow=%d omitted=%d searchWork=%d%n",
                mode,checked,funded,blocked,lost,overflow,omitted,work);
        if (lost!=0 && !mode.equals("observe")) throw new AssertionError("missing "+lost+" complete stock proofs");
    }
}
