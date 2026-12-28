package org.json;

import java.util.ArrayList;
import java.util.List;

/** As JSONObject. */
public class JSONArray {
    final List<Object> values = new ArrayList<>();

    public int length() { return values.size(); }
    public String optString(int at) { return String.valueOf(values.get(at)); }
    public int optInt(int at) { return values.get(at) instanceof Number ? ((Number) values.get(at)).intValue() : 0; }
    public JSONObject optJSONObject(int at) { return values.get(at) instanceof JSONObject ? (JSONObject) values.get(at) : null; }
}
