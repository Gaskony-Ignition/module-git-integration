package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.gson.JsonArray;
import com.inductiveautomation.ignition.common.gson.JsonElement;
import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.common.gson.JsonParser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * A Perspective view's change by component: which components were added, removed or changed,
 * by path from the root ({@code root/FlexContainer/Label_1}), and for a changed one each value
 * that differs ({@code props.text}, {@code position.x}, {@code events.dom.onClick.config.script}),
 * sorted by key.
 * No gateway context, so it is unit tested.
 */
public final class ViewDiff {

    /** A value longer than this is cut, so one big prop (an SVG, a dataset) cannot fill the page. */
    static final int MAX_VALUE = 300;

    public record Value(String key, String oldValue, String newValue) {
    }

    /** change is added, removed or changed; values is empty unless changed. */
    public record Component(String path, String type, String change, List<Value> values) {
    }

    private ViewDiff() {
    }

    /** Whether a path names a view's content. */
    public static boolean isView(String path) {
        return path != null && (path.equals("view.json") || path.endsWith("/view.json"));
    }

    /**
     * The components that differ, in the new view's order and then those removed; null when either
     * side is not a view (not JSON, or no root component) or both are empty.
     */
    public static List<Component> compare(String oldText, String newText) {
        Map<String, JsonObject> before = components(oldText);
        Map<String, JsonObject> after = components(newText);
        if (before == null || after == null || before.isEmpty() && after.isEmpty()) {
            return null;
        }
        List<Component> out = new ArrayList<>();
        for (Map.Entry<String, JsonObject> e : after.entrySet()) {
            JsonObject was = before.get(e.getKey());
            if (was == null) {
                out.add(new Component(e.getKey(), type(e.getValue()), "added", List.of()));
                continue;
            }
            List<Value> values = values(was, e.getValue());
            if (!values.isEmpty()) {
                out.add(new Component(e.getKey(), type(e.getValue()), "changed", values));
            }
        }
        for (Map.Entry<String, JsonObject> e : before.entrySet()) {
            if (!after.containsKey(e.getKey())) {
                out.add(new Component(e.getKey(), type(e.getValue()), "removed", List.of()));
            }
        }
        return out;
    }

    public static JsonArray toJson(List<Component> components) {
        JsonArray a = new JsonArray();
        for (Component c : components) {
            JsonObject o = new JsonObject();
            o.addProperty("path", c.path());
            o.addProperty("type", c.type());
            o.addProperty("change", c.change());
            JsonArray vs = new JsonArray();
            for (Value v : c.values()) {
                JsonObject vo = new JsonObject();
                vo.addProperty("key", v.key());
                vo.addProperty("old", v.oldValue());
                vo.addProperty("new", v.newValue());
                vs.add(vo);
            }
            o.add("values", vs);
            a.add(o);
        }
        return a;
    }

    // Path → component without its children; empty for an empty side, null when not a view.
    private static Map<String, JsonObject> components(String text) {
        Map<String, JsonObject> out = new LinkedHashMap<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        JsonElement doc;
        try {
            doc = JsonParser.parseString(text);
        } catch (RuntimeException e) {
            return null;
        }
        if (!doc.isJsonObject() || !doc.getAsJsonObject().has("root")
                || !doc.getAsJsonObject().get("root").isJsonObject()) {
            return null;
        }
        walk(doc.getAsJsonObject().getAsJsonObject("root"), "", "root", out);
        return out;
    }

    private static void walk(JsonObject c, String parent, String fallback, Map<String, JsonObject> out) {
        String name = fallback;
        if (c.has("meta") && c.get("meta").isJsonObject()) {
            JsonElement n = c.getAsJsonObject("meta").get("name");
            if (n != null && n.isJsonPrimitive() && !n.getAsString().isBlank()) {
                name = n.getAsString();
            }
        }
        String path = parent.isEmpty() ? name : parent + "/" + name;
        // Sibling names are unique in a saved view; a hand-edited duplicate keeps its own entry.
        String key = path;
        for (int i = 2; out.containsKey(key); i++) {
            key = path + " (" + i + ")";
        }
        JsonObject own = new JsonObject();
        for (Map.Entry<String, JsonElement> e : c.entrySet()) {
            if (!e.getKey().equals("children")) {
                own.add(e.getKey(), e.getValue());
            }
        }
        out.put(key, own);
        JsonElement children = c.get("children");
        if (children != null && children.isJsonArray()) {
            JsonArray a = children.getAsJsonArray();
            for (int i = 0; i < a.size(); i++) {
                if (a.get(i).isJsonObject()) {
                    walk(a.get(i).getAsJsonObject(), key, "#" + i, out);
                }
            }
        }
    }

    private static String type(JsonObject c) {
        JsonElement t = c.get("type");
        return t != null && t.isJsonPrimitive() ? t.getAsString() : "";
    }

    private static List<Value> values(JsonObject was, JsonObject now) {
        Map<String, JsonElement> a = new LinkedHashMap<>();
        Map<String, JsonElement> b = new LinkedHashMap<>();
        flatten("", was, a);
        flatten("", now, b);
        // Sorted: the platform's Gson does not keep a file's key order, so its order says nothing.
        Set<String> keys = new TreeSet<>(b.keySet());
        keys.addAll(a.keySet());
        List<Value> out = new ArrayList<>();
        for (String k : keys) {
            JsonElement x = a.get(k);
            JsonElement y = b.get(k);
            if (!Objects.equals(x, y)) {
                out.add(new Value(k, show(x), show(y)));
            }
        }
        return out;
    }

    // Leaves by dotted key: props.style.color, props.data[2].x. An empty object or array is a leaf.
    private static void flatten(String prefix, JsonElement e, Map<String, JsonElement> out) {
        if (e.isJsonObject() && e.getAsJsonObject().size() > 0) {
            for (Map.Entry<String, JsonElement> m : e.getAsJsonObject().entrySet()) {
                flatten(prefix.isEmpty() ? m.getKey() : prefix + "." + m.getKey(), m.getValue(), out);
            }
        } else if (e.isJsonArray() && e.getAsJsonArray().size() > 0) {
            JsonArray arr = e.getAsJsonArray();
            for (int i = 0; i < arr.size(); i++) {
                flatten(prefix + "[" + i + "]", arr.get(i), out);
            }
        } else {
            out.put(prefix, e);
        }
    }

    // A string as its text, anything else as JSON; null when the side has no such value.
    private static String show(JsonElement e) {
        if (e == null) {
            return null;
        }
        String s = e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : e.toString();
        return s.length() > MAX_VALUE ? s.substring(0, MAX_VALUE) + "…" : s;
    }
}
