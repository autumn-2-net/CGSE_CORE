// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.StringJoiner;

import static java.math.BigInteger.ZERO;
import static java.math.BigInteger.valueOf;
import static org.cgse.core.CapturedRecipe.*;

/**
 * Persistent line protocol for search_physical.py. No recipe order hints,
 * expected bill, missing-material labels or planted counts are accepted.
 */
public final class PhysicalModelProbe {
    private static final long MEMORY = Long.getLong("memory", 256L << 20);
    private static final boolean PREVIEW = !Boolean.getBoolean("noPreview");
    private static final boolean TRACE = Boolean.getBoolean("diagnostics");
    private static final com.sun.management.ThreadMXBean BEAN =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    private record Rule(Map<String, Long> outputs, List<Map<String, Long>> slots) {
        CapturedRecipe<String> capture() {
            var inputs = slots.stream().map(slot -> new Input<>(1, slot.entrySet().stream()
                    .map(e -> new Candidate<>(new Amount<>(e.getKey(), e.getValue()), null, false))
                    .toList(), InputMode.INDIVISIBLE)).toList();
            return new CapturedRecipe<>(inputs, outputs.entrySet().stream()
                    .map(e -> new Amount<>(e.getKey(), e.getValue())).toList(), true, false);
        }
    }

    private static Map<String, Long> port(String text) {
        var result = new LinkedHashMap<String, Long>();
        if (!text.isEmpty()) for (String part : text.split(",")) {
            int at = part.indexOf('=');
            long n = Long.parseLong(part.substring(at + 1));
            if (n <= 0 || result.put(part.substring(0, at), n) != null) throw new IllegalArgumentException(text);
        }
        return result;
    }

    // An independent audit of the selected physical bindings and prefix
    // inventories. Treat the debit as occurring before any receipt. Never
    // trust the planner's aggregated inputs or flatten a long repeat.
    private static final class Prefix {
        private final Map<String, BigInteger> need = new HashMap<>(), change = new HashMap<>();

        private void debit(String k, long n) {
            var remaining = change.merge(k, valueOf(n).negate(), BigInteger::add);
            if (remaining.signum() < 0) need.merge(k, remaining.negate(), BigInteger::max);
        }

        private void append(Prefix body, long copies) {
            if (copies == 0) return;
            if (copies < 0) throw new AssertionError("negative repeat");
            body.need.forEach((key, first) -> {
                var delta = body.change.getOrDefault(key, ZERO);
                var last = first.subtract(delta.multiply(valueOf(copies - 1)));
                var debt = first.max(last).subtract(change.getOrDefault(key, ZERO));
                if (debt.signum() > 0) need.merge(key, debt, BigInteger::max);
            });
            body.change.forEach((key, delta) -> change.merge(key, delta.multiply(valueOf(copies)), BigInteger::add));
        }
    }

    private static void replay(Prefix state, PlanStep step, Map<String, GraphRecipe<String>> recipes,
                               Map<String, Rule> source) {
        if (step instanceof PlanStep.Sequence sequence) {
            for (var child : sequence.children()) replay(state, child, recipes, source);
        } else if (step instanceof PlanStep.Repeat repeat) {
            var body = new Prefix();
            replay(body, repeat.body(), recipes, source);
            state.append(body, repeat.times());
        } else if (step instanceof PlanStep.Batch batch) {
            var binding = recipes.get(batch.recipe());
            var rule = source.get(binding.binding());
            if (rule == null || !rule.outputs.equals(binding.outputs()) ||
                    rule.slots.size() != binding.slots().size()) throw new AssertionError("foreign recipe " + batch);
            var one = new Prefix();
            var seen = new boolean[rule.slots.size()];
            for (var slot : binding.slots()) {
                int port = slot.inputSlot();
                if (seen[port] || slot.reusable() || slot.configuration() ||
                        slot.amount() != rule.slots.get(port).getOrDefault(slot.key(), 0L))
                    throw new AssertionError("invalid physical binding " + slot);
                seen[port] = true;
                one.debit(slot.key(), slot.amount());
            }
            rule.outputs.forEach((k, v) -> one.change.merge(k, valueOf(v), BigInteger::add));
            state.append(one, batch.runs());
        } else throw new AssertionError(step);
    }

