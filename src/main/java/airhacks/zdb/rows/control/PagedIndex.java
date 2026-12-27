package airhacks.zdb.rows.control;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;

/// An immutable, on-heap B+ tree. Pages hold at most 32 entries or children,
/// keeping each copied page bounded; non-root pages hold at least 16.
/// Updates copy only their path and, when needed, one adjacent page. Iterators
/// follow the captured root using an ancestor stack rather than sibling links.
/// Keys must be immutable and distinct under the comparator. Duplicate logical
/// keys can use a stable row ID as a final key component.
public final class PagedIndex<K, V> {
    static final int CAPACITY = 32;
    static final int MINIMUM = CAPACITY / 2;

    private sealed interface Page<K, V> permits Leaf, Branch {
        K first();
        int size();
    }

    private record Leaf<K, V>(List<K> keys, List<V> values) implements Page<K, V> {
        Leaf {
            keys = List.copyOf(keys);
            values = List.copyOf(values);
        }

        public K first() { return keys.getFirst(); }
        public int size() { return keys.size(); }
    }

    private record Branch<K, V>(List<Page<K, V>> children, K first) implements Page<K, V> {
        Branch(List<Page<K, V>> children) {
            this(List.copyOf(children), children.getFirst().first());
        }

        public int size() { return children.size(); }
    }

    private record Split<K, V>(Page<K, V> left, Page<K, V> right) {}
    private record Frame<K, V>(Branch<K, V> branch, int child) {}

    private static final class Metrics {
        final LongAdder visits = new LongAdder();
        final LongAdder pages = new LongAdder();
        final LongAdder entries = new LongAdder();
    }

    public record Statistics(long pageVisits, long pagesCreated, long entriesCopied) {}

    private final Comparator<? super K> comparator;
    private final Page<K, V> root;
    private final int size;
    private final Metrics metrics;

    public PagedIndex(Comparator<? super K> comparator) {
        this(comparator, null, 0, new Metrics());
    }

    private PagedIndex(Comparator<? super K> comparator, Page<K, V> root, int size, Metrics metrics) {
        this.comparator = Objects.requireNonNull(comparator);
        this.root = root;
        this.size = size;
        this.metrics = metrics;
    }

    public int size() { return size; }

    public Statistics statistics() {
        return new Statistics(metrics.visits.sum(), metrics.pages.sum(), metrics.entries.sum());
    }

    private <P extends Page<K, V>> P created(P page) {
        metrics.pages.increment();
        metrics.entries.add(page.size());
        return page;
    }

    public V get(K key) {
        Objects.requireNonNull(key);
        var page = root;
        while (page instanceof Branch<K, V> branch) {
            metrics.visits.increment();
            page = branch.children().get(child(branch, key));
        }
        if (page == null) return null;
        metrics.visits.increment();
        var leaf = (Leaf<K, V>) page;
        var index = lowerBound(leaf.keys(), key);
        return index < leaf.size() && comparator.compare(leaf.keys().get(index), key) == 0
                ? leaf.values().get(index) : null;
    }

