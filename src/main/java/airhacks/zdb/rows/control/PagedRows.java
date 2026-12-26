package airhacks.zdb.rows.control;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.NavigableMap;
import java.util.TreeMap;
import airhacks.zdb.rows.entity.Row;

/// On-heap row pages. A snapshot owns immutable pages; a single writer owns an editor.
/// An editor copies a snapshot page at most once and must not be used after it is frozen.
/// Slots are supplied by the table's allocator and are never reused while their identities are live.
public final class PagedRows {

    public static final int PAGE_SIZE = 256;
    static final int PAGE_BITS = 8;
    static final int BRANCH_BITS = 5;
    static final int BRANCH_SIZE = 1 << BRANCH_BITS;
    static final int LEVELS = 11;
    static final long PAGE_MASK = PAGE_SIZE - 1;
    static final long BRANCH_MASK = BRANCH_SIZE - 1;

    private PagedRows() {
    }

    /// Counts work owned by one editor; directory copies occur only when freezing it.
    public static final class Accounting {
        long createdPages;
        long copiedPages;
        long copiedRowReferences;
        long copiedDirectoryNodes;

        public long createdPages() {
            return this.createdPages;
        }

        public long copiedPages() {
            return this.copiedPages;
        }

        public long copiedRowReferences() {
            return this.copiedRowReferences;
        }

        public long copiedDirectoryNodes() {
            return this.copiedDirectoryNodes;
        }
    }

    static final class Node {
        final Object[] children;

        Node(Object[] children) {
            this.children = children;
        }
    }

    /// A snapshot and its pages are safe to share with readers after publication.
    public static final class Snapshot implements RowStorage.View {
        final Node root;
        final long limit;
        final int size;

        Snapshot(Node root, long limit, int size) {
            this.root = root;
            this.limit = limit;
            this.size = size;
        }

        public static Snapshot empty() {
            return new Snapshot(null, 0, 0);
        }

        public int size() {
            return this.size;
        }

        public long limit() {
            return this.limit;
        }

        public Row get(long slot) {
            if (slot < 0 || slot >= this.limit) {
                return null;
            }
            var page = page(this.root, slot >>> PAGE_BITS);
            return page == null ? null : page[(int) (slot & PAGE_MASK)];
        }

        public Iterable<RowStorage.Entry> entries() {
            return () -> iterator(this.limit, index -> nextPage(this.root, LEVELS - 1, 0, index));
        }

        public Editor edit() {
            return new Editor(this);
        }
    }

    /// Editors are confined to one writer and cannot mutate their base snapshot.
    public static final class Editor implements RowStorage.Writable {
        final Snapshot base;
        final NavigableMap<Long, Row[]> pages = new TreeMap<>();
        final Accounting accounting = new Accounting();
        long limit;
        int size;
        boolean frozen;

        Editor(Snapshot base) {
            this.base = base;
            this.limit = base.limit;
            this.size = base.size;
        }

        public int size() {
            return this.size;
        }

        public long limit() {
            return this.limit;
        }

        public Accounting accounting() {
            return this.accounting;
        }

        Row[] page(long index) {
            var changed = this.pages.get(index);
            return changed != null ? changed : PagedRows.page(this.base.root, index);
        }

        public Row get(long slot) {
            if (slot < 0 || slot >= this.limit) {
                return null;
            }
            var page = page(slot >>> PAGE_BITS);
            return page == null ? null : page[(int) (slot & PAGE_MASK)];
        }

        /// Replaces a slot, or clears it when row is null; returns its preceding value.
        public Row set(long slot, Row row) {
            if (this.frozen) {
                throw new IllegalStateException("editor already frozen");
            }
            if (slot < 0 || slot == Long.MAX_VALUE) {
                throw new IllegalArgumentException("invalid row slot");
            }
            var index = slot >>> PAGE_BITS;
            var previous = get(slot);
            if (previous == null && row == null) {
                return null;
            }
            if (previous == null && this.size == Integer.MAX_VALUE) {
                throw new IllegalStateException("table row count exhausted");
            }
            var writable = this.pages.get(index);
            if (writable == null) {
                var existing = PagedRows.page(this.base.root, index);
                if (existing == null) {
                    writable = new Row[PAGE_SIZE];
                    this.accounting.createdPages++;
                } else {
                    writable = existing.clone();
                    this.accounting.copiedPages++;
                    this.accounting.copiedRowReferences += PAGE_SIZE;
                }
                this.pages.put(index, writable);
            }
            writable[(int) (slot & PAGE_MASK)] = row;
            if (previous == null) {
                this.size++;
            } else if (row == null) {
                this.size--;
            }
            this.limit = Math.max(this.limit, slot + 1);
            return previous;
        }

