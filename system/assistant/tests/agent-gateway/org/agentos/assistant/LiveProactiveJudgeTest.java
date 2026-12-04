package org.agentos.assistant;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** `live/proactiveEvaluate`: arguments, verdict sanitising, image sizing, single flight, deadline and gates. */
public final class LiveProactiveJudgeTest {
    private static int assertions;
    private interface Checked { void run() throws Exception; }
    private static void check(boolean value, String what) { assertions++; if (!value) throw new AssertionError(what); }
    private static void rejectsWithCode(String code, Checked check) throws Exception {
        assertions++;
        try { check.run(); }
        catch (IOException expected) {
            if (code.equals(expected.getMessage())) return;
            throw new AssertionError("Expected " + code + ", got " + expected.getMessage(), expected);
        }
        throw new AssertionError("Expected " + code);
    }

    private static final String METHOD = AgentGatewayProtocol.LIVE_PROACTIVE_EVALUATE;

    private static JSONObject args() throws Exception {
        return new JSONObject().put("sessionId", "live-1").put("style", "helpful").put("seq", 3)
                .put("recentTopics", new JSONArray().put("weather").put("Train Times"));
    }

    private static void arguments() throws Exception {
        check("live/proactiveEvaluate".equals(METHOD), "method name");
        check(AgentGatewayProtocol.ACTIONS.contains(METHOD), "whitelisted");
        check(AgentGatewayProtocol.request(METHOD, args().toString()).similar(args()), "valid request");
        JSONObject minimal = new JSONObject().put("sessionId", "s").put("style", "companion").put("seq", 0);
        check(AgentGatewayProtocol.request(METHOD, minimal.toString()).similar(minimal), "recentTopics optional");
        check(AgentGatewayProtocol.request(METHOD, new JSONObject(minimal.toString()).put("seq", 9_000_000_000L).toString()) != null, "long seq");
        JSONArray eight = new JSONArray();
        for (int i = 0; i < 8; i++) eight.put("t" + i);
        check(AgentGatewayProtocol.request(METHOD, args().put("recentTopics", eight).toString()) != null, "8 topics");
        JSONArray nine = new JSONArray(eight.toString()).put("t8");
        List<String> invalid = new ArrayList<>();
        invalid.add(null);
        invalid.add("not json");
        invalid.add("[]");
        invalid.add("{}");
        invalid.add(args().put("threadId", "x").toString());
        invalid.add(args().put("sessionId", "").toString());
        invalid.add(args().put("sessionId", "   ").toString());
        invalid.add(args().put("sessionId", "s".repeat(129)).toString());
        invalid.add(args().put("sessionId", "a\nb").toString());
        invalid.add(args().put("sessionId", 12).toString());
        invalid.add(args().put("style", "off").toString());
        invalid.add(args().put("style", "Helpful").toString());
        invalid.add(args().put("seq", -1).toString());
        invalid.add(args().put("seq", 1.5).toString());
        invalid.add(args().put("seq", "3").toString());
        invalid.add(args().put("recentTopics", nine).toString());
        invalid.add(args().put("recentTopics", "weather").toString());
        invalid.add(args().put("recentTopics", new JSONArray().put(7)).toString());
        invalid.add(args().put("recentTopics", new JSONArray().put("x".repeat(65))).toString());
        invalid.add(args().put("recentTopics", new JSONArray().put(" ")).toString());
        invalid.add(args().put("padding", "x".repeat(50_000)).toString());
        for (String each : invalid) rejectsWithCode("INVALID_ARGUMENT", () -> AgentGatewayProtocol.request(METHOD, each));
        check(AgentGatewayProtocol.request(METHOD, args().put("sessionId", "s".repeat(128)).toString()) != null, "128-char session");
        check(AgentGatewayProtocol.request(METHOD, args().put("recentTopics", new JSONArray().put("x".repeat(64))).toString()) != null, "64-char topic");
    }

    private static String model(boolean speak, double confidence, String topic, String hook, String context) throws Exception {
        return new JSONObject().put("speak", speak).put("confidence", confidence).put("topicKey", topic)
                .put("hook", hook).put("context", context).toString();
    }

