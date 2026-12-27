// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public final class ProofArchiveRetentionTest {
    private static final BigInteger ONE = BigInteger.ONE;
    private static final String LONG_TEXT = "X".repeat(65_536);

    private static CapturedProof.Certificate captured(String binding) {
        var request = new CapturedProof.Request(0,1,Map.of(0,1L),Set.of(),Map.of(),false,false);
        var unrelated = new CapturedProof.Pattern("P",binding,List.of(),List.of(new CapturedRecipe.Amount<>(1,1)),false,true);
        var domain = new CapturedCatalog.DomainCoverage("P",ONE,ONE,List.of(),true);
        var empty = new CapturedProof.Instruction(CapturedProof.Kind.SEQUENCE,null,List.of(),1);
        var witness = new CapturedProof.Witness(Map.of(),List.of(empty),Map.of(0,ONE),Map.of());
        var proof = new CapturedProof.Certificate(new CapturedProof.Snapshot(2,List.of(unrelated),true),
                request,new CapturedCatalog.Coverage(1,List.of(domain),true),witness);
        var replay = CapturedProof.verify(proof,1_000_000,4L << 20);
        if (replay.coverage()!=CountProof.Verdict.VERIFIED || replay.execution()!=CountProof.Verdict.VERIFIED)
            throw new AssertionError("captured control invalid " + replay);
        return proof;
    }

    private static CountProof.Journal counted(String scope, int copies, BigInteger upper) {
        var cert = new CountProof.Certificate(scope,1,List.of(new CountProof.Row(Map.of(0,ONE),upper)),
                List.of(),List.of(new CountProof.Fraction(ONE,ONE)),true);
        if (CountProof.verify(cert,1_000_000)!=CountProof.Verdict.VERIFIED) throw new AssertionError("count control invalid");
        var journal = new CountProof.Journal(32L << 20);
        for(int i=0;i<copies;i++) journal.add(cert);
        if (journal.truncated() || journal.entries().size()!=copies) throw new AssertionError("truncated input journal");
        return journal;
    }

    private static void run(String id) throws Exception {
        var dir = Files.createTempDirectory("cgse-proof-publish-");
        var file = dir.resolve("proof.bin");
        boolean snapshot = id.startsWith("capture");
        boolean normal = id.endsWith("Control");
        try {
            if (snapshot) CapturedProof.write(file,captured("old"));
            else counted("old",1,ONE.negate()).write(file);
            byte[] before = Files.readAllBytes(file);
            boolean refused = false;
            try {
                if (snapshot) CapturedProof.write(file,captured(normal ? "new" : LONG_TEXT));
                else if (id.equals("entries")) counted("many",8193,ONE.negate()).write(file);
                else if (id.equals("integer")) counted("wide",1,ONE.shiftLeft(524_288).negate()).write(file);
                else counted(normal ? "new" : LONG_TEXT,1,ONE.negate()).write(file);
            } catch (IOException expected) {
                if (normal) throw expected;
                refused = true;
            }
            byte[] after = Files.readAllBytes(file);
            System.out.println(id + " refused=" + refused + " bytes=" + before.length + "->" + after.length +
                    " same=" + Arrays.equals(before,after));
            String want = normal ? "new" : "old";
            if (snapshot) {
                var proof = CapturedProof.read(file);
                if (!proof.snapshot().patterns().get(0).binding().equals(want) ||
                        CapturedProof.verify(proof,1_000_000,4L << 20).execution()!=CountProof.Verdict.VERIFIED)
                    throw new AssertionError("lost captured witness");
            } else {
                var loaded = CountProof.read(file);
                if (loaded.entries().size()!=1 || !loaded.entries().get(0).scope().equals(want) ||
                        CountProof.verify(loaded.entries().get(0),1_000_000)!=CountProof.Verdict.VERIFIED)
                    throw new AssertionError("lost count witness");
            }
            if (!normal && (!refused || !Arrays.equals(before, after))) throw new AssertionError("damaged previous certificate");
            try (var contents = Files.list(dir)) {
                if (contents.count()!=1) throw new AssertionError("stale write artifact");
            }
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length==0) args = new String[]{"capture","count","entries","integer","captureControl","countControl"};
        for (String id : args) run(id);
    }
}
