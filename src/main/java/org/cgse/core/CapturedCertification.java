// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedProof.Claim.*;

/**
 * Optional continuation, owned by one frozen FULL request and one word.
 * The physical result is visible before this starts. Each successful claim
 * can be committed independently of more expensive or interrupted rounds.
 */
final class CapturedCertification<K> implements AutoCloseable {
    private enum Phase { READ, STOCK, TYPES, UNITS, SEEDS, SEED_UNITS, PRICE, CHECK, DONE }

    private final CapturedBounds.Order<K> order;
    private GraphPlan<K> plan;
    private Map<K, BigInteger> bill;
    private final PlanningBudget budget;
    private final List<CapturedCatalog.Entry<K>> entries;
    private final List<CapturedBounds.Rule<K>> rules = new ArrayList<>();
    private final CapturedBounds<K> bounds;
    private final EnumSet<CapturedProof.Claim> claims = EnumSet.noneOf(CapturedProof.Claim.class);
    private CapturedBounds.Facts<K> paid = CapturedBounds.Facts.empty();
    private CapturedBounds.Price<K> price = CapturedBounds.Price.empty();
    private CapturedPriceSearch<K> separation;
    private Set<K> protectedKeys;
    private Iterator<K> keys;
    private Phase phase = Phase.READ;
    // A stronger quantity bound need not imply a previously certified
    // support bound. Never replace a cut that another obligation used.
    private final List<CapturedBounds.Price<K>> checked = new ArrayList<>();
    private BigInteger excess;
    private CapturedBounds<K>.Units units;
    private boolean direct, triedDirect, triedSupport, propagated;
    private final Set<K> materials = new HashSet<>();
    private long memory, references;
    private int at;

    CapturedCertification(List<CapturedCatalog.Entry<K>> entries, CapturedBounds.Order<K> order,
                          GraphPlan<K> plan, PlanningBudget budget) {
        this.entries = entries;
        this.order = order;
        this.plan = plan;
        this.bill = plan == null ? Map.of() : plan.missingExact();
        this.budget = budget;
        bounds = new CapturedBounds<>(rules, order, budget::check, n -> {
            if (n.bitLength() > Long.SIZE) budget.charge((n.bitLength() - 1L) / Long.SIZE);
        });
    }

    CapturedBounds.Facts<K> paid() { return paid; }

    // A checked original-stock cut precedes the bill. Its slope can certify
    // quantities on the later physical word without repeating compilation.
    void attach(GraphPlan<K> verified, CapturedBounds.Facts<K> facts) {
        if (plan != null || !paid.has(ORIGINAL_INFEASIBLE) || verified.feasible())
            throw new PlanChannel.Conflict();
        paid = facts;
        claims.addAll(facts.claims());
        plan = verified;
        bill = verified.missingExact();
        if (bill.isEmpty()) { phase = Phase.DONE; return; }
        keys = bill.keySet().iterator();
        if (price.present()) {
            excess = units.excess(price, units.gap(price), bill);
            if (excess.signum() < 0) throw new PlanChannel.Conflict();
        }
        phase = Phase.TYPES;
    }

    private boolean reserve(long bytes) {
        if (bytes < 0 || !budget.tryReserve(bytes)) return false;
        memory += bytes;
        return true;
    }

    // The proof model borrows immutable candidate lists. Maps and wide
    // amounts are allocated by key; only sparse incidence needs edge space.
    private boolean admit(K key) {
        if (materials.contains(key)) return true;
        if (!reserve(896)) return false;
        materials.add(key);
        return true;
    }

