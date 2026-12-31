// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Positive ranking labels. Missing labels mean unknown and never prune a source. */
final class GraphSourceRanking<K> implements AutoCloseable {
    private final GraphCompiler<K> compiler;
    private final PlanningBudget budget;
    private final Map<K, Long> stock;
    private final Set<K> external;
    private final K target;
    private final boolean force, local, quantitative;

    private record Label(int depth, double cost, boolean growing) {}
    private Map<K, Label> labels = new HashMap<>();
    private long memory, scratch;

    // A local view visits the backward cone up to stock. A global view can
    // borrow the compiler's existing (full or consumers-only) adjacency.
    private Deque<K> frontier = new ArrayDeque<>();
    private Set<K> visited = new HashSet<>();
    private Set<String> seen = new HashSet<>();
    private List<GraphRecipe<K>> recipes;
    private Iterator<GraphRecipe<K>> discovering;
    private final Inputs<K> inputs = new Inputs<>();
    private GraphSourceIndex.Builder<K> building;
    private GraphConsumers<K> index;
    private int[] pending;
    private int head, tail;
    private int first;
    private int[] missing;
    private boolean indexed, repricing, done;

    private int row = -1, depth, cursor;
    private double price;
    private boolean pricing;
    private Iterator<Map.Entry<K, Long>> outputs;
    private int[] consumers;
    private K waking;

    private GraphSourceRanking(GraphCompiler<K> compiler, Map<K, Long> stock, Set<K> external, K target,
                               boolean force, PlanningBudget budget, boolean local, boolean quantitative) {
        this.compiler = compiler;
        this.stock = stock;
        this.external = external;
        this.target = target;
        this.force = force;
        this.budget = budget;
        this.local = local;
        this.quantitative = quantitative;
        if (local) {
            recipes = new ArrayList<>();
            frontier.add(target);
            visited.add(target);
        } else {
            recipes = compiler.catalog();
            index = compiler.consumers(budget);
        }
    }

    static <K> GraphSourceRanking<K> create(GraphCompiler<K> compiler, Map<K, Long> stock,
                                            Set<K> external, K target, boolean force, PlanningBudget budget) {
        return create(compiler, stock, external, target, force, budget, false, false);
    }

    static <K> GraphSourceRanking<K> createQuantitative(GraphCompiler<K> compiler, Map<K, Long> stock,
                                                        Set<K> external, K target, boolean force, PlanningBudget budget) {
        return create(compiler, stock, external, target, force, budget, false, true);
    }

    static <K> GraphSourceRanking<K> createLocal(GraphCompiler<K> compiler, Map<K, Long> stock,
                                                 Set<K> external, K target, boolean force, PlanningBudget budget) {
        return create(compiler, stock, external, target, force, budget, true, false);
    }

    private static <K> GraphSourceRanking<K> create(GraphCompiler<K> compiler, Map<K, Long> stock,
                                                    Set<K> external, K target, boolean force, PlanningBudget budget,
                                                    boolean local, boolean quantitative) {
        var result = new GraphSourceRanking<>(compiler, stock, external, target, force, budget, local, quantitative);
        if (!budget.tryReserve(1024)) return null;
        result.memory = 1024;
        return result;
    }

    /** Each owner visits the shared cursor serially. All state needed on a
     * later worker belongs to the cursor, including incomplete adjacency. */
    boolean step() {
        if (done) return true;
        if (row >= 0) return visitRow();
        if (inputs.hasNext()) return discoverInputs();
        budget.checkpoint();
        if (!indexed) {
            if (discovering != null || !frontier.isEmpty()) return discover();
            if (index == null) {
                if (building == null) building = new GraphSourceIndex.Builder<>(recipes, budget);
                if (!building.step()) return false;
                var built = building.result();
                building.close();
                building = null;
                if (built == null) return finish();
                if (local) {
                    if (!temporary(built.bytes)) return finish();
                    index = built;
                } else {
                    budget.cacheScan();
                    index = compiler.rememberSourceIndex(built);
                }
            }
            indexed = true;
        }
        // Count initially unfunded input incidences before propagating.
        // A material can wake a consumer only once. In particular, a
        // self-amplifier cannot schedule another visit just by lowering
        // its own estimated unit price.
        if (missing == null) {
            // A recipe enters the worklist only on its unique transition
            // to zero missing inputs, including initially funded recipes.
            if (!temporary(512L + 8L * recipes.size())) return finish();
            missing = new int[recipes.size()];
            pending = new int[recipes.size()];
        }
        if (first < recipes.size()) {
            int id = first++;
            if (!repricing || missing[id] == 0) return beginRow(id, repricing);
            scan();
            return false;
        }
        if (head < tail) return beginRow(pending[head++], true);
        if (repricing) return finish();

        // Once every reachable supplier is known, price its alternatives
        // against that same closure. Prices order trials only.
        repricing = true;
        first = 0;
        return false;
    }

