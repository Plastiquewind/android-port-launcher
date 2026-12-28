package org.json;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Stands in for Android's class, which throws in every method on a PC: only what the Steam sources read port.json with. */
public class JSONObject {
    private final Map<String, Object> values = new LinkedHashMap<>();

    JSONObject() { }
    public JSONObject(String text) { values.putAll(((JSONObject) new Reader(text).value()).values); }

    public boolean has(String name) { return values.containsKey(name); }
    public Object opt(String name) { return values.get(name); }
    public Iterator<String> keys() { return values.keySet().iterator(); }
    public String optString(String name) { return optString(name, ""); }
    public String optString(String name, String other) { return has(name) ? String.valueOf(opt(name)) : other; }
    public int optInt(String name) { return (int) optLong(name); }
    public long optLong(String name) { return opt(name) instanceof Number ? ((Number) opt(name)).longValue() : 0; }
    public boolean optBoolean(String name) { return Boolean.TRUE.equals(opt(name)); }
    public JSONObject optJSONObject(String name) { return opt(name) instanceof JSONObject ? (JSONObject) opt(name) : null; }
    public JSONArray optJSONArray(String name) { return opt(name) instanceof JSONArray ? (JSONArray) opt(name) : null; }

    /** Texts without escapes, whole numbers, true and false. */
    private static final class Reader {
        private final String text;
        private int at;

        Reader(String text) { this.text = text; }

        private char next() {
            while (" \n\r\t,:".indexOf(text.charAt(at)) >= 0) ++at;
            return text.charAt(at);
        }

        Object value() {
            char first = next();
            if (first == '{') {
                JSONObject object = new JSONObject();
                for (++at; next() != '}'; ) { String name = (String) value(); object.values.put(name, value()); }
                ++at;
                return object;
            }
            if (first == '[') {
                JSONArray array = new JSONArray();
                for (++at; next() != ']'; ) array.values.add(value());
                ++at;
                return array;
            }
            int from = at;
            if (first == '"') {
                at = text.indexOf('"', at + 1) + 1;
                return text.substring(from + 1, at - 1);
            }
            while (Character.isLetterOrDigit(text.charAt(at))) ++at;
            String word = text.substring(from, at);
            return Character.isDigit(first) ? (Object) Long.valueOf(word) : Boolean.valueOf(word);
        }
    }
}
