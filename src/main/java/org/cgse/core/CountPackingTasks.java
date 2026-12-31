// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import org.cgse.core.CountPackingPopulation.Member;
import org.cgse.core.TaskGroup.Cursor;
import org.cgse.core.TaskGroup.Topic;

import static org.cgse.core.TaskState.*;

/** Input graph in the coordinates of one packing view. All publications
 * here are hints. Only accepted integer witnesses leave the view. */
final class CountPackingTasks implements AutoCloseable {
    private record Center(long[] bits, long[] slack, double loss) {}
    private record Completion(double[] prices, int width, int seats) {}

    private final TaskGroup group;
    private final CountPackingPopulation pool;
    private final CountPackingStructure model;
    private final PlanningBudget budget;
    private final CountPackingVolume.Prior prior;
    final Topic<Member[]> parents;
    final Topic<Long> epochs;
    private final Topic<CountPackingLayout> layouts;
    private final Topic<CountPackingWalk> ranked;
    private final Topic<Center> centers;
    private final Topic<Completion> completion;

    CountPackingTasks(CountPackingPopulation pool, CountPackingVolume.Prior prior) {
        this.pool = pool;
        this.prior = prior;
        model = pool.structure;
        budget = pool.budget;
        group = new TaskGroup(budget, model);
        parents = group.latest();
        epochs = group.latest();
        layouts = group.latest();
        ranked = group.handoff();
        centers = group.topic();
        completion = group.topic();
        group.add("count_packing_genetic", pool::evolve).writes(parents, epochs);
        if (prior == null) return; // Boolean consumers require a detached LP point.
        group.add("count_packing_ordered", new Sampler(false));
        group.add("count_packing_sample", new Sampler(true)).watches(epochs);
        group.add("count_packing_layout", new Layout()).reads(parents).writes(layouts);
        group.add("count_packing_walk", new Walk(false)).reads(layouts).writes(centers, ranked);
        group.add("count_packing_metric", new Walk(true)).reads(layouts).writes(centers);
        group.add("count_packing_ranked", new Ranked()).reads(ranked);
        group.add("count_packing_pairs", new Pairs()).reads(layouts, centers);
        group.add("count_packing_diagram", new Diagram()).reads(parents).writes(completion);
        group.add("count_packing_section", new Section()).reads(completion);
        group.add("count_packing_consensus", new Consensus()).joins(layouts, completion);
    }

    TaskState step(long choices) { return group.stepFocused(choices); }
    @Override public void close() { group.close(); }

    private final class Sampler implements TaskGroup.Task {
        private final boolean shuffle;
        private long epoch;
        private boolean rotate;
        private CountPackingVolume sample;

        Sampler(boolean shuffle) { this.shuffle = shuffle; }

        @Override public TaskState step(Cursor cursor) {
            if (sample == null) {
                sample = CountPackingVolume.create(model, prior, budget, shuffle ? (epoch++ << 1) | 1 : 0);
                if (sample == null) return FINISHED;
            }
            if (shuffle && cursor.poll(epochs) != null) {
                rotate = true;
                cursor.drop(epochs);
            }
            boolean done = sample.advance();
            if (sample.result() != null) {
                pool.accepted(cursor, sample.result());
                return FINISHED;
            }
            if (!rotate) return done ? FINISHED : RUNNABLE;
            if (!done && !sample.canRotate()) return RUNNABLE;
            close();
            sample = null;
            rotate = false;
            return YIELDED;
        }

        @Override public void close() { if (sample != null) sample.close(); }
    }

    private final class Layout implements TaskGroup.Task {
        private CountPackingLayout next;

