// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** Portable startup proof replay. A dominated producer must not dislodge
 * the same affordable replenishment when both bindings are present. */
public final class CapturedStartupReplayTest {
    static final int T=0, A=1, B=2;
    static CapturedProof.Pattern row(String id,int[] keys,long[] amounts,Map<Integer,Long> out) {
        var ports=new ArrayList<CapturedRecipe.Input<Integer>>();
        for(int i=0;i<keys.length;i++) ports.add(new CapturedRecipe.Input<>(1,List.of(
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(keys[i],amounts[i]),null,false))));
        return new CapturedProof.Pattern(id,id,ports,out.entrySet().stream()
                .map(e->new CapturedRecipe.Amount<>(e.getKey(),e.getValue())).toList(),true,true);
    }
    static void check(String mode) {
        var patterns=new ArrayList<CapturedProof.Pattern>();
        patterns.add(row("make",new int[]{A},new long[]{1},Map.of(T,1L)));
        var costly=row("costly",new int[]{A},new long[]{3},Map.of(B,1L));
        var cheap=row("cheap",new int[]{A},new long[]{1},Map.of(B,1L));
        boolean read=mode.startsWith("read");
        if (read) {
            if (mode.equals("readHigher")) patterns.add(row("large", new int[]{A},new long[]{2}, Map.of(A,2L,B,1L)));
            if (mode.equals("readMixed")) patterns.add(row("trueGain", new int[]{A},new long[]{2}, Map.of(A,3L)));
            patterns.add(row("amp",new int[]{A,B},new long[]{1,1},Map.of(A,1L,B,2L)));
        } else {
            if(mode.equals("expensive") || mode.equals("insufficient")) patterns.add(costly);
            if(!mode.equals("insufficient")) patterns.add(cheap);
            if(mode.equals("cheap")) patterns.add(costly);
            patterns.add(row("renew",new int[]{A,B},new long[]{1,1},Map.of(A,3L)));
        }
        var stock=read ? Map.of(A,mode.equals("readSpent")?1L:2L,B,1L) : Map.of(A,4L);
        var request=new CapturedProof.Request(T,1L,stock,Set.of(),Map.of(),true,true);
        var cover=new CapturedCatalog.Coverage(1,patterns.stream().map(row->new CapturedCatalog.DomainCoverage(
                row.id(),BigInteger.ONE,BigInteger.ONE,List.of(),true)).toList(),true);
        var make=new GraphRecipe<>("make#0","make",List.of(new GraphRecipe.Slot<>(A,1L,0)),Map.of(T,1L));
        var ops=List.of(new CapturedProof.Instruction(CapturedProof.Kind.BATCH,make.id(),List.of(),1));
        var word=new CapturedProof.Witness(Map.of(make.id(),make),ops,Map.of(A,BigInteger.ONE),Map.of());
        var report=CapturedProof.verify(new CapturedProof.Certificate(
                new CapturedProof.Snapshot(3,patterns,true),request,cover,word),1_000_000,8L<<20);
        System.out.println(mode+" "+report);
        if(report.coverage()!=CountProof.Verdict.VERIFIED || !report.witnessPresent())
            throw new AssertionError(mode+" invalid setup");
        boolean positive=read ? mode.equals("readHeld") : !mode.equals("insufficient");
        if (!positive && report.execution()!=CountProof.Verdict.INCOMPLETE) throw new AssertionError("no proof " + mode);
        if((report.execution()==CountProof.Verdict.VERIFIED)!=positive)
            throw new AssertionError(mode+" expected reachable="+positive);
    }
    public static void main(String[] args) {
        for (var mode : new String[]{"solo", "cheap", "expensive", "insufficient", "readHeld", "readSpent",
                "readHigher", "readMixed"}) check(mode);
    }
}
