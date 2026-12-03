// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

/** configureLiveProactive through the public broker settings boundary, with disk readback and the engine push snapshot. */
public final class AudioProactiveSettingsTest {
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
  static JSONObject request() { return new JSONObject().put("op", "settings").put("action", "configureLiveProactive"); }
  static JSONObject read() throws Exception {
    return AudioConfigBridge.settings(new JSONObject().put("op", "settings").put("action", "read")).getJSONObject("live");
  }
  /** The snapshot the configuration service pushes to AudioEngineService (subscribe/read channel). */
  static JSONObject pushed() throws Exception {
    Method snapshot = AudioConfigBridge.class.getDeclaredMethod("snapshot");
    snapshot.setAccessible(true);
    return ((JSONObject) snapshot.invoke(null)).getJSONObject("live");
  }
  static JSONObject proactive(String style, int cooldown, int dwell, int max) {
    return new JSONObject().put("style", style).put("cooldownSec", cooldown).put("dwellMs", dwell).put("maxPer10Min", max);
  }
  public static void main(String[] args) throws Exception {
    var file = SystemAi.ROOT.toPath().resolve("audio-settings.json");
    try {
      JSONObject defaults = proactive("helpful", 45, 3000, 4);
      check(read().getJSONObject("proactive").similar(defaults), "defaults without a settings file");
      check(!read().getBoolean("imageModelConfigured"), "no image model bound");
      MagpieSettings.assistantImage = "group/vision";
      check(read().getBoolean("imageModelConfigured"), "image model bound to the assistant screen scene");
      check(pushed().getBoolean("imageModelConfigured"), "image model state is pushed to the engine");
      MagpieSettings.assistantImage = " ";
      check(!read().getBoolean("imageModelConfigured"), "blank route is not a bound model");
      MagpieSettings.assistantImage = "";

      JSONObject full = AudioConfigBridge.settings(request().put("style", "companion").put("cooldownSec", 15)
        .put("dwellMs", 8000).put("maxPer10Min", 12)).getJSONObject("live").getJSONObject("proactive");
      JSONObject expected = proactive("companion", 15, 8000, 12);
      check(full.similar(expected), "full update returned");
      check(new JSONObject(Files.readString(file)).getJSONObject("liveProactive").similar(expected), "full update on disk");
      check(read().getJSONObject("proactive").similar(expected), "full update read back");
      check(pushed().getJSONObject("proactive").similar(expected), "full update pushed to the engine");

      long revision = new JSONObject(Files.readString(file)).getLong("revision");
      JSONObject partial = AudioConfigBridge.settings(request().put("style", "off")).getJSONObject("live").getJSONObject("proactive");
      expected = proactive("off", 15, 8000, 12);
      check(partial.similar(expected), "partial update keeps the other keys");
      check(new JSONObject(Files.readString(file)).getLong("revision") == revision + 1, "a change bumps the revision");
      partial = AudioConfigBridge.settings(request().put("cooldownSec", 300).put("maxPer10Min", 1)).getJSONObject("live").getJSONObject("proactive");
      expected = proactive("off", 300, 8000, 1);
      check(partial.similar(expected) && read().getJSONObject("proactive").similar(expected), "two-key partial update");
      partial = AudioConfigBridge.settings(request().put("dwellMs", 1500.0)).getJSONObject("live").getJSONObject("proactive");
      expected = proactive("off", 300, 1500, 1);
      check(partial.similar(expected), "whole-valued decimal accepted as an integer");
      revision = new JSONObject(Files.readString(file)).getLong("revision");
      AudioConfigBridge.settings(request().put("dwellMs", 1500));
      check(new JSONObject(Files.readString(file)).getLong("revision") == revision, "an unchanged value is not rewritten");

      byte[] before = Files.readAllBytes(file);
      JSONObject[] invalid = {
        request(),
        request().put("style", "chatty"), request().put("style", ""), request().put("style", 1),
        request().put("style", JSONObject.NULL), request().put("style", true), request().put("style", new JSONArray().put("off")),
        request().put("cooldownSec", 14), request().put("cooldownSec", 301), request().put("cooldownSec", "45"),
        request().put("cooldownSec", 45.5), request().put("cooldownSec", JSONObject.NULL), request().put("cooldownSec", true),
        request().put("dwellMs", 1499), request().put("dwellMs", 8001), request().put("dwellMs", "3000"), request().put("dwellMs", 3000.25),
        request().put("maxPer10Min", 0), request().put("maxPer10Min", 13), request().put("maxPer10Min", -4),
        request().put("maxPer10Min", "4"), request().put("maxPer10Min", 4L << 33),
        request().put("enabled", true), request().put("style", "off").put("extra", 1),
        request().put("style", "off").put("cooldownSec", 10), request().put("liveProactive", proactive("off", 45, 3000, 4))
      };
      for (JSONObject bad : invalid) {
        try { AudioConfigBridge.settings(bad); throw new AssertionError("invalid proactive settings accepted: " + bad); }
        catch (AudioConfigFailure expectedFailure) { check(expectedFailure.code.equals("INVALID_ARGUMENT"), "strict error code for " + bad); }
        check(Arrays.equals(before, Files.readAllBytes(file)), "invalid request leaves disk unchanged: " + bad);
      }

      // A malformed saved value falls back to the defaults as a whole, like LiveProactiveConfig.from.
      JSONObject stored = new JSONObject(Files.readString(file));
      stored.put("liveProactive", new JSONObject().put("style", "off").put("cooldownSec", 999).put("dwellMs", 3000).put("maxPer10Min", 4));
      Files.writeString(file, stored.toString());
      check(read().getJSONObject("proactive").similar(defaults), "malformed saved value reads as defaults");
      stored.put("liveProactive", "off");
      Files.writeString(file, stored.toString());
      check(read().getJSONObject("proactive").similar(defaults), "non-object saved value reads as defaults");
      partial = AudioConfigBridge.settings(request().put("maxPer10Min", 6)).getJSONObject("live").getJSONObject("proactive");
      check(partial.similar(proactive("helpful", 45, 3000, 6)), "partial update over a malformed value starts from defaults");
      System.out.println("PASS AudioProactiveSettingsTest: configureLiveProactive validates strictly, persists partial updates and reports imageModelConfigured");
    } finally { Files.deleteIfExists(file); Files.delete(SystemAi.ROOT.toPath()); }
  }
}