    private boolean discover() {
        budget.check();
        if (discovering == null || !discovering.hasNext()) {
            discovering = null;
            if (!frontier.isEmpty()) {
                var key = frontier.removeFirst();
                if (!seeded(key) || force && target.equals(key)) discovering = compiler.producers(key).iterator();
            }
            return false;
        }
        var source = discovering.next();
        if (seen.contains(source.id())) return false;
        if (!temporary(128)) return finish();
        seen.add(source.id());
        recipes.add(source);
        inputs.start(source);
        if (inputs.hasNext() && budget.yieldRequested()) return false;
        return discoverInputs();
    }

    private boolean discoverInputs() {
        boolean resumed = inputs.key != null;
        while (inputs.hasNext()) {
            budget.check();
            inputs.next();
            K input = inputs.key;
            if (!visited.contains(input) && !seeded(input)) {
                if (!temporary(128)) return finish();
                visited.add(input);
                frontier.addLast(input);
            }
            if (inputs.pause(budget, resumed)) return false;
            resumed = false;
        }
        inputs.reset();
        return false;
    }

    private boolean beginRow(int id, boolean pricing) {
        scan();
        row = id;
        this.pricing = pricing;
        depth = 0;
        price = 0;
        var recipe = recipes.get(id);
        inputs.start(recipe);
        if (pricing && recipe.executionOutputs().size() > 1)
            outputs = recipe.executionOutputs().entrySet().iterator();
        if (!pricing && !inputs.hasNext()) return endRow();
        if (budget.yieldRequested()) return false;
        return visitRow();
    }

    /** Count unfunded ports first. During propagation and repricing finish
     * the entire input fold before publishing the first output. A wake-up
     * list belongs to that output until its last consumer has been seen. */
    private boolean visitRow() {
        var recipe = recipes.get(row);
        // An independent visit may group one work unit of cheap scans.
        // A shorter scheduling turn can still yield at every port.
        int room = PlanningBudget.WORK_SCALE / PlanningBudget.Operation.SCAN.ticks;
        do {
            scan();
            if (inputs.hasNext()) {
                inputs.next();
                if (!pricing) {
                    if (!funded(inputs.key, inputs.amount, null)) missing[row]++;
                    if (!inputs.hasNext()) return endRow();
                } else {
                    var label = labels.get(inputs.key);
                    if (!funded(inputs.key, inputs.amount, label)) return endRow();
                    if (!seeded(inputs.key)) depth = Math.max(depth, label.depth());
                    price += inputs.amount * cost(inputs.key, label);
                }
            } else {
                if (consumers != null) {
                    wake();
                } else {
                    var output = outputs == null ? recipe.executionOutputs().entrySet().iterator().next() : outputs.next();
                    if (!publish(recipe, output.getKey(), output.getValue())) return finish();
                }
                if (consumers == null && (outputs == null || !outputs.hasNext())) return endRow();
            }
        } while (--room > 0 && !budget.yieldRequested());
        return false;
    }

    private boolean endRow() {
        if (!pricing && missing[row] == 0) pending[tail++] = row;
        inputs.reset();
        outputs = null;
        row = -1;
        return false;
    }

    private boolean publish(GraphRecipe<K> recipe, K key, long output) {
        if (external.contains(key)) return true;
        Label old = labels.get(key);
        int nextDepth = seeded(key) ? 0 : depth + 1;
        if (old != null) nextDepth = Math.min(nextDepth, old.depth());
        long consumed = recipe.inputs().getOrDefault(key, 0L) - recipe.configurationInputs().getOrDefault(key, 0L)
                + recipe.reusableInputs().getOrDefault(key, 0L);
        boolean growing = quantitative && (old != null && old.growing() || recipe.outputs().getOrDefault(key, 0L) > consumed);
        double previous = cost(key, old);
        double unit = price / output;
        boolean cheaper = unit < previous * (1 - 1e-9);
        if (!cheaper && (old != null ? old.depth() == nextDepth && growing == old.growing() : nextDepth == 0 && !growing))
            return true;
        if (old == null) {
            if (!budget.tryReserve(192)) return false;
            memory += 192;
        }
        labels.put(key, new Label(nextDepth, cheaper ? unit : previous, growing));
        if (repricing) return true;
        if (quantitative ? !growing || old != null && old.growing() : seeded(key) || old != null) return true;
        var next = index.consumers(key);
        if (next.length > 0) {
            waking = key;
            consumers = next;
            cursor = 0;
        }
        return true;
    }

    private void wake() {
        int next = consumers[cursor++];
        // Stock can satisfy a smaller port of the same key from the start.
        if ((!quantitative || !funded(waking, recipes.get(next).inputs().get(waking), null)) && --missing[next] == 0)
            pending[tail++] = next;
        if (cursor == consumers.length) {
            consumers = null;
            waking = null;
        }
    }

    private boolean seeded(K key) {
        return external.contains(key) || !(local && force && target.equals(key)) && stock.getOrDefault(key, 0L) > 0;
    }

    private boolean funded(K key, long amount, Label label) {
        if (external.contains(key)) return true;
        if (quantitative) return stock.getOrDefault(key, 0L) >= amount || label != null && label.growing();
        return seeded(key) || label != null;
    }

