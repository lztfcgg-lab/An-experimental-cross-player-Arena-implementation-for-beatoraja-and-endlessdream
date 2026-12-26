package arena;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Request bodies shared by Java 8 and newer game runtimes. */
final class ArenaCompat {
    private ArenaCompat() {}

    static Map<String, Object> map() {
        return Collections.emptyMap();
    }

    static Map<String, Object> map(String key, Object value) {
        return Collections.singletonMap(key, value);
    }

    static Map<String, Object> map(String first, Object a, String second, Object b) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(first, a);
        result.put(second, b);
        return result;
    }

    static Map<String, Object> map(String first, Object a, String second, Object b, String third, Object c) {
        Map<String, Object> result = map(first, a, second, b);
        result.put(third, c);
        return result;
    }
}