        @Override public TaskState step(Cursor cursor) {
            if (!cursor.requested(layouts)) return FINISHED;
            if (next == null) {
                var input = cursor.poll(parents);
                if (input == null) return WAITING;
                next = CountPackingLayout.create(input.value(), pool.load, pool.value, model.target,
                        pool.order, pool.byLoss, prior, budget,
                        bytes -> cursor.retry(parents, bytes + cursor.envelope(layouts)));
                if (next == null) {
                    cursor.drop(parents);
                    return WAITING;
                }
            }
            if (!next.advance()) return RUNNABLE;
            if (!cursor.derive(parents, layouts, () -> next, CountPackingLayout::close)) {
                long bytes = next.bytes() + cursor.envelope(layouts);
                next.close();
                next = null;
                return cursor.retry(parents, bytes);
            }
            next = null;
            cursor.drop(parents);
            return WAITING;
        }

        @Override public void close() { if (next != null) next.close(); }
    }

    private final class Walk implements TaskGroup.Task, CountPackingWalk.Record {
        private final boolean metric;
        private CountPackingWalk walk;
        private Cursor output;

        Walk(boolean metric) { this.metric = metric; }

        @Override public TaskState step(Cursor cursor) {
            if (walk == null) {
                var input = cursor.poll(layouts);
                if (input == null) return WAITING;
                walk = CountPackingWalk.create(input.value());
                if (walk == null || metric && !walk.prepareMetric()) return retire(cursor);
                output = cursor;
            }
            if (!walk.advance(this)) {
                if (walk.atSplit()) cursor.derive(layouts, ranked, walk::branch, CountPackingWalk::close);
                return RUNNABLE;
            }
            if (walk.supply(pool.endpoint)) {
                pool.deliver(cursor, pool.endpoint);
                return FINISHED;
            }
            return retire(cursor);
        }

        private TaskState retire(Cursor cursor) {
            close();
            walk = null;
            cursor.drop(layouts);
            return WAITING;
        }

        @Override public void accept(long[] bits, long[] slack, double loss) {
            output.offer(centers, 80L + 8L * (bits.length + slack.length), () -> {
                budget.wordOperations(0, bits.length + slack.length);
                return new Center(bits.clone(), slack.clone(), loss);
            });
        }

        @Override public void close() { if (walk != null) walk.close(); }
    }

    private final class Ranked implements TaskGroup.Task {
        private CountPackingWalk walk;

        @Override public TaskState step(Cursor cursor) {
            if (walk == null) {
                var input = cursor.poll(ranked);
                if (input == null) return WAITING;
                walk = input.value();
            }
            if (!walk.advance()) return RUNNABLE;
            if (walk.supply(pool.endpoint)) pool.deliver(cursor, pool.endpoint);
            // The handoff holds a unique cursor and its input layout.
            walk = null;
            cursor.drop(ranked);
            return pool.counts() != null ? FINISHED : WAITING;
        }
    }

    private final class Pairs implements TaskGroup.Task {
        private CountPackingPairs pairs;

        private void seed(CountPackingLayout layout) {
            close();
            pairs = CountPackingPairs.create(budget, pool.load, pool.value, model.target,
                    layout.rank, layout.scale, layout.radius, pool.words);
            if (pairs == null) return;
            var parent = layout.parents[0];
            long[] slack = Arrays.copyOf(parent.free, layout.d);
            slack[pool.m] = parent.gain - model.target;
            double loss = -slack[pool.m] * layout.scale[pool.m] * layout.rate[pool.m];
            budget.wordOperations(3, pool.m);
            observe(parent.bits, slack, loss);
        }

        private void observe(long[] bits, long[] slack, double loss) {
            budget.wordOperations(2 * bits.length, bits.length);
            pairs.observe(bits, slack, loss, Arrays.hashCode(bits));
        }

        @Override public TaskState step(Cursor cursor) {
            if (pairs == null || !pairs.ready()) {
                var input = cursor.poll(layouts);
                if (input != null) {
                    seed(input.value());
                    if (pairs == null) {
                        long bytes = CountPackingPairs.storage(input.value(), pool.words);
                        if (bytes > 0) return cursor.retry(layouts, bytes);
                    }
                    cursor.drop(layouts);
                }
            }
            var update = cursor.poll(centers);
            if (update != null) {
                var center = update.value();
                if (pairs != null) observe(center.bits(), center.slack(), center.loss());
                cursor.drop(centers);
            }
            if (pairs == null || !pairs.ready()) return WAITING;
            long bytes = pairs.prepareIndex();
            if (bytes != 0) return cursor.awaitSpace(bytes);
            if (!pairs.step()) return pairs.ready() ? RUNNABLE : WAITING;
            if (pairs.supply(pool.endpoint.bits, pool.endpoint.free) >= 0) pool.deliver(cursor, pool.endpoint);
            return FINISHED;
        }