    private static JSONObject sanitize(String text, String style, String... recent) {
        return LiveProactiveJudge.sanitize(text, style, List.of(recent));
    }

    private static void verdict(JSONObject result, boolean speak, String reason) throws Exception {
        check(result.length() == 6, "six fields " + result);
        check(result.getBoolean("speak") == speak && reason.equals(result.getString("reason")), "verdict " + result + " expected " + reason);
        if (!speak) check(result.getString("hook").isEmpty(), "silent verdicts carry no hook");
    }

    private static void sanitising() throws Exception {
        JSONObject ok = sanitize(model(true, 0.9, "rain-tomorrow", "明天要下雨哦", "Weather app showing rain tomorrow"), "helpful");
        verdict(ok, true, "");
        check(ok.getString("hook").equals("明天要下雨哦") && ok.getString("topicKey").equals("rain-tomorrow") && ok.getDouble("confidence") == 0.9, "values kept");
        // Thresholds per style: helpful ≥ 0.78, companion ≥ 0.65.
        verdict(sanitize(model(true, 0.78, "a", "Nice view", "c"), "helpful"), true, "");
        verdict(sanitize(model(true, 0.77, "a", "Nice view", "c"), "helpful"), false, "LOW_CONFIDENCE");
        verdict(sanitize(model(true, 0.70, "a", "Nice view", "c"), "companion"), true, "");
        verdict(sanitize(model(true, 0.65, "a", "Nice view", "c"), "companion"), true, "");
        verdict(sanitize(model(true, 0.64, "a", "Nice view", "c"), "companion"), false, "LOW_CONFIDENCE");
        verdict(sanitize(model(false, 0.99, "a", "Nice view", "c"), "companion"), false, "MODEL_DECLINED");
        // Duplicate topics, case and whitespace insensitive.
        verdict(sanitize(model(true, 0.95, "Weather", "Nice view", "c"), "helpful", "weather"), false, "DUPLICATE_TOPIC");
        verdict(sanitize(model(true, 0.95, " train times ", "Nice view", "c"), "helpful", "weather", "Train Times"), false, "DUPLICATE_TOPIC");
        verdict(sanitize(model(true, 0.95, "news", "Nice view", "c"), "helpful", "weather"), true, "");
        // Hook budget: Chinese ≤ 12 characters (punctuation and spaces free), English ≤ 8 words, 120 hard cap.
        verdict(sanitize(model(true, 0.9, "a", "一二三四五六七八九十一二", "c"), "helpful"), true, "");
        verdict(sanitize(model(true, 0.9, "a", "一二三四五六七八九十一二！", "c"), "helpful"), true, "");
        verdict(sanitize(model(true, 0.9, "a", "一二三四五六七八九十一二三", "c"), "helpful"), false, "HOOK_TOO_LONG");
        verdict(sanitize(model(true, 0.9, "a", "one two three four five six seven eight", "c"), "helpful"), true, "");
        verdict(sanitize(model(true, 0.9, "a", "one two three four five six seven eight nine", "c"), "helpful"), false, "HOOK_TOO_LONG");
        verdict(sanitize(model(true, 0.9, "a", "x".repeat(121), "c"), "helpful"), false, "HOOK_TOO_LONG");
        check(LiveProactiveJudge.hookWithinBudget("Looks like rain - bring an umbrella!"), "punctuation is not a word");
        check(!LiveProactiveJudge.hookWithinBudget("这个 地方 看起来 真的 很 不错 呢 你 觉得 呢 怎么 样"), "Chinese with spaces counts characters");
        JSONObject trimmed = sanitize(model(true, 0.9, "  k  ", "  Nice view  ", "  " + "c".repeat(700)), "helpful");
        verdict(trimmed, true, "");
        check(trimmed.getString("hook").equals("Nice view") && trimmed.getString("topicKey").equals("k"), "trimmed");
        check(trimmed.getString("context").length() == 600, "context capped at 600");
        check(sanitize(model(true, 0.9, "t".repeat(80), "Nice view", "c"), "helpful").getString("topicKey").length() == 64, "topicKey capped at 64");
        // Invalid model output never speaks.
        String[] invalid = {null, "", "sure!", "[]", "{\"speak\":true}", "{\"speak\":\"yes\",\"confidence\":0.9,\"topicKey\":\"a\",\"hook\":\"h\",\"context\":\"c\"}",
                "{\"speak\":true,\"confidence\":\"0.9\",\"topicKey\":\"a\",\"hook\":\"h\",\"context\":\"c\"}",
                "{\"speak\":true,\"confidence\":1.5,\"topicKey\":\"a\",\"hook\":\"h\",\"context\":\"c\"}",
                "{\"speak\":true,\"confidence\":0.9,\"topicKey\":7,\"hook\":\"h\",\"context\":\"c\"}",
                "{\"speak\":true,\"confidence\":0.9,\"topicKey\":\"a\",\"hook\":\"h\"}",
                "Here you go: " + model(true, 0.9, "a", "h", "c"),
                model(true, 0.9, "a", "h", "c") + " trailing",
                model(true, 0.9, "", "Nice", "c"), model(true, 0.9, "a", "   ", "c")};
        for (String each : invalid) verdict(sanitize(each, "companion"), false, "INVALID_MODEL_OUTPUT");
        verdict(sanitize("```json\n" + model(true, 0.9, "a", "Nice view", "c") + "\n```", "companion"), true, "");
        verdict(sanitize("```json\n" + model(true, 0.9, "a", "Nice view", "c"), "companion"), false, "INVALID_MODEL_OUTPUT");
        // The prompt carries the contract, the style goal and the recent topics as data.
        String prompt = LiveProactiveJudge.prompt("helpful", List.of("weather"));
        check(prompt.contains("silent judge") && prompt.contains("strict JSON") && prompt.contains("password") && prompt.contains("[\"weather\"]")
                && prompt.contains("genuinely help") && prompt.length() < 8000, "prompt");
        check(LiveProactiveJudge.prompt("companion", List.of()).contains("companion comment"), "companion prompt");
    }

