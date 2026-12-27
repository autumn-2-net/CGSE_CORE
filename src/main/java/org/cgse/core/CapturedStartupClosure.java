// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Positive-only startup certificate for a finite ancestor graph with choices.
 * As in SeedStartupGuard, a payable firing makes its net products unlimited.
 * Overestimate possible producers (including unused returns) but only enable
 * actual firings. A closed component without a certificate declines this word.
 */
final class CapturedStartupClosure<K> implements AutoCloseable {
    private final List<CapturedRecipe<K>> choices;
    private final List<GraphRecipe<K>> fixed;
    private final List<K> roots;
    private final Set<K> reachable;
    private final GraphPlan<K> plan;
    private final SequenceSummary<K> summary;
    private final Map<K, Long> stock;
    private final Set<K> external;
    private final PlanningBudget budget;
    private final Map<K, List<Integer>> producers = new LinkedHashMap<>(), consumers = new LinkedHashMap<>();
    private final Deque<Integer> ready = new ArrayDeque<>();
    private final Set<Integer> queued = new HashSet<>();
    private Iterator<Integer> waking;
    private final Set<K> unlimited = new HashSet<>(), visited = new HashSet<>();
    private final Deque<K> supplied = new ArrayDeque<>(), pending = new ArrayDeque<>();
    private final Set<Integer> scanned = new HashSet<>();
    private Iterator<Integer> sources;
    private int cursor, root, priced;
    private record Rate<K>(Map<K, BigInteger> net, BigInteger units, K sole) {}
    private final List<Rate<K>> rates = new ArrayList<>();
    private Opening opening;
    private boolean accepted;
    private long memory;

    CapturedStartupClosure(List<CapturedRecipe<K>> choices, List<GraphRecipe<K>> fixed,
            List<K> roots, Set<K> reachable, GraphPlan<K> plan, SequenceSummary<K> summary, Map<K, Long> stock,
            Set<K> external, PlanningBudget budget) {
        this.choices = choices;
        this.fixed = fixed;
        this.roots = roots;
        this.reachable = reachable;
        this.plan = plan;
        this.summary = summary;
        this.stock = stock;
        this.external = external;
        this.budget = budget;
    }

    boolean step() {
        if (cursor < fixed.size() + choices.size()) {
            reserve(256);
            indexSource();
            queue(cursor++);
        } else if (waking != null) {
            if (waking.hasNext()) queue(waking.next());
            else waking = null;
        } else if (!supplied.isEmpty()) {
            waking = consumers.get(supplied.removeFirst()).iterator();
        } else if (!ready.isEmpty()) {
            int source = ready.removeFirst();
            queued.remove(source);
            // A positive coordinate upper bound is necessary to enlarge
            // the closure. Only roots and ports can observe a new supply.
            // Keep the full rate graph for the separate opening proof.
            var rate = rates.get(source);
            K key = rate.sole;
            if (rate.units.signum() == 0 || key != null && (external.contains(key) || unlimited.contains(key) ||
                    !reachable.contains(key) && !consumers.containsKey(key))) return false;
            if (source < fixed.size()) {
                var recipe = fixed.get(source);
                if (payable(recipe)) enable(recipe);
            } else try (var domain = choices.get(source - fixed.size()).domain(budget)) {
                var ordinal = domain.payable(this::capacity);
                if (ordinal != null) {
                    var firing = domain.resolve(ordinal);
                    enable(new GraphRecipe<>("startup", "startup", firing.slots(), firing.outputs()));
                }
            }
        } else if (opening != null) {
            if (opening.step()) {
                boolean blocked = opening.blocked();
                opening.close();
                opening = null;
                if (blocked) return true;
            }
        } else if (priced < roots.size()) {
            K key = roots.get(priced++);
            if (!external.contains(key) && producers.containsKey(key)) opening = new Opening(key);
        } else {
            return checkRoot();
        }
        return false;
    }

