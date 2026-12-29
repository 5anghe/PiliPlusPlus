package android.util;

import java.util.ArrayList;
import java.util.Collections;

/** Ordered integer entries used by Media3's sample metadata. */
public final class SparseArray<T> {
    private final ArrayList<Integer> keys = new ArrayList<>();
    private final ArrayList<T> values = new ArrayList<>();

    public int size() {
        return keys.size();
    }

    public void append(int key, T value) {
        put(key, value);
    }

    public void put(int key, T value) {
        int index = Collections.binarySearch(keys, key);
        if (index >= 0) {
            values.set(index, value);
        } else {
            keys.add(-index - 1, key);
            values.add(-index - 1, value);
        }
    }

    public int keyAt(int index) {
        return keys.get(index);
    }

    public T valueAt(int index) {
        return values.get(index);
    }

    public void removeAt(int index) {
        keys.remove(index);
        values.remove(index);
    }

    public void clear() {
        keys.clear();
        values.clear();
    }
}