    private static void imageSizing() throws Exception {
        check(java.util.Arrays.equals(LiveProactiveJudge.scaledSize(1080, 2400), new int[]{346, 768}), "portrait scaled");
        check(java.util.Arrays.equals(LiveProactiveJudge.scaledSize(2400, 1080), new int[]{768, 346}), "landscape scaled");
        check(java.util.Arrays.equals(LiveProactiveJudge.scaledSize(600, 400), new int[]{600, 400}), "never upscaled");
        rejectsWithCode("SCREENSHOT_UNAVAILABLE", () -> LiveProactiveJudge.scaledSize(0, 10));
        // The loop falls in quality until both the raw JPEG and the base64 data URI fit.
        List<Integer> tried = new ArrayList<>();
        String uri = LiveProactiveJudge.dataUri(quality -> { tried.add(quality); return new byte[quality >= 60 ? 400_000 : 150_000]; });
        check(tried.equals(List.of(80, 70, 60, 50)), "qualities tried " + tried);
        check(uri.startsWith("data:image/jpeg;base64,") && uri.length() <= 300_000, "data uri bound");
        check(uri.matches("data:image/jpeg;base64,[A-Za-z0-9+/=]+"), "System AI's data-URI pattern");
        // Every size up to the raw cap fits; beyond it nothing is sent.
        for (int size : new int[]{1, 1000, 100_000, 209_999, 210_000}) {
            String each = LiveProactiveJudge.dataUri(quality -> new byte[size]);
            check(each.length() <= LiveProactiveJudge.MAX_DATA_URI, "size " + size + " -> " + each.length());
        }
        rejectsWithCode("SCREENSHOT_UNAVAILABLE", () -> LiveProactiveJudge.dataUri(quality -> new byte[210_001]));
        rejectsWithCode("SCREENSHOT_UNAVAILABLE", () -> LiveProactiveJudge.dataUri(quality -> new byte[0]));
    }