        /// Undo may make an edited page identical to its immutable base again.
        void restore(long slot, Row row) {
            set(slot, row);
            var index = slot >>> PAGE_BITS;
            var edited = this.pages.get(index);
            if (edited == null) {
                return;
            }
            var original = PagedRows.page(this.base.root, index);
            for (var offset = 0; offset < PAGE_SIZE; offset++) {
                if (edited[offset] != (original == null ? null : original[offset])) {
                    return;
                }
            }
            this.pages.remove(index);
        }

        public Iterable<RowStorage.Entry> entries() {
            return () -> iterator(this.limit, this::nextPage);
        }

        Page nextPage(long first) {
            var original = PagedRows.nextPage(this.base.root, LEVELS - 1, 0, first);
            var changed = this.pages.ceilingEntry(first);
            if (changed != null && (original == null || changed.getKey() <= original.index())) {
                return new Page(changed.getKey(), changed.getValue());
            }
            return original;
        }

        /// Publishes the edited pages into a persistent directory and invalidates this editor.
        public Snapshot freeze() {
            if (this.frozen) {
                throw new IllegalStateException("editor already frozen");
            }
            var root = this.base.root;
            for (var entry : this.pages.entrySet()) {
                var page = entry.getValue();
                var empty = true;
                for (var row : page) {
                    if (row != null) {
                        empty = false;
                        break;
                    }
                }
                root = withPage(root, LEVELS - 1, entry.getKey(), empty ? null : page, this.accounting);
            }
            this.frozen = true;
            return new Snapshot(root, this.limit, this.size);
        }
    }

    record Page(long index, Row[] rows) {
    }

    interface PageLookup {
        Page next(long index);
    }

    static Iterator<RowStorage.Entry> iterator(long limit, PageLookup lookup) {
        return new Iterator<>() {
            long firstPage;
            Page currentPage;
            int offset = PAGE_SIZE;
            RowStorage.Entry next;

            @Override
            public boolean hasNext() {
                while (this.next == null) {
                    if (this.offset == PAGE_SIZE) {
                        this.currentPage = lookup.next(this.firstPage);
                        if (this.currentPage == null) {
                            return false;
                        }
                        this.firstPage = this.currentPage.index() + 1;
                        this.offset = 0;
                    }
                    var slot = (this.currentPage.index() << PAGE_BITS) + this.offset;
                    if (slot >= limit) {
                        return false;
                    }
                    var row = this.currentPage.rows()[this.offset++];
                    if (row != null) {
                        this.next = new RowStorage.Entry(slot, row);
                    }
                }
                return this.next != null;
            }

            @Override
            public RowStorage.Entry next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                var result = this.next;
                this.next = null;
                return result;
            }
        };
    }

    static Row[] page(Node root, long index) {
        var node = root;
        for (var level = LEVELS - 1; level > 0; level--) {
            if (node == null) {
                return null;
            }
            node = (Node) node.children[(int) ((index >>> (level * BRANCH_BITS)) & BRANCH_MASK)];
        }
        return node == null ? null : (Row[]) node.children[(int) (index & BRANCH_MASK)];
    }

    static Page nextPage(Node node, int level, long prefix, long first) {
        if (node == null) {
            return null;
        }
        var shift = level * BRANCH_BITS;
        var firstChild = (int) ((first >>> shift) & BRANCH_MASK);
        for (var index = firstChild; index < BRANCH_SIZE; index++) {
            var child = node.children[index];
            if (child == null) {
                continue;
            }
            var childPrefix = prefix | ((long) index << shift);
            if (level == 0) {
                return new Page(childPrefix, (Row[]) child);
            }
            var found = nextPage((Node) child, level - 1, childPrefix,
                    index == firstChild ? first : childPrefix);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    static Node withPage(Node node, int level, long index, Row[] page, Accounting accounting) {
        var children = node == null ? new Object[BRANCH_SIZE] : node.children.clone();
        accounting.copiedDirectoryNodes++;
        var position = (int) ((index >>> (level * BRANCH_BITS)) & BRANCH_MASK);
        children[position] = level == 0 ? page : withPage((Node) children[position], level - 1, index, page, accounting);
        for (var child : children) {
            if (child != null) {
                return new Node(children);
            }
        }
        return null;
    }
}
