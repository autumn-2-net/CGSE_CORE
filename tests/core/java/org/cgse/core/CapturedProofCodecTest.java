// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;

/** Independent CGD1/2/3 bytes. Structural decoding and physical replay are separate contracts. */
public final class CapturedProofCodecTest {

    private static final String ID = "r#1";
    private static final String BINDING = "\0x\u0080\u0800\ud83d\ude80";
    private static final BigInteger WIDE = BigInteger.ONE.shiftLeft(63).add(BigInteger.valueOf(17));
    private static final long WORK = 1_000_000, MEMORY = 16L << 20;

    public static void main(String[] args) throws Exception {
        Path dir = Path.of("build/test-artifacts/captured-proof-codec");
        Files.createDirectories(dir);
        for (int version = 1; version <= 3; version++) {
            var fixture = new Fixture(version, false, true);
            Path path = dir.resolve("legacy-" + version + ".cgd");
            var proof = fixture.load(path);
            var input = proof.snapshot().patterns().get(0).inputs().get(0);
            check(input.mode() == (version == 1 ? CapturedRecipe.InputMode.LEGACY : CapturedRecipe.InputMode.MIXED),
                    "legacy input mode");
            check(proof.snapshot().patterns().get(0).binding().equals(BINDING), "modified UTF");
            check(PlanningInventory.exactAmount(proof.request().stock(), 0).equals(
                    version == 3 ? WIDE : BigInteger.valueOf(128)), "stock width");
            good(proof, true);
            Path saved = dir.resolve("saved-" + version + ".cgd");
            CapturedProof.write(saved, proof);
            var copy = CapturedProof.read(saved);
            check(copy.equals(proof), "old archive changed meaning");
            good(copy, true);
            var scope = new CapturedProof.Target(copy.snapshot(), copy.request(), GraphMode.FULL);
            var account = new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime);
            try (var upgrade = new CapturedProofWork(scope, copy, account, WORK, MEMORY)) {
                while (!upgrade.step()) {}
                var next = upgrade.latest();
                var replay = CapturedProof.verifyAgainst(next, scope, WORK, MEMORY);
                check(replay.anchored() && replay.execution() == CountProof.Verdict.VERIFIED &&
                        replay.evidence() == CountProof.Verdict.VERIFIED &&
                        next.witness().equals(proof.witness()) && next.coverage().equals(proof.coverage()),
                        "CGD" + version + " replay upgrade");
            }
            check(account.reservedBytes() == 0, "upgrade ownership");
            byte[] canonical = Files.readAllBytes(saved);
            CapturedProof.write(saved, copy);
            check(Arrays.equals(canonical, Files.readAllBytes(saved)), "non-deterministic re-encoding");
            if (version == 3 && ByteBuffer.wrap(canonical).getInt() == 0x43474433)
                check(Arrays.equals(fixture.bytes, canonical), "CGD3 layout changed");
            corruptions(fixture, dir.resolve("broken.cgd"));
            rejectedWrites(saved, proof, canonical);

            var partial = new Fixture(version, true, true);
            var sparse = partial.load(dir.resolve("sparse-" + version + ".cgd"));
            check(!sparse.coverage().complete(), "partial scope silently enlarged");
            good(sparse, true);
            partial.reject(dir.resolve("broken.cgd"), partial.octet("additional", 1));
            var only = new Fixture(version, false, false).load(dir.resolve("coverage-" + version + ".cgd"));
            good(only, false);
        }
        System.out.println("CapturedProofCodecTest PASS");
    }

    private static void good(CapturedProof.Certificate proof, boolean witness) {
        var replay = CapturedProof.verify(proof, WORK, MEMORY);
        check(replay.coverage() == CountProof.Verdict.VERIFIED && replay.witnessPresent() == witness &&
                replay.execution() == (witness ? CountProof.Verdict.VERIFIED : CountProof.Verdict.INCOMPLETE),
                "unexpected old proof verdict " + replay);
    }

    private static void corruptions(Fixture f, Path broken) throws IOException {
        f.reject(broken, f.word("magic", 0x58474431));
        f.reject(broken, f.word("resources", 0));
        f.reject(broken, f.word("patterns", 1_000_000)); // Exceeds aggregate memory before any pattern data.
        f.reject(broken, f.word("patterns", 1_000_001));
        f.reject(broken, f.word("inputs", -1));
        for (String field : List.of("complete", "external", "captured", "configuration", "reusable",
                "preserve", "force", "covered", "domainComplete", "witness", "slotConfig", "slotReusable", "hasRecipe"))
            f.reject(broken, f.octet(field, 2));
        if (f.version >= 2) f.reject(broken, f.octet("mode", 255));
        f.reject(broken, f.octet("reusable", 1));
        f.reject(broken, f.wide("multiplier", 0));
        f.reject(broken, f.word("remaining", -2));
        f.reject(broken, f.word("remaining", 3));
        f.reject(broken, f.word("secondStockKey", 0));
        f.reject(broken, f.word("target", 3));
        f.reject(broken, f.wide("secondOutput", 0));
        f.reject(broken, f.word("totalLength", 65_537));
        f.reject(broken, f.octet("total", 0));
        f.reject(broken, f.octet("kind", 255));
        f.reject(broken, f.word("child", 1));
        f.reject(broken, f.wide("batchTimes", -1));
        f.reject(broken, f.wide("sequenceTimes", 0));
        f.reject(broken, f.octet("initialAmount", 0));
        f.reject(broken, f.octet("rawZero", 0));
        f.reject(broken, f.octet("nulLead", 0xc1));
        f.reject(broken, f.octet("nulTrailing", 0x81));
        f.reject(broken, f.octet("threeByteMiddle", 0x80));
        if (f.version == 3) {
            // 00 80 ... is the necessary sign byte for 2^63 + 17. 00 7f ... is redundant.
            f.reject(broken, f.octet("wideHigh", 0x7f));
            f.reject(broken, f.octet("secondStock", 0));
        } else f.reject(broken, f.wide("secondStock", 0));
        f.reject(broken, Arrays.copyOf(f.bytes, f.bytes.length - 1));
        f.reject(broken, Arrays.copyOf(f.bytes, f.bytes.length + 1));
    }

    private static void rejectedWrites(Path saved, CapturedProof.Certificate proof, byte[] expected) throws IOException {
        var original = proof.snapshot().patterns().get(0);
        var input = original.inputs().get(0);
        var candidate = input.candidates().get(0);
        var minusOne = new CapturedRecipe.Candidate<>(candidate.stack(), -1, false, false);
        var changed = new CapturedProof.Pattern(original.id(), original.binding(),
                List.of(new CapturedRecipe.Input<>(input.multiplier(), List.of(minusOne), input.mode())),
                original.outputs(), original.external(), original.complete());
        var invalid = new CapturedProof.Certificate(new CapturedProof.Snapshot(3, List.of(changed), true),
                proof.request(), proof.coverage(), proof.witness());
        check(CapturedProof.verify(invalid, WORK, MEMORY).coverage() == CountProof.Verdict.INVALID,
                "negative return must be invalid in memory");
        fails(() -> CapturedProof.write(saved, invalid));
        var witness = proof.witness();
        var zero = new CapturedProof.Witness(witness.recipes(), witness.program(), Map.of(0, BigInteger.ZERO), witness.seeds());
        fails(() -> CapturedProof.write(saved, new CapturedProof.Certificate(
                proof.snapshot(), proof.request(), proof.coverage(), zero)));
        var forward = new CapturedProof.Instruction(CapturedProof.Kind.REPEAT, null, List.of(0), 1);
        var cyclic = new CapturedProof.Witness(witness.recipes(), List.of(forward), witness.initial(), witness.seeds());
        fails(() -> CapturedProof.write(saved, new CapturedProof.Certificate(
                proof.snapshot(), proof.request(), proof.coverage(), cyclic)));
        check(Arrays.equals(expected, Files.readAllBytes(saved)), "failed export replaced a valid archive");
    }

    /** One A -> T + B, stock A and B, one T ordered, two B retained as required. */
    private static final class Fixture {
        final int version;
        final byte[] bytes;
        private final Map<String, Integer> positions = new HashMap<>();
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final DataOutputStream out = new DataOutputStream(buffer);

        Fixture(int version, boolean sparse, boolean witness) throws IOException {
            this.version = version;
            mark("magic"); out.writeInt(0x43474430 + version);
            mark("resources"); out.writeInt(3);
            mark("complete"); out.writeBoolean(true);
            mark("patterns"); out.writeInt(1);
            out.writeUTF(ID);
            // Modified UTF length prefix, C0 80, x, C2 80, E0 A0 80, surrogate pair.
            positions.put("nulLead", buffer.size() + 2);
            positions.put("nulTrailing", buffer.size() + 3);
            positions.put("rawZero", buffer.size() + 4);
            positions.put("threeByteMiddle", buffer.size() + 8);
            out.writeUTF(BINDING);
            mark("external"); out.writeBoolean(false);
            mark("captured"); out.writeBoolean(true);
            mark("inputs"); out.writeInt(1);
            mark("multiplier"); out.writeLong(1);
            if (version >= 2) { mark("mode"); out.writeByte(2); } // MIXED
            out.writeInt(1); out.writeInt(0); out.writeLong(1);
            mark("remaining"); out.writeInt(-1);
            mark("configuration"); out.writeBoolean(false);
            mark("reusable"); out.writeBoolean(false);
            // The source pattern can contain a zero output, unlike concrete transfer maps.
            out.writeInt(3); out.writeInt(1); out.writeLong(1); out.writeInt(2); out.writeLong(1);
            out.writeInt(0); out.writeLong(0);
            mark("target"); out.writeInt(1); out.writeLong(1);
            out.writeInt(2); out.writeInt(0);
            if (version == 3) {
                byte[] stock = WIDE.toByteArray();
                out.writeInt(stock.length); positions.put("wideHigh", buffer.size() + 1); out.write(stock);
            } else out.writeLong(128);
            mark("secondStockKey"); out.writeInt(2);
            if (version == 3) integer("secondStock", 7);
            else { mark("secondStock"); out.writeLong(7); }
            seeds(); out.writeInt(0);
            mark("preserve"); out.writeBoolean(false);
            mark("force"); out.writeBoolean(true);
            out.writeLong(1);
            mark("covered"); out.writeBoolean(!sparse);
            out.writeInt(1); out.writeUTF(ID);
            integer("prefix", sparse ? 0 : 1);
            mark("totalLength"); integer("total", 1);
            mark("domainComplete"); out.writeBoolean(true);
            out.writeInt(sparse ? 1 : 0);
            if (sparse) integer("additional", 0);
            mark("witness"); out.writeBoolean(witness);
            if (witness) {
                String name = ID + "#0";
                out.writeInt(1); out.writeUTF(name); out.writeUTF(name); out.writeUTF(BINDING);
                out.writeInt(1); out.writeInt(0); out.writeLong(1); out.writeInt(0);
                mark("slotConfig"); out.writeBoolean(false);
                mark("slotReusable"); out.writeBoolean(false);
                out.writeInt(2); out.writeInt(1); out.writeLong(1); out.writeInt(2);
                mark("secondOutput"); out.writeLong(1);
                out.writeInt(3);
                mark("kind"); out.writeByte(0); // BATCH
                mark("hasRecipe"); out.writeBoolean(true); out.writeUTF(name); out.writeInt(0);
                mark("batchTimes"); out.writeLong(1);
                out.writeByte(2); out.writeBoolean(false); out.writeInt(1); // REPEAT
                mark("child"); out.writeInt(0); out.writeLong(1);
                out.writeByte(1); out.writeBoolean(false); out.writeInt(1); out.writeInt(1); // SEQUENCE
                mark("sequenceTimes"); out.writeLong(1);
                out.writeInt(2); out.writeInt(0); integer("initialAmount", 1);
                out.writeInt(2); integer("initialB", 1); seeds();
            }
            out.flush();
            bytes = buffer.toByteArray();
        }

        private void seeds() throws IOException { out.writeInt(1); out.writeInt(2); out.writeLong(2); }
        private void mark(String field) { positions.put(field, buffer.size()); }
        private void integer(String field, int value) throws IOException {
            out.writeInt(1); mark(field); out.writeByte(value);
        }
        private byte[] octet(String field, int value) {
            byte[] result = bytes.clone(); result[positions.get(field)] = (byte) value; return result;
        }
        private byte[] word(String field, int value) {
            return ByteBuffer.wrap(bytes.clone()).putInt(positions.get(field), value).array();
        }
        private byte[] wide(String field, long value) {
            return ByteBuffer.wrap(bytes.clone()).putLong(positions.get(field), value).array();
        }
        private CapturedProof.Certificate load(Path path) throws IOException {
            Files.write(path, bytes);
            return CapturedProof.read(path);
        }
        private void reject(Path path, byte[] changed) throws IOException {
            int offset = Arrays.mismatch(bytes, changed);
            check(offset >= 0, "test failed to change the archive");
            Files.write(path, changed);
            try {
                CapturedProof.read(path);
            } catch (IOException expected) {
                return;
            }
            throw new AssertionError("CGD" + version + " accepted bad bytes at " + offset);
        }
    }

    @FunctionalInterface private interface Action { void run() throws IOException; }

    private static void fails(Action action) throws IOException {
        try { action.run(); } catch (IOException expected) { return; }
        throw new AssertionError("invalid captured export succeeded");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
