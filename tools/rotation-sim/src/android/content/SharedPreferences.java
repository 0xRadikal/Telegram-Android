package android.content;
public interface SharedPreferences {
    String getString(String key, String defValue);
    boolean getBoolean(String key, boolean defValue);
    int getInt(String key, int defValue);
    boolean contains(String key);
    Editor edit();
    interface Editor { Editor putString(String key, String value); Editor putBoolean(String key, boolean value); Editor putInt(String key, int value); Editor remove(String key); boolean commit(); void apply(); }
}
