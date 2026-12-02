package org.agentos.assistant;

import org.json.JSONObject;

/** Only the broker transport is replaced; tests execute the production connection coordinator. */
public final class NativeClient {
    interface Exchange { JSONObject call(JSONObject request) throws Exception; }
    static volatile Exchange transport;
    public static JSONObject exchange(JSONObject request) throws Exception { return transport.call(request); }
    public static JSONObject state(String thread) throws Exception {
        return exchange(new JSONObject().put("op", "state").put("threadId", thread));
    }
    public static JSONObject rpcSync(String method, JSONObject params) throws Exception {
        return transport.call(new JSONObject().put("op", "rpc").put("method", method).put("params", params));
    }
}