    // Build the slot-domain index against the compilation ledger.
    // Closure propagation and startup pricing remain search work.
    private void indexSource() {
        var net = new LinkedHashMap<K, BigInteger>();
        if (cursor < fixed.size()) {
            var recipe = fixed.get(cursor);
            for (var out : recipe.executionOutputs().entrySet()) {
                budget.compilationCheck();
                net.put(out.getKey(), BigInteger.valueOf(out.getValue()));
            }
            for (var input : recipe.inputs().entrySet()) {
                budget.compilationCheck();
                K key = input.getKey();
                index(consumers, key);
                // A fixed per-push debit cannot pay for each additional
                // firing. Ignore it in the upper bound on net production.
                long debit = input.getValue() - recipe.configurationInputs().getOrDefault(key, 0L);
                net.merge(key, BigInteger.valueOf(-debit), BigInteger::add);
            }
        } else {
            var recipe = choices.get(cursor - fixed.size());
            // Bound each key independently over the entire slot. The
            // coordinate maxima need not be jointly attainable, so this
            // projection can reject an opening but never certify a firing.
            long scratch = 256L * recipe.structuralSize();
            budget.reserve(scratch);
            try {
                for (var out : recipe.outputs()) {
                    budget.compilationCheck();
                    net.merge(out.what(), BigInteger.valueOf(out.amount()), BigInteger::add);
                }
                var returns = new HashSet<K>();
                for (var slot : recipe.inputs()) {
                    K common = slot.candidates().get(0).stack().what();
                    long minimum = Long.MAX_VALUE;
                    returns.clear();
                    for (var option : slot.candidates()) {
                        budget.compilationCheck();
                        var stack = option.stack();
                        K key = stack.what();
                        index(consumers, key);
                        if (!key.equals(common) || option.configuration()) common = null;
                        minimum = Math.min(minimum, stack.amount() - (key.equals(option.remaining()) ? 1 : 0));
                        if (option.remaining() != null && (option.configuration() || !key.equals(option.remaining())))
                            returns.add(option.remaining());
                    }
                    var copies = BigInteger.valueOf(slot.multiplier());
                    if (common != null) net.merge(common, copies.multiply(BigInteger.valueOf(-minimum)), BigInteger::add);
                    for (K returned : returns) { budget.compilationCheck(); net.merge(returned, copies, BigInteger::add); }
                }
            } finally {
                budget.release(scratch);
            }
        }
        reserve(192L * net.size());
        BigInteger units = BigInteger.ZERO;
        K product = null;
        for (var out : net.entrySet()) {
            budget.check();
            if (out.getValue().signum() > 0) {
                index(producers, out.getKey());
                product = units.signum() == 0 ? out.getKey() : null;
                units = units.add(out.getValue());
            }
        }
        rates.add(new Rate<>(net, units, product));
    }

    /**
     * A paid firing does not make its output free. Price each intermediate
     * by the least compulsory debit of the spent key per positive output
     * unit across ALL its producers. Thus every firing not producing the
     * spent key has nonpositive value change, even with coproducts. The
     * first value gain has to pay every slot at once, before its returns.
     * Independent slot minima also bound mixed and indivisible choices.
     */
    private final class Opening implements AutoCloseable {
        private final K key;
        private final Iterator<Integer> supply;
        private final Map<K, ExactRational> prices = new HashMap<>();
        private final ExactRational initial;
        private ExactRational credit = ExactRational.ZERO, threshold, minimumForms;
        private BigInteger collateral;
        private Set<K> useful;
        private long bytes;

        Opening(K key) {
            this.key = key;
            supply = producers.get(key).iterator();
            initial = ExactRational.of(finalStock(key));
        }