    public PagedIndex<K, V> put(K key, V value) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(value);
        var existed = get(key) != null;
        if (root == null) {
            return new PagedIndex<>(comparator, created(new Leaf<>(List.of(key), List.of(value))), 1, metrics);
        }
        var split = insert(root, key, value);
        var updated = split.right() == null ? split.left()
                : created(new Branch<>(List.of(split.left(), split.right())));
        return new PagedIndex<>(comparator, updated, existed ? size : size + 1, metrics);
    }

    public PagedIndex<K, V> remove(K key) {
        Objects.requireNonNull(key);
        if (get(key) == null) return this;
        var updated = delete(root, key);
        if (updated instanceof Branch<K, V> branch && branch.size() == 1) {
            updated = branch.children().getFirst();
        }
        if (updated instanceof Leaf<K, V> leaf && leaf.size() == 0) updated = null;
        return new PagedIndex<>(comparator, updated, size - 1, metrics);
    }

    private Split<K, V> insert(Page<K, V> page, K key, V value) {
        metrics.visits.increment();
        if (page instanceof Leaf<K, V> leaf) {
            var keys = new ArrayList<>(leaf.keys());
            var values = new ArrayList<>(leaf.values());
            var at = lowerBound(keys, key);
            if (at < keys.size() && comparator.compare(keys.get(at), key) == 0) {
                keys.set(at, key);
                values.set(at, value);
            } else {
                keys.add(at, key);
                values.add(at, value);
            }
            if (keys.size() <= CAPACITY) return new Split<>(created(new Leaf<>(keys, values)), null);
            var middle = keys.size() / 2;
            return new Split<>(created(new Leaf<>(keys.subList(0, middle), values.subList(0, middle))),
                    created(new Leaf<>(keys.subList(middle, keys.size()), values.subList(middle, values.size()))));
        }
        var branch = (Branch<K, V>) page;
        var at = child(branch, key);
        var children = new ArrayList<>(branch.children());
        var split = insert(children.get(at), key, value);
        children.set(at, split.left());
        if (split.right() != null) children.add(at + 1, split.right());
        if (children.size() <= CAPACITY) return new Split<>(created(new Branch<>(children)), null);
        var middle = children.size() / 2;
        return new Split<>(created(new Branch<>(children.subList(0, middle))),
                created(new Branch<>(children.subList(middle, children.size()))));
    }

    private Page<K, V> delete(Page<K, V> page, K key) {
        metrics.visits.increment();
        if (page instanceof Leaf<K, V> leaf) {
            var keys = new ArrayList<>(leaf.keys());
            var values = new ArrayList<>(leaf.values());
            var at = lowerBound(keys, key);
            keys.remove(at);
            values.remove(at);
            return created(new Leaf<>(keys, values));
        }
        var branch = (Branch<K, V>) page;
        var at = child(branch, key);
        var children = new ArrayList<>(branch.children());
        children.set(at, delete(children.get(at), key));
        if (children.get(at).size() < MINIMUM && children.size() > 1) {
            var left = at == 0 ? 0 : at - 1;
            var pair = rebalance(children.get(left), children.get(left + 1));
            children.set(left, pair.left());
            if (pair.right() == null) children.remove(left + 1);
            else children.set(left + 1, pair.right());
        }
        return created(new Branch<>(children));
    }

    private Split<K, V> rebalance(Page<K, V> left, Page<K, V> right) {
        var total = left.size() + right.size();
        var middle = total <= CAPACITY ? total : total / 2;
        if (left instanceof Leaf<K, V> first && right instanceof Leaf<K, V> second) {
            var keys = new ArrayList<>(first.keys());
            keys.addAll(second.keys());
            var values = new ArrayList<>(first.values());
            values.addAll(second.values());
            return new Split<>(created(new Leaf<>(keys.subList(0, middle), values.subList(0, middle))),
                    middle == total ? null : created(new Leaf<>(keys.subList(middle, total), values.subList(middle, total))));
        }
        var children = new ArrayList<>(((Branch<K, V>) left).children());
        children.addAll(((Branch<K, V>) right).children());
        return new Split<>(created(new Branch<>(children.subList(0, middle))),
                middle == total ? null : created(new Branch<>(children.subList(middle, total))));
    }

    private int lowerBound(List<K> keys, K key) {
        var low = 0;
        var high = keys.size();
        while (low < high) {
            var middle = (low + high) >>> 1;
            if (comparator.compare(keys.get(middle), key) < 0) low = middle + 1;
            else high = middle;
        }
        return low;
    }

    private int child(Branch<K, V> branch, K key) {
        var low = 1;
        var high = branch.size();
        while (low < high) {
            var middle = (low + high) >>> 1;
            if (comparator.compare(branch.children().get(middle).first(), key) <= 0) low = middle + 1;
            else high = middle;
        }
        return low - 1;
    }

    /// Iterates a captured root in order, starting at the first key not less than start.
    /// A null start means the beginning; keys themselves must be non-null.
    public Iterator<Map.Entry<K, V>> iteratorFrom(K start) {
        return new Iterator<>() {
            final ArrayDeque<Frame<K, V>> path = new ArrayDeque<>();
            Leaf<K, V> leaf;
            int position;
            {
                var page = root;
                while (page instanceof Branch<K, V> branch) {
                    metrics.visits.increment();
                    var at = start == null ? 0 : child(branch, start);
                    path.push(new Frame<>(branch, at));
                    page = branch.children().get(at);
                }
                leaf = (Leaf<K, V>) page;
                if (leaf != null) metrics.visits.increment();
                position = leaf == null || start == null ? 0 : lowerBound(leaf.keys(), start);
                advance();
            }

            private void advance() {
                while (leaf != null && position >= leaf.size()) {
                    Page<K, V> next = null;
                    while (!path.isEmpty()) {
                        var frame = path.pop();
                        var index = frame.child() + 1;
                        if (index < frame.branch().size()) {
                            path.push(new Frame<>(frame.branch(), index));
                            next = frame.branch().children().get(index);
                            metrics.visits.increment();
                            break;
                        }
                    }
                    while (next instanceof Branch<K, V> branch) {
                        path.push(new Frame<>(branch, 0));
                        next = branch.children().getFirst();
                        metrics.visits.increment();
                    }
                    leaf = (Leaf<K, V>) next;
                    position = 0;
                }
            }

            public boolean hasNext() { return leaf != null; }

            public Map.Entry<K, V> next() {
                if (!hasNext()) throw new NoSuchElementException();
                var entry = Map.entry(leaf.keys().get(position), leaf.values().get(position));
                position++;
                advance();
                return entry;
            }
        };
    }
}
