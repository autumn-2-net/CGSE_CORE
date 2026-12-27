// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * The selector compares vectors lexicographically, each vector with
 * componentwise <=. Incomparability stops comparison at the first distinct
 * vector. If x precedes y at i and y precedes z at j, equality holds through
 * min(i,j)-1 and x strictly precedes z at min(i,j). This remains true when
 * any step used only a strict preference among the first four coordinates.
 * A discarded nonwinner therefore cannot dominate an improving candidate.
 */
public final class CountPreferenceOrderTest {
    private static final BigInteger H=BigInteger.ONE.shiftLeft(80);
    private static final List<Map<String,BigInteger>> V=List.of(
            Map.of(),Map.of("a",BigInteger.ONE),Map.of("b",H));
    // Independent oracle: 0 is empty, 1 and 2 occupy different units.
    private static boolean lex(int[] x,int[] y,int width) {
        for (int i=0;i<width;i++) if (x[i]!=y[i])
            return i==3 ? x[i]<y[i] : x[i]==0;
        return false;
    }
    private static boolean pareto(int[] x,int[] y) {
        boolean strict=false;
        for (int i=0;i<x.length;i++) if (x[i]!=y[i]) {
            if (i==3 ? x[i]>y[i] : x[i]!=0) return false;
            strict=true;
        }
        return strict;
    }
    public static void main(String[] ignored) throws Exception {
        var ctor=PlanPreference.class.getDeclaredConstructor(Map.class,Map.class,Map.class,
                Map.class,Map.class,BigInteger.class);
        ctor.setAccessible(true);
        var coords=new ArrayList<int[]>();
        var prices=new ArrayList<PlanPreference<String>>();
        final int n=3*3*3*2*3*3;
        var better=new BitSet[n];
        var improvements=new BitSet[n];
        var dominance=new BitSet[n];
        for (int id=0;id<n;id++) {
            int[] v=new int[6];
            int q=id;
            for (int j=0;j<6;j++) { int base=j==3?2:3; v[j]=q%base; q/=base; }
            coords.add(v);
            @SuppressWarnings("unchecked") var p=(PlanPreference<String>)ctor.newInstance(
                    V.get(v[0]),V.get(v[4]),V.get(v[1]),V.get(v[2]),V.get(v[5]),v[3]==0?BigInteger.ONE:H);
            prices.add(p);
            better[id]=new BitSet(n); improvements[id]=new BitSet(n); dominance[id]=new BitSet(n);
        }
        for (int i=0;i<n;i++) for (int j=0;j<n;j++) {
            int[] x=coords.get(i), y=coords.get(j);
            var a=prices.get(i); var b=prices.get(j);
            boolean p=a.preferredTo(b), d=pareto(x,y);
            if (p!=lex(x,y,6) || d && !p)
                throw new AssertionError("pair="+i+","+j);
            if (p) { better[i].set(j); improvements[j].set(i); }
            if (d) { dominance[i].set(j); }
            if (lex(x,y,4)) {
                if (!p) throw new AssertionError("known prefix reversed by later costs");
            }
        }
        var scratch=new BitSet(n);
        for (int i=0;i<n;i++) for (int j=0;j<n;j++) {
            if (better[i].get(j)) {
                if (better[j].get(i)) throw new AssertionError("both directions");
                scratch.clear(); scratch.or(better[j]); scratch.andNot(better[i]);
                if (!scratch.isEmpty()) throw new AssertionError("transitivity at "+i+","+j);
            } else if (dominance[i].intersects(improvements[j])) {
                throw new AssertionError("nonwinner "+i+" can reject an improvement over "+j);
            }
        }
    }
}
