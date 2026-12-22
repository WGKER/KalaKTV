package android.util;

import java.util.HashMap;

/** 仅供 JVM 取证测试：mockable android.jar 的 SparseArray 方法全是空桩，这里给最小真实实现。 */
public class SparseArray<E> {
  private final HashMap<Integer, E> map = new HashMap<>();
  public SparseArray() {}
  public SparseArray(int cap) {}
  public E get(int key) { return map.get(key); }
  public E get(int key, E def) { return map.containsKey(key) ? map.get(key) : def; }
  public void put(int key, E v) { map.put(key, v); }
  public void append(int key, E v) { map.put(key, v); }
  public void remove(int key) { map.remove(key); }
  public void clear() { map.clear(); }
  public E valueAt(int i) { return new java.util.ArrayList<>(new java.util.TreeMap<>(map).values()).get(i); }
  public int keyAt(int i) { return new java.util.ArrayList<>(new java.util.TreeMap<>(map).keySet()).get(i); }
  public int size() { return map.size(); }
  public int indexOfKey(int key) { return map.containsKey(key) ? 0 : -1; }
}