    private static void check(GraphPlan<String> plan, Map<String, Long> stock, long amount, Map<String, Rule> rules) {
        if (!plan.target().equals("T") || plan.amount() != amount || !plan.seeds().isEmpty())
            throw new AssertionError("request changed");
        if (!plan.status().executable() && !plan.status().preview() && plan.missingExact().isEmpty()) return;
        var audit = new Prefix();
        replay(audit, plan.steps(), plan.recipes(), rules);
        if (audit.change.getOrDefault("T", ZERO).compareTo(valueOf(amount)) < 0 ||
                audit.need.containsKey("T")) throw new AssertionError("delivery not covered");
        var bill = new TreeMap<String, BigInteger>();
        audit.need.forEach((k, v) -> {
            var gap = v.subtract(valueOf(stock.getOrDefault(k, 0L)));
            if (gap.signum() > 0) bill.put(k, gap);
        });
        if (!bill.equals(plan.missingExact()) || plan.status().executable() != bill.isEmpty() ||
                !audit.need.equals(PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", amount, plan.seeds())))
            throw new AssertionError("prefix " + audit.need + " bill " + bill + " reported " + plan.missingExact() +
                    " exact " + PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", amount, plan.seeds()));
        plan.initialExact().forEach((k, n) -> {
            if (n.compareTo(valueOf(stock.getOrDefault(k, 0L)).add(bill.getOrDefault(k, ZERO))) > 0)
                throw new AssertionError("underfunded initial " + k);
        });
        var funded = plan.status().executable() ? plan : new GraphPlan<>("T", amount, false, plan.steps(), plan.recipes(),
                plan.initialExact(), plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
    }

    private static long allocated() {
        return BEAN.getThreadAllocatedBytes(Thread.currentThread().getId());
    }

    private static int failures;

    private static String run(String line) {
        var fields = line.split("\t", -1);
        long limit = Long.parseLong(fields[0]), amount = Long.parseLong(fields[1]);
        var stock = port(fields[2]);
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        var source = new LinkedHashMap<String, Rule>();
        for (int i = 3; i < fields.length; i++) {
            String id = "r" + (i - 3);
            var ports = fields[i].split(";");
            var slots = new ArrayList<Map<String, Long>>();
            for (int j = 1; j < ports.length; j++) slots.add(port(ports[j]));
            var rule = new Rule(port(ports[0]), slots);
            source.put(id, rule);
            entries.add(new CapturedCatalog.Entry<>(id, id, rule.capture()));
        }
        long allocated = allocated(), start = System.nanoTime();
        var budget = new PlanningBudget(0, limit, limit, 8192, MEMORY, () -> false, System::nanoTime);
        budget.enableMetrics();
        var catalog = new CapturedCatalog<>(entries);
        GraphPlan<String> plan;
        String exhausted = "-";
        boolean proof;
        try (var work = catalog.begin("T", amount, stock, false, true, budget)
                .graphMode(GraphMode.FULL).conditionalPreviews(PREVIEW)) {
            CapturedCatalog.Result<String> result;
            try {
                while (!work.step()) { /* use the ordinary sliced planner */ }
                result = work.result();
            } catch (PlanningBudget.Exhausted limitHit) {
                exhausted = limitHit.limit().name();
                result = work.limited(limitHit);
            }
            plan = result.plan();
            proof = plan.status().originalInfeasible();
            if (plan.status().stop().resourceLimit()) exhausted = plan.status().stop().name();
        }
        long elapsed = System.nanoTime() - start, bytes = allocated() - allocated;
        if (budget.reservedBytes() != 0) throw new AssertionError("reservation leak " + budget.reservedBytes());
        boolean valid = true;
        try {
            check(plan, stock, amount, source);
        } catch (AssertionError error) {
            System.err.println("initial=" + plan.initialExact() + " result=" + plan.status() +
                    " seeds=" + plan.seeds() + " limit=" + exhausted + " steps=" + plan.steps());
            System.err.println(budget.diagnostics());
            if (!Boolean.getBoolean("collectValidationErrors")) throw error;
            System.err.println(line);
            error.printStackTrace(System.err);
            failures++;
            valid = false;
        }
        StringJoiner bill = new StringJoiner(",");
        new TreeMap<>(plan.missingExact()).forEach((k, v) -> bill.add(k + "=" + v));
        return String.join("\t", !valid ? "INVALID" : plan.status().executable() ? "ok" : plan.status().preview() ? "preview" : plan.status().proof().name(),
                bill.toString(), "" + budget.searchWork(), "" + budget.compilationWork(), "" + budget.peakBytes(),
                "" + elapsed, "" + bytes, exhausted, "" + proof,
                TRACE ? budget.diagnostics().replaceAll("[\\t\\r\\n]", " ") : "");
    }

    public static void main(String[] args) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = input.readLine()) != null;) {
            try {
                System.out.println(run(line));
            } catch (RuntimeException | AssertionError failure) {
                System.err.println(line);
                throw failure;
            }
        }
        // A comparison against an older build can collect all violations
        // in a single pass. It must still terminate with a failing status.
        if (failures != 0) throw new AssertionError("Invalid plans: " + failures);
    }
}
