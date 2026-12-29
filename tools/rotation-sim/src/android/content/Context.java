package android.content;
import java.util.HashMap;
import java.util.Map;
public abstract class Context { public static final int MODE_PRIVATE = 0;
    public static final Map<String, MemPrefs> PREFS = new HashMap<>();
    public SharedPreferences getSharedPreferences(String name, int mode) { return PREFS.computeIfAbsent(name, k -> new MemPrefs()); } }
