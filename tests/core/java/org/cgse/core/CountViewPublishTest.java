// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.regex.Pattern;
import static java.math.BigInteger.*;

/** Metadata publication must not displace the mandatory original-domain check of a terminal arm. */
public final class CountViewPublishTest {
    private static final Pattern MARK=Pattern.compile("count_lcg@(\\d+): verified_witness;");
    private record Cost(long required,int step){}
    private static Cost run(String mode,Cost cut) {
        int n=16;
        var rows=new ArrayList<ExactLinearProgram.Constraint>();
        BigInteger[] low=new BigInteger[n],high=new BigInteger[n];
        Arrays.fill(low,ZERO);Arrays.fill(high,ZERO);
        high[0]=ONE; high[1]=ONE;
        high[n-1]=TWO; // plain integer LCG domain, no Boolean-only dispatch
        rows.add(new ExactLinearProgram.Constraint(Map.of(0,ONE.negate()),ONE.negate()));
        // Distinct redundant inequalities, all true on the declared box. Nonsingleton domains
        // and the exact audit size leave ordinary sharing enabled even at the final check.
        for(int r=0;r<96;r++){
            Map<Integer,BigInteger> row=new LinkedHashMap<>();
            row.put(0,ONE);
            for(int i=2;i<n-1;i++)row.put(i,valueOf(1+((r>>>(i-2))&1)));
            rows.add(new ExactLinearProgram.Constraint(row,ONE));
        }
        long check=n+rows.stream().mapToLong(v->v.terms().size()).sum();
        var b=new PlanningBudget(0,2_000_000,2_000_000,0,64L<<20,()->false,System::nanoTime,true);
        try (var models=CountModelViews.create(rows,low,high,b);var s=new CountViewSearch(models,b)) {
            s.resume(262144);
            int turns=0;
            boolean done=false,exhausted=false;
            while(!done){
                turns++;
                if(cut!=null && turns==cut.step()){
                    long remaining=cut.required()-b.searchWork()-(mode.equals("partial")?1:0);
                    if(remaining<0)throw new AssertionError("mismatched prefix");
                    b.charge(b.remainingWork()-remaining);
                }
                try { done=s.step(); } catch(PlanningBudget.Exhausted stop) {exhausted=true;break;}
            }
            var m=MARK.matcher(b.diagnostics());
            if(!m.find()) throw new AssertionError("LCG fixture not reached "+b.diagnostics());
            var out=new Cost(Long.parseLong(m.group(1))+check,turns);
            if(s.infeasible())throw new AssertionError("solvable count model declared infeasible");
            if(cut!=null&&mode.equals("partial")){
                if(!exhausted||s.counts()!=null) throw new AssertionError("unpaid final check");
            } else if(exhausted||!done||s.counts()==null||!ONE.equals(s.counts()[0])) {
                throw new AssertionError("optional facts displaced original row verification");
            }
            return out;
        }finally{
            if(b.reservedBytes()!=0)throw new AssertionError("leak "+b.reservedBytes());
        }
    }
    public static void main(String[] args){
        if (args.length == 0) {
            for (var mode : "bound partial".split(" ")) main(new String[]{mode});
            return;
        }

        var control=run(args[0],null);
        run(args[0],control);
    }
}
