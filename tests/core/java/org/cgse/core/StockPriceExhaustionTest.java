// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Independent exact oracle, no planner used to generate or solve the reference model.
 * Each R means one indivisible lot. It costs either one raw R, or 2 R plus 3 S.
 * The native replay debits all input slots before crediting any logical return.
 * The search under test sees only recipes, stock and an order.
 */
public final class StockPriceExhaustionTest {
    private static final long WORK = 1_600_000, MEMORY = 16L << 20;
    private static final long SEED = 0x681a57dL;
    private static int calls, free, charged, proofs, refused, stopped, exhausted, lost;
    private static long work;
    private enum Expect { WITNESS, BLOCKED, CUT, DECLINED, INTERRUPTED, PRESSURE }
    private record Model(String name, List<String> rules, int a, int b, int c, int r, int s,
                         int goal, int keys) {
        int available() { return s < 0 ? r : Math.min(r / 2, s / 3); }
        Map<String,Long> initial() {
            var inv = new LinkedHashMap<String,Long>();
            if (a > 0) inv.put("A", (long) a);
            if (b > 0) inv.put("B", (long) b);
            if (c > 0) inv.put("C", (long) c);
            if (r > 0) inv.put("R", (long) r);
            if (s > 0) inv.put("S", (long) s);
            return inv;
        }
        Model ordered(String suffix, List<String> order) {
            return new Model(name + suffix, List.copyOf(order), a,b,c,r,s,goal,keys);
        }
    }