    /** A scripted device: each System AI exchange is recorded with its timeout. */
    private static class Fake implements LiveProactiveJudge.Ports {
        long clock = 1_000;
        boolean unlocked = true, lockAfterImage, allowed = true;
        JSONObject config;
        String reply;
        Exception generateFailure;
        long generateTakes;
        CountDownLatch entered, release;
        final List<JSONObject> requests = new ArrayList<>();
        final List<Integer> timeouts = new ArrayList<>();
        int images;
        Fake() throws Exception {
            config = new JSONObject().put("enabled", true).put("apps", new JSONObject().put(LiveProactiveJudge.CONSUMER, true));
            reply = model(true, 0.9, "rain", "Nice view", "c");
        }
        public long now() { return clock; }
        public boolean unlocked() { return unlocked; }
        public boolean screenshotAllowed() { return allowed; }
        public String image() { images++; if (lockAfterImage) unlocked = false; return "data:image/jpeg;base64,AAAA"; }
        public JSONObject systemAi(JSONObject request, int timeoutMs) throws Exception {
            requests.add(request); timeouts.add(timeoutMs);
            if ("register".equals(request.getString("action"))) { clock += 20; return config; }
            if (entered != null) { entered.countDown(); release.await(5, TimeUnit.SECONDS); }
            clock += generateTakes;
            if (generateFailure != null) throw generateFailure;
            return new JSONObject().put("text", reply).put("model", "m").put("revision", 1);
        }
    }

    private static JSONObject input() throws Exception {
        return AgentGatewayProtocol.request(METHOD, args().toString());
    }

    private static void evaluation() throws Exception {
        Fake fake = new Fake();
        JSONObject result = new LiveProactiveJudge().evaluate(input(), fake);
        verdict(result, true, "");
        check(fake.requests.size() == 2, "register then generate");
        JSONObject generate = fake.requests.get(1);
        check(generate.getString("consumer").equals("org.agentos.assistant") && generate.getString("role").equals("image")
                && generate.getString("image").startsWith("data:image/jpeg;base64,"), "vision route");
        // The 4.5 s deadline reaches both the socket and the broker's model call.
        check(fake.timeouts.get(0) == 4_500, "register bounded " + fake.timeouts);
        check(fake.timeouts.get(1) == 4_480, "generate socket bounded by what is left " + fake.timeouts);
        check(generate.getInt("timeoutMs") == 4_480 - LiveProactiveJudge.BROKER_MARGIN_MS, "broker read timeout " + generate);
        // Duplicate topics come from the request.
        fake = new Fake(); fake.reply = model(true, 0.9, "weather", "Nice view", "c");
        verdict(new LiveProactiveJudge().evaluate(input(), fake), false, "DUPLICATE_TOPIC");

        // Refusals before anything leaves the device.
        Fake locked = new Fake(); locked.unlocked = false;
        rejectsWithCode("DEVICE_LOCKED", () -> new LiveProactiveJudge().evaluate(input(), locked));
        check(locked.requests.isEmpty() && locked.images == 0, "locked: nothing sent");
        Fake denied = new Fake(); denied.allowed = false;
        rejectsWithCode("SCREENSHOT_UNAVAILABLE", () -> new LiveProactiveJudge().evaluate(input(), denied));
        check(denied.requests.isEmpty() && denied.images == 0, "screenshot policy: nothing sent");
        Fake lockedLate = new Fake(); lockedLate.lockAfterImage = true;
        rejectsWithCode("DEVICE_LOCKED", () -> new LiveProactiveJudge().evaluate(input(), lockedLate));
        check(lockedLate.requests.size() == 1, "locked while preparing: the image is never sent");
        Fake systemOff = new Fake(); systemOff.config.put("enabled", false);
        rejectsWithCode("SYSTEM_AI_DISABLED", () -> new LiveProactiveJudge().evaluate(input(), systemOff));
        Fake appOff = new Fake(); appOff.config.getJSONObject("apps").put(LiveProactiveJudge.CONSUMER, false);
        rejectsWithCode("APP_AI_DISABLED", () -> new LiveProactiveJudge().evaluate(input(), appOff));
        Fake appMissing = new Fake(); appMissing.config.put("apps", new JSONObject());
        rejectsWithCode("APP_AI_DISABLED", () -> new LiveProactiveJudge().evaluate(input(), appMissing));
        check(systemOff.images == 0 && appOff.images == 0, "paused AI: no image prepared");
        Fake unbound = new Fake(); unbound.generateFailure = new IOException("Bind a Magpie routing group to this scene first");
        rejectsWithCode("IMAGE_MODEL_UNCONFIGURED", () -> new LiveProactiveJudge().evaluate(input(), unbound));
        Fake textOnly = new Fake(); textOnly.generateFailure = new IOException("The model does not support the required input capability");
        rejectsWithCode("IMAGE_MODEL_UNCONFIGURED", () -> new LiveProactiveJudge().evaluate(input(), textOnly));
        Fake rate = new Fake(); rate.generateFailure = new LiveProactiveJudge.AiFailure("rate_limited", "Busy right now. Please try again later");
        rejectsWithCode("BUSY", () -> new LiveProactiveJudge().evaluate(input(), rate));
        Fake brokerTimeout = new Fake(); brokerTimeout.generateFailure = new LiveProactiveJudge.AiFailure("timeout", "Read timed out");
        rejectsWithCode("PROACTIVE_TIMEOUT", () -> new LiveProactiveJudge().evaluate(input(), brokerTimeout));
        Fake socketTimeout = new Fake(); socketTimeout.generateTakes = 4_500; socketTimeout.generateFailure = new IOException("Try again");
        rejectsWithCode("PROACTIVE_TIMEOUT", () -> new LiveProactiveJudge().evaluate(input(), socketTimeout));
        Fake other = new Fake(); other.generateFailure = new IOException("Model catalog is unavailable");
        rejectsWithCode("RUNTIME_UNAVAILABLE", () -> new LiveProactiveJudge().evaluate(input(), other));
        check("SYSTEM_AI_DISABLED".equals(LiveProactiveJudge.errorCode(null, "System AI is paused. Resume it in Taku AI", false)), "system paused mid-flight");
        check("APP_AI_DISABLED".equals(LiveProactiveJudge.errorCode(null, "System AI has paused this feature", false)), "app paused mid-flight");
        // Not enough time left for a model call: nothing is sent.
        Fake slow = new Fake() {
            @Override public String image() { clock += 3_800; return super.image(); }
        };
        rejectsWithCode("PROACTIVE_TIMEOUT", () -> new LiveProactiveJudge().evaluate(input(), slow));
        check(slow.requests.size() == 1, "late image: generate never sent");
        // A failure releases the flight.
        verdict(new LiveProactiveJudge().evaluate(input(), new Fake()), true, "");
    }