        @Override public void close() { if (pairs != null) pairs.close(); }
    }

    private final class Diagram implements TaskGroup.Task {
        private CountPackingDiagram diagram;
        private Member[] current;

        @Override public TaskState step(Cursor cursor) {
            if (diagram == null) {
                var input = cursor.poll(parents);
                if (input == null) return WAITING;
                current = input.value();
                diagram = CountPackingDiagram.create(model.matrix, model.rhs, model.profit, model.target,
                        prior.point, prior.price, prior.cost, prior.rank, budget);
                if (diagram == null) return FINISHED;
                diagram.observe(current[0].bits);
            }
            if (!diagram.advance()) return RUNNABLE;
            if (diagram.rejected()) {
                var z = diagram.completionPrices();
                cursor.offer(completion, 56L + 8L * z.length, () -> {
                    budget.wordOperations(0, z.length);
                    return new Completion(z.clone(), diagram.completionWidth(), diagram.suggestedCount());
                });
                var newer = cursor.poll(parents);
                if (newer != null) current = newer.value();
                if (reopen()) return YIELDED;
            }
            pool.deliver(cursor, diagram.result());
            return FINISHED;
        }

        private boolean reopen() {
            int terms = pool.words * (current.length - 1);
            long bytes = 24L + 8L * pool.words;
            if (terms <= 0 || !budget.tryReserveSpare(bytes)) return false;
            try {
                var changed = new long[pool.words];
                for (int i = 1; i < current.length; i++)
                    for (int w = 0; w < pool.words; w++) changed[w] |= current[0].bits[w] ^ current[i].bits[w];
                budget.wordOperations(2 * terms, 4 * terms);
                return diagram.reopen(changed, pool.order);
            } finally {
                budget.release(bytes);
            }
        }

        @Override public void close() { if (diagram != null) diagram.close(); }
    }

    private final class Consensus implements TaskGroup.Task {
        private CountPackingConsensus search;
        private CountPackingLayout layout;
        private Completion finish;

        @Override public TaskState step(Cursor cursor) {
            if (search == null) {
                var votes = cursor.poll(layouts);
                if (votes != null) layout = votes.value();
                var priced = cursor.poll(completion);
                if (priced != null) finish = priced.value();
                if (layout == null || finish == null || layout.size < 2) return WAITING;
                search = CountPackingConsensus.create(model.matrix, model.rhs, model.profit, model.target,
                        finish.prices(), finish.width(), layout.size, layout.incidence, budget);
                cursor.drop(layouts);
                cursor.drop(completion);
                layout = null;
                finish = null;
                if (search == null) return WAITING;
            }
            if (!search.advance()) return RUNNABLE;
            pool.deliver(cursor, search.result());
            return FINISHED;
        }

        @Override public void close() { if (search != null) search.close(); }
    }

    private final class Section implements TaskGroup.Task {
        private CountPackingSection search;

        @Override public TaskState step(Cursor cursor) {
            if (search == null) {
                var priced = cursor.poll(completion);
                if (priced == null) return WAITING;
                var finish = priced.value();
                search = CountPackingSection.create(model.matrix, model.rhs, model.profit, model.target,
                        finish.seats(), finish.prices(), budget);
                cursor.drop(completion);
                if (search == null) return WAITING;
            }
            if (!search.advance()) return RUNNABLE;
            pool.deliver(cursor, search.result());
            return FINISHED;
        }

        @Override public void close() { if (search != null) search.close(); }
    }
}
