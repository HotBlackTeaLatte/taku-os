package org.agentos.assistant;

import java.io.IOException;
import org.json.JSONObject;

/** Host stand-in for the Kotlin NativeClient: the host tests inject their own BrokerSync. */
final class NativeClient {
    private NativeClient() {}

    static JSONObject exchange(JSONObject request) throws IOException {
        throw new IOException("Native service is unavailable on the host");
    }
}
