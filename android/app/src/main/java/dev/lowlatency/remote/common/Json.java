package dev.lowlatency.remote.common;

import org.json.JSONException;
import org.json.JSONObject;
public final class Json {
    public static JSONObject of(Object... pairs) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) o.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException error) { throw new IllegalArgumentException(error); }
        return o;
    }
    private Json() {}
}
