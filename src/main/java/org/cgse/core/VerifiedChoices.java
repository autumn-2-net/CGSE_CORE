// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/**
 * Cursor over a primary and its flat alternatives. A rejection consumes just
 * that word. The first verified delivery supersedes conditional previews.
 * Readers can retain each immutable prefix across a yield or interruption.
 */
final class VerifiedChoices<K> {
    final GraphPlan<K> source;
    private final PlanningBudget budget;
    private final PlanChannel<K> channel;
    private final GraphPlan<K> prior;
    private final boolean ranked;
    private GraphPlan<K> current, checked, combined;
    private int index;

    VerifiedChoices(GraphPlan<K> source, PlanningBudget budget, PlanChannel<K> channel, GraphPlan<K> prior) {
        this(source, budget, channel, prior, false);
    }

    VerifiedChoices(GraphPlan<K> source, PlanningBudget budget, PlanChannel<K> channel, GraphPlan<K> prior,
                    boolean ranked) {
        this.ranked = ranked;
        this.source = current = source;
        this.budget = budget;
        this.channel = channel;
        this.prior = prior;
    }

    GraphPlan<K> current() { return current; }
    GraphPlan<K> result() { return checked; }
    GraphPlan<K> combined() { return combined; }
    boolean primary() { return index == 0; }

    boolean advance(GraphPlan<K> verified) {
        if (PlanRetention.usable(verified)) {
            var word = RefillFrontier.flat(verified);
            if (checked == null || word.status().executable() && !checked.status().executable()) {
                checked = source.alternativesLimited() ? word.withLimitedAlternatives() : word;
                budget.inherit(checked, verified);
                publish(true);
            } else if (word.status().executable() == checked.status().executable()) {
                var previous = checked;
                var options = ReceiptOptions.copy(previous.alternatives()).append(word);
                checked = source.alternativesCompared() ? previous.comparedAlternatives(options)
                        : previous.withAlternatives(options);
                budget.inherit(checked, previous);
                publish(false);
            }
        }
        current = index < source.alternatives().size() ? source.alternatives().get(index++) : null;
        return current == null;
    }

    private void publish(boolean primary) {
        if (channel == null) return;
        if (prior != null && !checked.status().executable()) {
            // Keep a settled choice until the owner compares the full bills.
            // The early estimate can rank two provisional prefixes, but a
            // narrower invoice alone cannot supersede a priced incumbent.
            combined = ranked ? RefillPublication.combine(prior, checked, budget)
                    : RefillPublication.interrupted(prior, checked, budget);
            channel.selectArchive(combined, false);
        } else if (primary) {
            combined = null;
            channel.witness(checked, false);
        } else channel.selectArchive(checked, false);
    }
}
