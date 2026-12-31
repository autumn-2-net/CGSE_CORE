// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import org.cgse.core.JitIncidence.Port;

/** Union the two-way dependencies, then peel ready writers. A remaining
 * blocked input ties its entire region to the original word. */
final class JitTopology {
    private final JitIncidence<?> graph;
    private final int[] incoming;
    final int[] order;
    final boolean[] coupled;
    private int row, link, user, pos, tested, viewed;
    private Port release;
    int ordered, stages;
    private boolean unique = true;

    JitTopology(JitIncidence<?> graph) {
        this.graph = graph;
        int size = graph.links.length;
        incoming = new int[size];
        order = new int[size];
        coupled = new boolean[size];
    }

    boolean singlePath() { return unique && ordered == order.length; }

    boolean step() {
        if (row < order.length) join();
        else if (pos < ordered) peel();
        else if (tested < order.length && ordered < order.length) {
            int i = tested++;
            if (incoming[i] != 0) coupled[graph.regions.find(i)] = true;
        } else if (ordered == order.length) {
            stages = ordered;
            return true;
        } else if (viewed < ordered) {
            if (!coupled[graph.regions.find(order[viewed++])]) stages++;
        } else return true;
        return false;
    }

    // One-way shared feeds and sinks need no barrier. Join all writers
    // before joining users so a restored word has the same region ties.
    private void join() {
        int split = graph.split[row];
        int end = graph.end[row];
        if (link == end) {
            if (incoming[row] == 0) order[ordered++] = row;
            row++;
            link = 0;
            return;
        }
        int k = link++;
        if (k < end - split) {
            var p = graph.links[row][split + k];
            if (p.sources > 1 && !p.conserved && p.users != 0) graph.regions.join(row, p.writer);
            return;
        }
        var p = graph.links[row][k - (end - split)];
        if (!p.conserved) {
            if (p.writers != 0) {
                incoming[row]++;
                graph.regions.join(row, p.writer);
            }
            if (p.reads) incoming[row]++;
        }
    }

    private void peel() {
        if (release != null) {
            int row = user == 0 ? release.first : release.other[user - 1];
            if (--incoming[row] == 0) order[ordered++] = row;
            if (++user == release.users) release = null;
            return;
        }
        int i = order[pos];
        if (link == 0 && pos + 1 < ordered) unique = false;
        int output = graph.split[i] + link;
        if (output == graph.end[i]) {
            pos++;
            link = 0;
            return;
        }
        link++;
        var p = graph.links[i][output];
        if (!p.conserved && --p.writers == 0 && p.users != 0) {
            release = p;
            user = 0;
        }
    }
}
