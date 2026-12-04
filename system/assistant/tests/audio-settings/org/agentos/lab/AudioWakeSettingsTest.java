// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.file.Files;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercise the public broker settings boundary, including disk readback, with no Android runtime. */
public final class AudioWakeSettingsTest {
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
  static JSONObject request(boolean enabled) {
    return new JSONObject().put("op", "settings").put("action", "configureWake")
      .put("alwaysOnWake", enabled).put("wakeMode", "keyword")
      .put("keywords", new JSONArray().put("Hey Taku").put("嘿 Taku"));
  }
  public static void main(String[] args) throws Exception {
    var file = SystemAi.ROOT.toPath().resolve("audio-settings.json");
    try {
      for (boolean enabled : new boolean[]{true, false}) {
        JSONObject saved = AudioConfigBridge.settings(request(enabled));
        JSONObject read = AudioConfigBridge.settings(new JSONObject().put("op", "settings").put("action", "read"));
        JSONObject disk = new JSONObject(Files.readString(file)).getJSONObject("liveStandby");
        JSONObject state = read.getJSONObject("live").getJSONObject("standby");
        check(state.getBoolean("alwaysOnWake") == enabled, "Boolean roundtrip");
        check(state.getString("wakeMode").equals("keyword"), "wake mode roundtrip");
        check(state.getJSONArray("keywords").similar(request(enabled).getJSONArray("keywords")), "bilingual keywords roundtrip");
        check(state.similar(disk) && state.similar(saved.getJSONObject("live").getJSONObject("standby")), "saved response, read and disk agree");
      }
      byte[] before = Files.readAllBytes(file);
      JSONObject[] invalid = {
        request(true).put("alwaysOnWake", "true"), request(true).put("alwaysOnWake", 1),
        request(true).put("alwaysOnWake", JSONObject.NULL), request(true).put("keywords", "Hey Taku"),
        request(true).put("keywords", new JSONArray()), request(true).put("keywords", new JSONArray().put("unknown")),
        request(true).put("keywords", new JSONArray().put(1)), request(true).put("keywords", JSONObject.NULL),
        request(true).put("keywords", new JSONArray().put("Hey Taku").put("Hey Taku")),
        request(true).put("keywords", new JSONArray().put("Hey Taku").put("嘿 Taku").put("Hey Taku")),
        request(true).put("wakeMode", "unknown"), request(true).put("extra", true)
      };
      for (JSONObject bad : invalid) {
        try { AudioConfigBridge.settings(bad); throw new AssertionError("invalid wake settings accepted: " + bad); }
        catch (AudioConfigFailure expected) { check(expected.code.equals("INVALID_ARGUMENT"), "strict error code"); }
        check(Arrays.equals(before, Files.readAllBytes(file)), "invalid request leaves disk unchanged");
      }
      JSONObject missing = request(true); missing.remove("keywords");
      try { AudioConfigBridge.settings(missing); throw new AssertionError("missing keywords accepted"); }
      catch (AudioConfigFailure expected) { check(expected.code.equals("INVALID_ARGUMENT"), "missing field rejected"); }
      System.out.println("PASS AudioWakeSettingsTest: configureWake accepts booleans/arrays, persists and rejects invalid input atomically");
    } finally { Files.deleteIfExists(file); Files.delete(SystemAi.ROOT.toPath()); }
  }
}