    private double cost(K key, Label label) {
        if (external.contains(key)) return 0;
        if (label != null) return label.cost();
        return seeded(key) ? 1.0 / stock.get(key) : Double.POSITIVE_INFINITY;
    }

    private void scan() {
        budget.operation(PlanningBudget.Operation.SCAN, 1);
    }

    private boolean temporary(long bytes) {
        if (!budget.tryReserve(bytes)) return false;
        scratch += bytes;
        return true;
    }

    private boolean finish() {
        done = true;
        if (building != null) building.close();
        building = null;
        missing = null;
        recipes = null;
        index = null;
        discovering = null;
        inputs.reset();
        outputs = null;
        consumers = null;
        waking = null;
        // Ranking labels may outlive the scan by many turns. Drop the
        // table storage as well as its entries before refunding scratch.
        frontier = null; seen = null; visited = null; pending = null;
        budget.release(scratch);
        scratch = 0;
        return true;
    }

    record Score(boolean productive, double cost, double depth) implements Comparable<Score> {
        @Override public int compareTo(Score other) {
            int viable = Boolean.compare(other.productive, productive);
            if (viable != 0) return viable;
            int price = Double.compare(cost, other.cost);
            return price != 0 ? price : Double.compare(depth, other.depth);
        }
    }

    /** A single slot is already aggregated. Only a multi-slot input may
     * need the recipe's merged row and its iterator across visits. */
    static final class Inputs<K> {
        private GraphRecipe.Slot<K> single;
        private Iterator<Map.Entry<K, Long>> many;
        K key;
        long amount;

        void start(GraphRecipe<K> recipe) {
            if (recipe.slots().size() == 1) single = recipe.slots().get(0);
            else if (!recipe.inputs().isEmpty()) many = recipe.inputs().entrySet().iterator();
        }

        boolean hasNext() { return single != null || many != null; }

        // A source visit pays one unit for selection and one for the
        // first input. On resumption both units are available for inputs.
        boolean pause(PlanningBudget budget, boolean resumed) {
            return hasNext() && (resumed ? budget.yieldRequested() : !budget.continueTurn());
        }

        void next() {
            if (single != null) {
                key = single.key();
                amount = single.amount();
                single = null;
            } else {
                var port = many.next();
                key = port.getKey();
                amount = port.getValue();
                if (!many.hasNext()) many = null;
            }
        }

        void reset() {
            single = null;
            many = null;
            key = null;
        }
    }

    /** One cursor per caller. A suspended score never owns a shared label table. */
    static final class Scoring<K> {
        private final Inputs<K> inputs = new Inputs<>();
        private K key;
        private GraphRecipe<K> recipe;
        private long gain, output, runs;
        private boolean byCost, batches;
        private double score, depth;

        boolean active() { return recipe != null; }

        void start(K key, GraphRecipe<K> recipe, boolean byCost, long needed, boolean batches) {
            if (active()) throw new IllegalStateException("Scoring already active");
            this.recipe = recipe;
            this.key = key;
            this.byCost = byCost;
            this.batches = batches;
            gain = recipe.executionOutputs().getOrDefault(key, 0L) - recipe.inputs().getOrDefault(key, 0L);
            output = Math.max(1, gain);
            runs = needed / output + (needed % output == 0 ? 0 : 1);
            score = depth = 0;
            inputs.start(recipe);
        }

        Score step(GraphSourceRanking<K> ranking) {
            if (!active() || !ranking.done || ranking.labels == null)
                throw new IllegalStateException("Inactive score or unavailable ranking");
            boolean resumed = inputs.key != null;
            while (inputs.hasNext()) {
                ranking.budget.check();
                inputs.next();
                K k = inputs.key;
                var label = ranking.labels.get(k);
                if (!ranking.funded(k, inputs.amount, label)) {
                    score = depth = Double.POSITIVE_INFINITY;
                    break;
                }
                int d = ranking.seeded(k) ? 0 : label.depth();
                depth += d;
                score += batches ? runs * (double) inputs.amount * ranking.cost(k, label) :
                        byCost ? inputs.amount * ranking.cost(k, label) : d;
                if (inputs.pause(ranking.budget, resumed)) return null;
                resumed = false;
            }
            if (!batches && byCost) score /= ranking.local ? recipe.outputs().getOrDefault(key, 1L) : output;
            var result = new Score(batches ? gain > 0 : ranking.local || gain > 0,
                    score, !batches && ranking.local ? 0 : depth);
            reset();
            return result;
        }

        void reset() {
            key = null;
            recipe = null;
            inputs.reset();
        }
    }

    Score score(K key, GraphRecipe<K> recipe, boolean byCost, long needed, boolean batches) {
        var scoring = new Scoring<K>();
        scoring.start(key, recipe, byCost, needed, batches);
        Score result;
        do { result = scoring.step(this); } while (result == null);
        return result;
    }

    long retainedBytes() { return memory + scratch; }

    @Override public void close() {
        if (!done) finish();
        labels = null;
        budget.release(memory);
        memory = 0;
    }
}
