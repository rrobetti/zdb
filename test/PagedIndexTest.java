import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import airhacks.zdb.rows.control.PagedIndex;

void main() {
    var tree = new PagedIndex<Integer, Integer>(Comparator.naturalOrder());
    var expected = new TreeMap<Integer, Integer>();
    verify(tree, expected);
    for (var key = 0; key < 10_000; key++) {
        tree = tree.put(key, key);
        expected.put(key, key);
    }
    verify(tree, expected);
    var original = tree;
    var changed = tree.put(4_999, -1);
    equal("replacement", -1, changed.get(4_999));
    equal("original after replacement", 4_999, original.get(4_999));
    equal("replacement size", 10_000, changed.size());
    var captured = tree.iteratorFrom(4_999);
    for (var key = 9_999; key >= 0; key--) {
        tree = tree.remove(key);
        expected.remove(key);
        if (key % 1_000 == 0) verify(tree, expected);
    }
    if (tree.size() != 0 || tree.iteratorFrom(null).hasNext()) throw new AssertionError("tree not empty");
    for (var key = 4_999; key < 10_000; key++) {
        if (!captured.hasNext() || captured.next().getKey() != key) throw new AssertionError("snapshot changed");
    }
    if (captured.hasNext() || original.size() != 10_000) throw new AssertionError("snapshot size changed");

    for (var key = 9_999; key >= 0; key--) {
        tree = tree.put(key, key);
        expected.put(key, key);
    }
    verify(tree, expected);
    equal("seek beyond last", List.of(), entries(tree, 10_000));
    for (var key = 0; key < 10_000; key++) {
        tree = tree.remove(key);
        expected.remove(key);
    }
    verify(tree, expected);

    var random = new Random(0x5eed);
    for (var operation = 0; operation < 20_000; operation++) {
        var key = random.nextInt(5_000);
        if (random.nextBoolean()) {
            var value = random.nextInt();
            tree = tree.put(key, value);
            expected.put(key, value);
        } else {
            tree = tree.remove(key);
            expected.remove(key);
        }
        if (operation % 100 == 0) {
            verify(tree, expected);
            var start = random.nextInt(5_000);
            equal("seek", new ArrayList<>(expected.tailMap(start, true).entrySet()), entries(tree, start));
        }
    }
    verify(tree, expected);

    var duplicates = new PagedIndex<List<Integer>, Integer>((a, b) -> {
        var comparison = Integer.compare(a.get(0), b.get(0));
        return comparison != 0 ? comparison : Integer.compare(a.get(1), b.get(1));
    });
    for (var row = 0; row < 2_000; row++) duplicates = duplicates.put(List.of(7, row), row);
    var old = duplicates;
    for (var row = 0; row < 2_000; row += 2) duplicates = duplicates.remove(List.of(7, row));
    equal("duplicate rows", 1_000, duplicates.size());
    equal("old duplicate rows", 2_000, old.size());
    for (var row = 0; row < 2_000; row++) {
        equal("duplicate lookup", row % 2 == 0 ? null : row, duplicates.get(List.of(7, row)));
        equal("snapshot duplicate lookup", row, old.get(List.of(7, row)));
    }
}

void verify(PagedIndex<Integer, Integer> tree, TreeMap<Integer, Integer> expected) {
    equal("size", expected.size(), tree.size());
    equal("iteration", new ArrayList<>(expected.entrySet()), entries(tree, null));
    for (var entry : expected.entrySet()) equal("point lookup", entry.getValue(), tree.get(entry.getKey()));
    equal("missing key", null, tree.get(-1));
}

List<Map.Entry<Integer, Integer>> entries(PagedIndex<Integer, Integer> tree, Integer start) {
    var result = new ArrayList<Map.Entry<Integer, Integer>>();
    tree.iteratorFrom(start).forEachRemaining(result::add);
    return result;
}

void equal(String subject, Object expected, Object actual) {
    if (!java.util.Objects.equals(expected, actual)) {
        throw new AssertionError(subject + ": expected " + expected + " but was " + actual);
    }
}