    // Keep the raw cost in the state. In particular, two walks with the same
    // product multiset but different raw spend are NOT merged by this oracle.
    private record Mark(int a,int b,int c,int t,int spent) {}
    private record Move(int x,int y,int z,int lots,int u,int v,int w,int t) {
        private static int count(String s, char x) {
            int n=0;
            for (int i=0;i<s.length();i++) if (s.charAt(i)==x) n++;
            return n;
        }
        static Move parse(String s) {
            int p=s.indexOf('>');
            String left=s.substring(0,p), right=s.substring(p+1);
            return new Move(count(left,'A'),count(left,'B'),count(left,'C'),count(left,'R'),
                    count(right,'A'),count(right,'B'),count(right,'C'),count(right,'T'));
        }
        Mark fire(Mark m) {
            if (m.a<x || m.b<y || m.c<z) return null;
            return new Mark(m.a-x+u,m.b-y+v,m.c-z+w,m.t+t,m.spent+lots);
        }
    }
    private static final int NONE = Integer.MAX_VALUE;
    private static int minimum(Model m) {
        var moves = m.rules.stream().map(Move::parse).toList();
        // A direct all-raw route suffices as an upper bound. If none is present
        // we only ask about free reachability, except for the locked catalyst
        // in BLOCKED which cannot be created by any amount of raw material.
        int cap = m.available();
        for (var f : moves) if (f.t>0 && f.x+f.y+f.z==0)
            cap = Math.max(cap, ((m.goal+f.t-1)/f.t)*f.lots);
        var seen = new HashSet<Mark>();
        var todo = new PriorityQueue<Mark>(Comparator.comparingInt(Mark::spent)
                .thenComparing(Comparator.comparingInt(Mark::t).reversed())
                .thenComparingInt(v -> v.a+v.b+v.c));
        Mark start = new Mark(m.a,m.b,m.c,0,0);
        seen.add(start);
        todo.add(start);
        while (!todo.isEmpty()) {
            Mark at = todo.remove();
            if (at.t>=m.goal) return at.spent;
            for (var f : moves) {
                if (f.lots+at.spent>cap) continue;
                Mark next=f.fire(at);
                if (next!=null && seen.add(next)) todo.add(next);
            }
            if (seen.size()>200_000) throw new AssertionError("bad oracle fixture " + m);
        }
        return NONE;
    }
    private static List<GraphRecipe<String>> compile(Model m) {
        var rows = new ArrayList<GraphRecipe<String>>();
        for (String rule : m.rules) {
            String id = "p"+rows.size();
            int split=rule.indexOf('>');
            var in=new ArrayList<GraphRecipe.Slot<String>>();
            var out=new LinkedHashMap<String,Long>();
            for (int j=0;j<split;j++) {
                String k=rule.substring(j,j+1);
                if (k.equals("R") && m.s>=0) {
                    in.add(new GraphRecipe.Slot<>("R",2));
                    in.add(new GraphRecipe.Slot<>("S",3));
                } else in.add(new GraphRecipe.Slot<>(k,1));
            }
            for (int j=split+1;j<rule.length();j++) out.merge(rule.substring(j,j+1),1L,Long::sum);
            rows.add(new GraphRecipe<>(id,id,in,out));
        }
        // Identity rows do not change any oracle state. Supply a controllable
        // number of otherwise irrelevant marking fields, including bit 62.
        for (int i=5+(m.s>=0?1:0);i<m.keys;i++) {
            String id="pad"+i;
            rows.add(new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(id,1)),Map.of(id,1L)));
        }
        return rows;
    }
    private static void debit(Map<String,BigInteger> inv,String key,long amount) {
        BigInteger after=inv.getOrDefault(key,BigInteger.ZERO).subtract(BigInteger.valueOf(amount));
        if (after.signum()<0) throw new AssertionError("unfunded "+key+" by "+after);
        inv.put(key,after);
    }
    private static void replay(CapturedStockFrontier<String> f,List<GraphRecipe<String>> rows,
                               Map<String,Long> inv, long goal, Map<String,BigInteger> due) {
        var have = new HashMap<String,BigInteger>();
        inv.forEach((k,v)->have.put(k,BigInteger.valueOf(v)));
        due.forEach((k,v)->have.merge(k,v,BigInteger::add));
        if (!due.equals(f.refill())) throw new AssertionError("wrong bill "+f.refill()+" expected "+due);
        for (var hop:f.path()) {
            if (hop.width()!=0 || hop.ordinal().signum()!=0 || !BigInteger.ONE.equals(hop.firings()))
                throw new AssertionError("unexpected fixed variant "+hop);
            var row=rows.get(hop.entry());
            for (var slot:row.slots()) debit(have,slot.key(),slot.amount());
            row.outputs().forEach((k,v)->have.merge(k,BigInteger.valueOf(v),BigInteger::add));
        }
        if (have.getOrDefault("T",BigInteger.ZERO).compareTo(BigInteger.valueOf(goal))<0)
            throw new AssertionError("underdelivery "+have+" < "+goal);
    }
    private static Map<String,BigInteger> bill(Model m,int cost) {
        if (cost==NONE) throw new AssertionError("witness outside finite oracle");
        var due=new LinkedHashMap<String,BigInteger>();
        int r=cost*(m.s<0?1:2)-m.r;
        if (r>0) due.put("R",BigInteger.valueOf(r));
        if (m.s>=0 && 3*cost>m.s) due.put("S",BigInteger.valueOf(3L*cost-m.s));
        return due;
    }
    private static PlanningBudget budget(long limit, long bytes) {
        return new PlanningBudget(0, limit, 2_000_000, 0, bytes, () -> false, System::nanoTime);
    }
    private static long run(Model m,Expect expect,boolean strict,long limit,long bytes) {
        int best=minimum(m);
        boolean feasible=best<=m.available();
        var rows=compile(m);
        var compiler=new GraphCompiler<>(rows);
        var b=budget(limit,bytes);
        calls++;
        try (var f=CapturedStockFrontier.priced(compiler,"T",m.goal,m.initial(),b)) {
            if (f==null) {
                if (expect!=Expect.DECLINED) throw new AssertionError("unexpected refusal");
                refused++;
                return 0;
            }
            if (expect==Expect.DECLINED) throw new AssertionError("accepted out-of-domain model");
            int slices=0;
            boolean proved=false;
            // Consume only the free workspace *after* admission. The entry
            // must not turn failure to store a successor into an empty proof.
            long sibling = expect==Expect.PRESSURE ? b.availableBytes() : 0;
            if (sibling>0) b.reserve(sibling);
            try {
                for (;;) {
                    boolean done=f.step();
                    if (proved && !f.stockExhausted()) throw new AssertionError("non-monotone proof");
                    proved=f.stockExhausted();
                    if (proved && feasible) throw new AssertionError("false negative at slice "+slices);
                    if (done) break;
                    if (++slices>2_000_000) throw new AssertionError("unbounded");
                }
                if (expect==Expect.INTERRUPTED) throw new AssertionError("no interruption at measured boundary");
            } catch (PlanningBudget.Exhausted stop) {
                if (expect!=Expect.INTERRUPTED || stop.limit()!=PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
                if (!feasible || !b.workRejected() || f.stockExhausted() || !f.path().isEmpty() || f.steps()!=null)
                    throw new AssertionError("invalid conclusion after request exhaustion");
                stopped++;
                return b.searchWork();
            } finally {
                if (sibling>0) b.release(sibling);
            }
            if (proved) proofs++;
            if (expect==Expect.CUT || expect==Expect.PRESSURE) {
                if (!feasible || proved || !f.path().isEmpty())
                    throw new AssertionError("expected incomplete feasible case");
                stopped++;
            } else if (expect==Expect.BLOCKED) {
                if (feasible || !f.path().isEmpty()) throw new AssertionError("impossible startup");
                exhausted++;
                if (!proved) {
                    lost++;
                    if (strict) throw new AssertionError("lost exhaustive empty-queue proof");
                }
            } else {
                if (f.path().isEmpty()) throw new AssertionError("no witness, proof="+proved);
                if (feasible==proved) throw new AssertionError("stock cover and witness disagree");
                replay(f,rows,m.initial(),m.goal,bill(m,best));
                if (feasible) free++; else charged++;
            }
            return b.searchWork();
        } catch (AssertionError | RuntimeException e) {
            throw new AssertionError(m+" bestLots="+best+" limit="+limit+" bytes="+bytes+
                    " work="+b.searchWork()+" reason="+e.getMessage(),e);
        } finally {
            work+=b.searchWork();
            if (b.reservedBytes()!=0 || compiler.cacheMetrics().activeSearches()!=0)
                throw new AssertionError("leaked "+b.reservedBytes()+" "+m);
        }
    }
    private static void orders(Model m, Expect expect,boolean strict) {
        var copy=new ArrayList<>(m.rules);
        run(m,expect,strict,WORK,MEMORY);
        Collections.reverse(copy);
        run(m.ordered("-reverse",copy),expect,strict,WORK,MEMORY);
        Collections.rotate(copy,copy.size()/2);
        run(m.ordered("-rotate",copy),expect,strict,WORK,MEMORY);
    }
    private static void guards() {
        var ok=List.of("A>B","B>T","C>C","R>T");
        for (int keys:new int[]{31,32,62,63,64}) for (int stock=0;stock<=1;stock++) {
            // Include A>A so that the only terminal is R; A can have initial stock.
            var withA=new ArrayList<>(ok);
            withA.add("A>A");
            orders(new Model("lanes-"+keys,withA,stock,0,0,0,-1,1,keys),
                    keys>63?Expect.DECLINED:Expect.WITNESS,false);
        }
        // Exactly one terminal takes one bit. The 62 remaining bits give
        // 31 internal fields two bits each, but 32 fields only one bit each.
        for (int keys:new int[]{32,33}) {
            var expected=keys==32?Expect.WITNESS:Expect.CUT;
            // Fully representable costs, but A -> B+C would overflow a one-bit C field.
            orders(new Model("overflow",List.of("A>A","A>BC","B>T","R>T"),1,0,1,0,-1,1,keys),
                    expected,false);
            // BB -> T cannot fit one bit, even though A -> AB can fire twice.
            orders(new Model("missing-row",List.of("A>AB","BB>T","C>C","R>T"),1,0,0,0,-1,1,keys),
                    expected,false);
        }
        // Exercise both the sign bit in the transition mask and the unindexed path.
        for (int n:new int[]{63,64,65}) {
            var rows=new ArrayList<String>();
            while (rows.size()<n-5) rows.add("A>A");
            rows.addAll(List.of("A>B","B>C","C>A","BC>T","RR>T"));
            orders(new Model("rows-"+n,rows,2,0,0,0,-1,1,0),Expect.WITNESS,false);
            orders(new Model("rows-poor-"+n,rows,1,0,0,0,-1,1,0),Expect.WITNESS,false);
        }
        // The first term in the selected set can require a different transition
        // to keep its starter. The independent oracle checks every ordering.
        for (int stock=0;stock<=2;stock++) {
            orders(new Model("starter",List.of("A>AB","AC>B","B>C","BC>T","A>T","RR>T"),
                    stock,0,0,0,-1,1,0),Expect.WITNESS,false);
            orders(new Model("fork",List.of("A>A","A>B","A>AC","BC>T","RR>T"),
                    stock,0,0,0,-1,1,0),Expect.WITNESS,false);
        }
        var rows=new ArrayList<String>();
        for (int i=0;i<58;i++) rows.add("A>A");
        rows.addAll(List.of("C>A","B>C","A>B","C>T","R>T"));
        var cut=new Model("cuts",rows,1,0,0,0,-1,1,0);
        run(cut,Expect.DECLINED,false,WORK,512);
        run(cut,Expect.PRESSURE,false,WORK,MEMORY);
        long complete=run(cut,Expect.WITNESS,false,WORK,MEMORY);
        // Same fresh catalog on both sides of the measured request boundary.
        if (complete<=1) throw new AssertionError("fixture has no interruption window");
        run(cut,Expect.INTERRUPTED,false,complete-1,MEMORY);
        run(cut,Expect.WITNESS,false,complete,MEMORY);
    }
    private static void empty(boolean strict) {
        // B is required as a catalyst, is never initially present and no
        // supplier can produce the first B. No reachable paid state exists.
        for (int linked:new int[]{-1,0})
            orders(new Model("empty-closed",List.of("RB>AB","A>T","C>C"),0,0,0,0,linked,1,0),
                    Expect.BLOCKED,strict);
    }
    private static void decline(String label, List<GraphRecipe<String>> rows,Map<String,Long> stock) {
        var b=budget(WORK,MEMORY);
        try (var f=CapturedStockFrontier.priced(new GraphCompiler<>(rows),"T",1,stock,b)) {
            if (f!=null) throw new AssertionError("out of domain "+label);
            refused++;
            calls++;
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError(label+" leaked "+b.reservedBytes());
        }
    }
    private static GraphRecipe<String> raw(String id,long r,long s,boolean config) {
        var slots=new ArrayList<GraphRecipe.Slot<String>>();
        if (r>0) slots.add(new GraphRecipe.Slot<>("R",r,0,config));
        if (s>0) slots.add(new GraphRecipe.Slot<>("S",s));
        return new GraphRecipe<>(id,id,slots,Map.of("T",1L));
    }
    private static void rawEdges() {
        var linked=raw("link",2,3,false);
        for (var other:List.of(raw("differentSlope",4,5,false),raw("subset",2,0,false),
                raw("otherSubset",0,3,false))) {
            decline(other.id(),List.of(linked,other),Map.of());
            decline("reverse "+other.id(),List.of(other,linked),Map.of());
        }
        decline("config",List.of(raw("cfg",1,0,true)),Map.of());
        decline("target-carry",List.of(linked),Map.of("T",1L));
        decline("consumed-target",List.of(linked,new GraphRecipe<>("reduce","reduce",
                List.of(new GraphRecipe.Slot<>("T",1)),Map.of("A",1L))),Map.of());
        // Paid stock restoration including a sub-unit residue and a debit that
        // exceeds a signed long after exactly two physical firings.
        var rows=List.of(raw("huge",Long.MAX_VALUE,0,false));
        var inv=Map.of("R",7L);
        var due=Map.of("R",BigInteger.valueOf(Long.MAX_VALUE).shiftLeft(1).subtract(BigInteger.valueOf(7)));
        var b=budget(WORK,MEMORY);
        try(var f=CapturedStockFrontier.priced(new GraphCompiler<>(rows),"T",2,inv,b)) {
            if (f==null) throw new AssertionError("declined high scale");
            while (!f.step()) {}
            if (!f.stockExhausted() || f.path().size()!=2) throw new AssertionError("high scale");
            replay(f,rows,inv,2,due);
            calls++; proofs++; charged++;
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("large debit leak");
        }
    }
    private static void matrix() {
        var rows=List.of("A>B","B>C","C>A","AB>AC","AB>C","C>T","R>B","RR>T");
        for (int a=0;a<=1;a++) for (int b=0;b<=1;b++) for (int c=0;c<=1;c++)
            for (int goal=1;goal<=2;goal++) for (int r=0;r<=4;r++) for(int s:new int[]{-1,0,2,3,5,6})
                orders(new Model("sweep",rows,a,b,c,r,s,goal,0),Expect.WITNESS,false);
    }
    private static String token(Random random) {
        return String.valueOf("ABC".charAt(random.nextInt(3)));
    }
    private static void random(int count,long seed) {
        Random rand=new Random(seed);
        for (int k=0;k<count;k++) {
            // No free growth. Raw-bearing transitions add up to two internal
            // units per lot. The direct route costs at most four lots. This
            // bounds the independent enumeration without any stock truncation.
            var rows=new ArrayList<>(List.of("A>B","B>C","C>A","RR>T","R>"+token(rand)));
            int n=3+rand.nextInt(5);
            for (int j=0;j<n;j++) {
                int x=1+rand.nextInt(2);
                int raw=rand.nextInt(3)==0?1:0;
                StringBuilder left=new StringBuilder(raw==0?"":"R");
                for (int i=0;i<x;i++) left.append(token(rand));
                int y=1+rand.nextInt(x+raw);
                StringBuilder right=new StringBuilder();
                for (int i=0;i<y;i++) right.append(rand.nextInt(4)==0?"T":token(rand));
                rows.add(left+">"+right);
            }
            Collections.shuffle(rows,rand);
            orders(new Model("random-"+seed+"-"+k,rows,rand.nextInt(2),rand.nextInt(2),rand.nextInt(2),
                    rand.nextInt(5),rand.nextBoolean()?-1:rand.nextInt(8),1+rand.nextInt(2),0),Expect.WITNESS,false);
        }
    }
    public static void main(String[] args) {
        String mode=args.length>0?args[0]:"strict";
        int n=args.length>1?Integer.parseInt(args[1]):64;
        long seed=args.length>2?Long.decode(args[2]):SEED;
        switch(mode) {
            case "all","strict" -> { guards(); rawEdges(); matrix(); random(n,seed); empty(mode.equals("strict")); }
            case "empty" -> empty(true);
            case "guards" -> { guards(); rawEdges(); }
            case "random" -> random(n,seed);
            case "matrix" -> matrix();
            default -> throw new IllegalArgumentException(mode);
        }
        System.out.printf(Locale.ROOT,"mode=%s n=%d seed=%d calls=%d free=%d paid=%d proof=%d declined=%d cuts=%d locked=%d lost=%d searchWork=%d%n",
                mode,n,seed,calls,free,charged,proofs,refused,stopped,exhausted,lost,work);
    }
}