        // A non-root product can have positive price only if every
        // producer pays this root. Split the debit over all co-products
        // used by root sources, never over unrelated waste.
        private BigInteger units(Rate<K> rate, K form) {
            if (rate.units.equals(rate.net.get(form))) return rate.units;
            if (useful == null) {
                useful = new HashSet<>();
                for (int producer : producers.get(key)) {
                    if (producer < fixed.size()) {
                        for (K part : fixed.get(producer).inputs().keySet()) require(part);
                    } else for (var input : choices.get(producer - fixed.size()).inputs()) {
                        for (var option : input.candidates()) require(option.stack().what());
                    }
                }
            }
            var sum = BigInteger.ZERO;
            for (var item : rate.net.entrySet()) {
                budget.check();
                if (item.getValue().signum() > 0 && useful.contains(item.getKey())) sum = sum.add(item.getValue());
            }
            return sum;
        }

        private void require(K form) {
            budget.check();
            if (useful.add(form)) {
                budget.reserve(64);
                bytes += 64;
            }
        }

        private BigInteger returns(int source) {
            if (source < fixed.size()) return BigInteger.valueOf(fixed.get(source).outputs().getOrDefault(key, 0L));
            var sum = BigInteger.ZERO;
            for (var out : choices.get(source - fixed.size()).outputs()) {
                budget.check();
                if (out.what().equals(key)) sum = sum.add(BigInteger.valueOf(out.amount()));
            }
            return sum;
        }

        private ExactRational price(K form) {
            if (key.equals(form)) return ExactRational.ONE;
            if (external.contains(form) || !producers.containsKey(form)) return ExactRational.ZERO;
            var price = prices.get(form);
            if (price != null) return price;
            for (int source : producers.get(form)) {
                budget.check();
                var rate = rates.get(source);
                var balance = rate.net.get(key);
                if (balance == null || balance.signum() >= 0) {
                    price = ExactRational.ZERO;
                    break;
                }
                var unit = new ExactRational(balance.negate(), units(rate, form));
                if (collateral == null || collateral.signum() > 0) {
                    var returned = returns(source);
                    collateral = collateral == null ? returned : collateral.min(returned);
                }
                if (price == null || unit.compareTo(price) < 0) price = unit;
            }
            budget.reserve(352);
            bytes += 352;
            prices.put(form, price);
            if (price.signum() > 0) credit = credit.add(price.multiply(ExactRational.of(finalStock(form))));
            return price;
        }

        private ExactRational cost(int source) {
            var total = ExactRational.ZERO;
            var forms = ExactRational.ZERO;
            if (source < fixed.size()) {
                for (var input : fixed.get(source).inputs().entrySet()) {
                    budget.check();
                    var cost = price(input.getKey()).multiply(ExactRational.of(BigInteger.valueOf(input.getValue())));
                    total = total.add(cost);
                    if (!input.getKey().equals(key)) forms = forms.add(cost);
                }
            } else {
                for (var slot : choices.get(source - fixed.size()).inputs()) {
                    ExactRational minimum = null;
                    boolean canUseRoot = false;
                    for (var option : slot.candidates()) {
                        budget.check();
                        var part = option.stack();
                        canUseRoot |= part.what().equals(key);
                        var amount = price(part.what()).multiply(ExactRational.of(BigInteger.valueOf(part.amount())));
                        if (minimum == null || amount.compareTo(minimum) < 0) minimum = amount;
                    }
                    var cost = minimum.multiply(ExactRational.of(BigInteger.valueOf(slot.multiplier())));
                    total = total.add(cost);
                    if (!canUseRoot) forms = forms.add(cost);
                }
            }
            if (minimumForms == null || forms.compareTo(minimumForms) < 0) minimumForms = forms;
            return total;
        }

        boolean step() {
            int source = supply.next();
            var ratesHere = rates.get(source).net;
            var gain = ExactRational.of(ratesHere.get(key));
            // A co-product of this root source has a producer with no
            // root debit (this one), so its price is zero by definition.
            for (var net : ratesHere.entrySet()) {
                budget.check();
                if (net.getValue().signum() < 0)
                    gain = gain.add(price(net.getKey()).multiply(ExactRational.of(net.getValue())));
            }
            var debit = cost(source);
            if (gain.signum() > 0) {
                if (threshold == null || debit.compareTo(threshold) < 0) threshold = debit;
            }
            return !supply.hasNext() || threshold != null && !blocked();
        }

