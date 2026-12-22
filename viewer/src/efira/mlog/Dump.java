package efira.mlog;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The app's own objects as JSON by their getters, whatever fields they have now: what the modem's diagnostics carry
 * (DiagStats — every carrier's rates, MCS, BLER, modulation, layers…) reaches the page without this service knowing
 * each field, and a field the app adds later comes along by itself. Only the app's classes are opened
 * ({@code com.efira.app.*}); numbers, text, enums (their names), lists, sets and maps of those; no byte arrays; a few
 * levels deep at most, never round a loop.
 */
final class Dump {
    private static final int DEEPEST = 5;
    private static final int LONGEST = 64;
    private static final Map<Class<?>, List<Method>> GETTERS = new ConcurrentHashMap<>();

    private Dump() {
    }

    static Object of(Object value) {
        return of(value, 0, new IdentityHashMap<>());
    }

    private static Object of(Object value, int depth, IdentityHashMap<Object, Boolean> seen) {
        if (value == null) return null;
        if (value instanceof Double d) return d.isNaN() || d.isInfinite() ? null : Math.round(d * 100) / 100.0;
        if (value instanceof Float f) return f.isNaN() || f.isInfinite() ? null : Math.round(f * 100) / 100.0;
        if (value instanceof Number || value instanceof Boolean || value instanceof String) return value;
        if (value instanceof Character c) return String.valueOf(c);
        if (value instanceof Enum<?> e) return e.name();
        if (depth >= DEEPEST) return null;
        // A set as a list, in its own order.
        if (value instanceof Collection<?> items) {
            JSONArray out = new JSONArray();
            for (Object each : items) {
                if (out.length() >= LONGEST) break;
                Object item = of(each, depth + 1, seen);
                out.put(item == null ? JSONObject.NULL : item);
            }
            return out;
        }
        if (value instanceof Map<?, ?> map) {
            JSONObject out = new JSONObject();
            int count = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (count++ >= LONGEST) break;
                Object item = of(entry.getValue(), depth + 1, seen);
                if (item != null) out.put(String.valueOf(entry.getKey()), item);
            }
            return out;
        }
        if (value instanceof long[] numbers) {
            JSONArray out = new JSONArray();
            for (int i = 0; i < Math.min(numbers.length, LONGEST); i++) out.put(numbers[i]);
            return out;
        }
        if (value instanceof int[] numbers) {
            JSONArray out = new JSONArray();
            for (int i = 0; i < Math.min(numbers.length, LONGEST); i++) out.put(numbers[i]);
            return out;
        }
        if (value instanceof double[] numbers) {
            JSONArray out = new JSONArray();
            for (int i = 0; i < Math.min(numbers.length, LONGEST); i++) out.put(Double.isFinite(numbers[i]) ? Math.round(numbers[i] * 100) / 100.0 : JSONObject.NULL);
            return out;
        }
        if (!value.getClass().getName().startsWith("com.efira.app.")) return null;
        // A loop back to an object above this one stops there; the same object in two places (a carrier in
        // `carriers` and in `caCarriers`) is written in both.
        if (seen.put(value, Boolean.TRUE) != null) return null;
        JSONObject out = new JSONObject();
        for (Method getter : getters(value.getClass())) {
            Object field;
            try {
                field = getter.invoke(value);
            } catch (ReflectiveOperationException | RuntimeException failed) {
                continue;
            }
            Object item = of(field, depth + 1, seen);
            if (item != null) out.put(name(getter), item);
            // An enum's words beside its name (RachResult.NO_RESPONSE → «Failure at Msg2», RanVendor.HUAWEI → «Huawei»):
            // the page writes what the app writes.
            if (field instanceof Enum<?> e) {
                String words = words(e);
                if (words != null) out.put(name(getter) + "Label", words);
            }
        }
        seen.remove(value);
        return out;
    }

    /** The app's words for an enum value: its {@code label} or {@code title}, where it has one. */
    private static String words(Enum<?> value) {
        for (String getter : new String[] {"getLabel", "getTitle"}) {
            try {
                Method method = value.getClass().getMethod(getter);
                if (method.getReturnType() == String.class) return (String) method.invoke(value);
            } catch (ReflectiveOperationException | RuntimeException none) {
                // not this one
            }
        }
        return null;
    }

    /** The public getters of [type]: no arguments, not the JVM's own, not an internal one (Kotlin's `$` names). */
    static List<Method> getters(Class<?> type) {
        return GETTERS.computeIfAbsent(type, t -> {
            List<Method> out = new ArrayList<>();
            for (Method method : t.getMethods()) {
                String name = method.getName();
                if (method.getParameterCount() != 0 || Modifier.isStatic(method.getModifiers())) continue;
                if (method.getReturnType() == void.class || method.getDeclaringClass() == Object.class) continue;
                if (name.contains("$") || name.equals("getClass") || name.equals("hashCode") || name.equals("toString")) continue;
                boolean get = name.startsWith("get") && name.length() > 3;
                boolean is = name.startsWith("is") && name.length() > 2 && (method.getReturnType() == boolean.class || method.getReturnType() == Boolean.class);
                if (!get && !is) continue;
                if (method.getReturnType() == byte[].class) continue;
                out.add(method);
            }
            out.sort(Comparator.comparing(Method::getName));
            return out;
        });
    }

    /** The Kotlin property's name: getEarfcn → earfcn; isLimited stays isLimited (a Kotlin `val isX` keeps its «is»). */
    static String name(Method getter) {
        String name = getter.getName();
        if (name.startsWith("is")) return name;
        String bare = name.substring(3);
        return Character.toLowerCase(bare.charAt(0)) + bare.substring(1);
    }
}