    boolean step() {
        switch (phase) {
            case READ -> {
                if (rules.isEmpty()) {
                    if (!reserve(1024 + 192L * (bill.size() + order.required().size() + (plan == null ? 0L : plan.seeds().size())))) return true;
                    for (K key : bill.keySet()) {
                        budget.check();
                        if (order.target().equals(key) || order.external().contains(key)) return true;
                    }
                }
                if (rules.size() < entries.size()) {
                    var recipe = entries.get(rules.size()).recipe();
                    if (!reserve(640 + 48L * recipe.structuralSize())) return true;
                    budget.check();
                    // The portable grammar deliberately excludes dynamic keys
                    // and malformed or host-truncated lists.
                    if (recipe.captureBounded()) return true;
                    for (var input : recipe.inputs()) {
                        budget.check();
                        if (input.multiplier() <= 0) return true;
                        for (var c : input.candidates()) {
                            budget.check();
                            if (c.stack().amount() <= 0 || c.reusable() && !c.configuration() ||
                                    !admit(c.stack().what()) || c.remaining() != null && !admit(c.remaining())) return true;
                        }
                    }
                    for (var output : recipe.outputs()) {
                        budget.check();
                        if (output.amount() < 0 || !admit(output.what())) return true;
                    }
                    references += recipe.structuralSize();
                    rules.add(new CapturedBounds.Rule<>(recipe));
                    break;
                }
                phase = plan != null && plan.feasible() ? Phase.SEEDS : Phase.STOCK;
            }
            case STOCK -> {
                if (bounds.blocked(Map.of(), null, null)) {
                    claims.add(ORIGINAL_INFEASIBLE);
                    if (bill.isEmpty()) phase = Phase.DONE;
                    else {
                        keys = bill.keySet().iterator();
                        phase = Phase.TYPES;
                    }
                } else phase = Phase.SEEDS;
            }
            case TYPES -> {
                if (bill.size() > 1 && !triedSupport) {
                    triedSupport = true;
                    if (units == null) units = bounds.new Units();
                    if (units.distinctRawDeficits() >= bill.size()) {
                        claims.add(REFILL_TYPES);
                        phase = Phase.UNITS;
                    }
                    break;
                }
                if (bill.size() == 1 || !keys.hasNext()) {
                    claims.add(REFILL_TYPES);
                    keys = bill.keySet().iterator();
                    phase = Phase.UNITS;
                } else {
                    K key = keys.next();
                    if (!bounds.forces(price, key) && !bounds.blocked(Map.of(), null, key)) {
                        keys = bill.keySet().iterator();
                        phase = Phase.UNITS;
                    }
                }
            }
            case UNITS -> {
                if (!keys.hasNext()) {
                    claims.add(REFILL_PARETO);
                    phase = price.present() ? Phase.DONE : Phase.SEEDS;
                } else {
                    K key = keys.next();
                    if ((excess == null || units.marginal(price, key, bill).compareTo(excess) <= 0)
                            && !bounds.blocked(bill, key, null)) {
                        if (direct) {
                            direct = false;
                            at = 0;
                            phase = Phase.PRICE;
                        } else phase = price.present() ? Phase.DONE : Phase.SEEDS;
                    }
                }
            }
            case SEEDS -> {
                phase = Phase.PRICE;
                if (plan != null && plan.preserveSeeds() && PlanRetention.usable(plan) && returnsCovered()) {
                    protectedKeys = bounds.catalysts();
                    if (!bounds.coversSeeds(protectedKeys, plan.seeds(), plan.initialExact())) break;
                    if (bounds.smallerSupportBlocked(protectedKeys, plan.seeds())) claims.add(SEED_TYPES);
                    keys = plan.seeds().keySet().iterator();
                    phase = Phase.SEED_UNITS;
                }
            }
            case SEED_UNITS -> {
                if (!keys.hasNext()) {
                    claims.add(SEED_PARETO);
                    phase = Phase.PRICE;
                } else {
                    K key = keys.next();
                    if (plan.seeds().get(key) > order.required().getOrDefault(key, 0L)
                            && !bounds.needsSeed(protectedKeys, plan.seeds(), key, null)) phase = Phase.PRICE;
                }
            }
            case PRICE -> {
                if (plan != null && plan.feasible() || claims.contains(REFILL_PARETO)) return true;
                if (!triedDirect) {
                    triedDirect = true;
                    if (units == null) units = bounds.new Units();
                    price = units.direct(bill);
                    if (price.present()) {
                        direct = true;
                        phase = Phase.CHECK;
                        break;
                    }
                }
                if (!propagated && entries.size() > 1) {
                    propagated = true;
                    price = units.propagate(bill);
                    if (price.present() && !checked.contains(price)) {
                        direct = true;
                        phase = Phase.CHECK;
                        break;
                    }
                }
                // Before any physical receipt run only the incidence passes.
                // An LP must not take over the stock frontier's opportunity.
                if (plan == null) return true;
                if (separation == null) {
                    if (!reserve(1536L * references)) return true;
                    separation = new CapturedPriceSearch<>(rules, order, bill, !claims.contains(ORIGINAL_INFEASIBLE), budget, bounds.activation());
                }
                if (!separation.step()) break;
                price = separation.price();
                separation.close();
                separation = null;
                if (!price.present()) return true;
                phase = Phase.CHECK;
            }
            case CHECK -> {
                if (at < rules.size()) {
                    if (!bounds.admits(price, rules.get(at++))) return declinePrice();
                    break;
                }
                var gap = units.gap(price);
                if (gap.signum() <= 0) return declinePrice();
                excess = units.excess(price, gap, bill);
                if (!bill.isEmpty() && excess.signum() < 0) throw new PlanChannel.Conflict();
                checked.add(price);
                claims.add(ORIGINAL_INFEASIBLE);
                keys = bill.keySet().iterator();
                phase = bill.isEmpty() ? Phase.DONE : claims.contains(REFILL_TYPES) ? Phase.UNITS : Phase.TYPES;
            }
            case DONE -> { return true; }
        }
        if (claims.size() != paid.claims().size()) {
            paid = new CapturedBounds.Facts<>(claims, checked).funded(bill);
            claims.addAll(paid.claims());
        }
        return phase == Phase.DONE;
    }

    private boolean declinePrice() {
        if (!direct) return true;
        direct = false;
        at = 0;
        price = CapturedBounds.Price.empty();
        phase = Phase.PRICE;
        return false;
    }

    // A lower bound over the whole catalogue cannot justify omitting a
    // returned input from the chosen word. Its initial amount upper-bounds
    // the prefix need. Decline the seed claim if that test is inconclusive.
    private boolean returnsCovered() {
        for (var recipe : plan.recipes().values()) for (K key : recipe.outputs().keySet()) {
            budget.check();
            if (!order.external().contains(key) && plan.initialExact().getOrDefault(key, BigInteger.ZERO)
                    .compareTo(BigInteger.valueOf(plan.seeds().getOrDefault(key, 0L))) > 0) return false;
        }
        return true;
    }

    @Override
    public void close() {
        if (separation != null) separation.close();
        separation = null;
        budget.release(memory);
        memory = 0;
    }
}