        boolean blocked() {
            var available = initial.add(credit);
            if (threshold != null && threshold.compareTo(available) > 0) return true;
            // Before the first net root gain, all paid conversions draw
            // from initial stock. The last conversion must still front its
            // returned collateral. Do not require it when held forms suffice.
            return collateral != null && minimumForms.compareTo(credit) > 0 &&
                    minimumForms.add(ExactRational.of(collateral)).compareTo(available) > 0;
        }
        public void close() { budget.release(bytes); bytes = 0; }
    }

    private void queue(int source) {
        if (queued.add(source)) ready.addLast(source);
    }

    private void index(Map<K, List<Integer>> edges, K key) {
        reserve(224);
        var list = edges.computeIfAbsent(key, ignored -> new ArrayList<>());
        if (list.isEmpty() || list.get(list.size() - 1) != cursor) list.add(cursor);
    }

    private BigInteger capacity(K key) {
        if (external.contains(key) || unlimited.contains(key) || !producers.containsKey(key)) return null;
        // A conditional word is tested against its actual initial funding.
        return finalStock(key);
    }

    private BigInteger finalStock(K key) {
        return summary.remaining(key, plan.target(), plan.amount(), stock, plan.seeds());
    }

    private boolean payable(GraphRecipe<K> recipe) {
        for (var input : recipe.inputs().entrySet()) {
            budget.check();
            var have = capacity(input.getKey());
            if (have != null && have.compareTo(BigInteger.valueOf(input.getValue())) < 0) return false;
        }
        return true;
    }

    private void enable(GraphRecipe<K> recipe) {
        for (var out : recipe.outputs().entrySet()) {
            budget.check();
            K key = out.getKey();
            if (out.getValue() > recipe.inputs().getOrDefault(key, 0L) && unlimited.add(key) && consumers.containsKey(key))
                supplied.addLast(key);
        }
    }

    // A stalled root is still safe when no possible producer ancestry
    // consumes it, or its exact final stock covers every such firing.
    private boolean checkRoot() {
        if (root == roots.size()) { accepted = true; return true; }
        K key = roots.get(root);
        var have = capacity(key);
        if (have == null) { root++; return false; }
        if (sources == null) enqueue(key);
        if (sources != null && sources.hasNext()) {
            int index = sources.next();
            if (!scanned.add(index)) return false;
            if (index < fixed.size()) {
                var inputs = fixed.get(index).inputs();
                if (have.compareTo(BigInteger.valueOf(inputs.getOrDefault(key, 0L))) < 0) return true;
                for (K input : inputs.keySet()) { budget.check(); enqueue(input); }
            } else {
                BigInteger needed = BigInteger.ZERO;
                for (var slot : choices.get(index - fixed.size()).inputs()) {
                    long max = 0;
                    for (var option : slot.candidates()) {
                        budget.check();
                        var stack = option.stack();
                        enqueue(stack.what());
                        if (key.equals(stack.what())) max = Math.max(max, stack.amount());
                    }
                    needed = needed.add(BigInteger.valueOf(max).multiply(BigInteger.valueOf(slot.multiplier())));
                }
                if (have.compareTo(needed) < 0) return true;
            }
        } else if (!pending.isEmpty()) {
            sources = producers.get(pending.removeFirst()).iterator();
        } else {
            visited.clear(); scanned.clear(); sources = null; root++;
        }
        return false;
    }

    private void enqueue(K input) {
        if (producers.containsKey(input) && visited.add(input)) pending.addLast(input);
    }

    boolean accepted() { return accepted; }

    private void reserve(long bytes) {
        budget.reserve(bytes);
        memory += bytes;
    }

    @Override public void close() {
        if (opening != null) { opening.close(); opening = null; }
        rates.clear();
        producers.clear(); consumers.clear(); unlimited.clear(); pending.clear(); visited.clear(); scanned.clear();
        supplied.clear(); queued.clear(); ready.clear(); sources = null; waking = null;
        budget.release(memory); memory = 0;
    }
}
