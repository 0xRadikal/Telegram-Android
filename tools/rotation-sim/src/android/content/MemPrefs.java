package android.content;
import java.util.HashMap;
import java.util.Map;
public class MemPrefs implements SharedPreferences {
    public final Map<String, Object> map = new HashMap<>();
    public String getString(String key, String defValue) { Object v = map.get(key); return v instanceof String ? (String) v : defValue; }
    public boolean getBoolean(String key, boolean defValue) { Object v = map.get(key); return v instanceof Boolean ? (Boolean) v : defValue; }
    public int getInt(String key, int defValue) { Object v = map.get(key); return v instanceof Integer ? (Integer) v : defValue; }
    public boolean contains(String key) { return map.containsKey(key); }
    public Editor edit() { final Map<String, Object> pending = new HashMap<>(); final java.util.Set<String> removed = new java.util.HashSet<>();
        return new Editor() {
            public Editor putString(String k, String v) { pending.put(k, v); return this; }
            public Editor putBoolean(String k, boolean v) { pending.put(k, v); return this; }
            public Editor putInt(String k, int v) { pending.put(k, v); return this; }
            public Editor remove(String k) { removed.add(k); return this; }
            public boolean commit() { apply(); return true; }
            public void apply() { for (String k : removed) map.remove(k); map.putAll(pending); } }; } }