    private static void singleFlight() throws Exception {
        LiveProactiveJudge judge = new LiveProactiveJudge();
        Semaphore shared = new Semaphore(4);
        check(!AgentGatewayProtocol.usesSharedSlots(METHOD), "judge bypasses the shared call slots");
        check(AgentGatewayProtocol.usesSharedSlots(AgentGatewayProtocol.LIVE_SEND_MESSAGE) && AgentGatewayProtocol.usesSharedSlots("sendMessage"), "others keep them");
        Fake first = new Fake();
        first.entered = new CountDownLatch(1);
        first.release = new CountDownLatch(1);
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try { outcome.set(judge.evaluate(input(), first)); } catch (Exception failure) { outcome.set(failure); }
        });
        worker.start();
        check(first.entered.await(5, TimeUnit.SECONDS), "first evaluation in flight");
        Fake second = new Fake();
        long started = System.nanoTime();
        rejectsWithCode("BUSY", () -> judge.evaluate(input(), second));
        check(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1), "BUSY at once");
        check(second.requests.isEmpty() && second.images == 0, "second evaluation sends nothing");
        check(shared.availablePermits() == 4, "shared slots untouched");
        // Another judge (another provider instance) is independent.
        verdict(new LiveProactiveJudge().evaluate(input(), new Fake()), true, "");
        first.release.countDown();
        worker.join(5_000);
        check(outcome.get() instanceof JSONObject, "first evaluation completes " + outcome.get());
        verdict(judge.evaluate(input(), new Fake()), true, "");
    }

    public static void main(String[] args) throws Exception {
        arguments();
        sanitising();
        imageSizing();
        evaluation();
        singleFlight();
        System.out.println("LiveProactiveJudgeTest: " + assertions + " assertions passed");
    }
}
