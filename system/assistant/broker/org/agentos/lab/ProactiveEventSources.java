package org.agentos.lab;

import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The first-party (P0) event sources: which producer may publish each source, how a producer's raw
 * fields become a bounded payload, the stable match and dedupe keys, and the loop guards.
 *
 * <p>Producers stay thin: they send the fields they observed. This class is the one place that decides
 * the schema, so every field is clipped here before the bus sees it (the bus would otherwise refuse a
 * payload above 8 KiB and the event would be lost). Like the bus, it never reads a payload to decide
 * whether an event matters; the only content it inspects is producer identity (Taku's own packages and
 * tasks) to stop event loops.
 */
final class ProactiveEventSources {
    static final String NOTIFICATION = "notification", LOCATION_ARRIVAL = "location_arrival", CALENDAR = "calendar",
            SUBAGENT = "subagent", MEMORY_NUDGE = "memory_nudge";
    /** The task service itself. Only in-process code may use it; the native socket refuses it. */
    static final String BROKER = "broker";
    static final String MEMORY_APP = "org.agentos.memory", ARRIVAL_APP = "org.agentos.environment.arrival",
            ASSISTANT_APP = "org.agentos.assistant", PROACTIVITY_APP = "org.agentos.proactivity";

    /** Source -> the only producer identities allowed to publish it. Identity comes from the integration layer. */
    static final Map<String, Set<String>> PRODUCERS = Map.of(
            NOTIFICATION, Set.of(MEMORY_APP),
            LOCATION_ARRIVAL, Set.of(ARRIVAL_APP),
            CALENDAR, Set.of(ASSISTANT_APP),
            SUBAGENT, Set.of(BROKER),
            MEMORY_NUDGE, Set.of(MEMORY_APP, PROACTIVITY_APP));

    /**
     * Sources that carry other apps' messages or the user's whereabouts, schedule and memory. Only the
     * user surface may bind them (silent buffers included): an agent cannot grant itself a feed of the
     * user's notifications. `subagent` reports the assistant's own tasks and stays open to agents.
     */
    static final Set<String> USER_GRANT = Set.of(NOTIFICATION, LOCATION_ARRIVAL, CALENDAR, MEMORY_NUDGE);

    /** Package prefixes of Taku itself. Their notifications never become events (wake -> notify -> wake). */
    static final String[] TAKU_PACKAGE_PREFIXES = {"org.agentos.", "org.taku."};
    static final Set<String> TAKU_PACKAGES = Set.of("org.agentos", "org.taku");

    /** Task outcomes that are not a task finishing: TaskBroker control records and declined event proposals. */
    static final Set<String> NOT_TERMINAL = Set.of("control", "declined");

    static final int MAX_TITLE = 200, MAX_TEXT = 1000, MAX_NAME = 120, MAX_SUMMARY = 1000, MAX_ATTENDEES = 10;
    static final long CALENDAR_LEAD_MS = 15 * 60_000L;

    private ProactiveEventSources() {}

    static boolean firstParty(String source) { return PRODUCERS.containsKey(source); }

    /** The registry as data, for `events/status`: which producer may publish each source and who may bind it. */
    static JSONArray describe() throws Exception {
        JSONArray out = new JSONArray();
        for (String source : new String[]{NOTIFICATION, LOCATION_ARRIVAL, CALENDAR, SUBAGENT, MEMORY_NUDGE})
            out.put(new JSONObject().put("source", source).put("producers", new JSONArray(PRODUCERS.get(source).stream().sorted().toList()))
                    .put("bindableBy", USER_GRANT.contains(source) ? "user" : "user_or_agent"));
        return out;
    }

    static boolean userGrantOnly(String source) { return USER_GRANT.contains(source); }

    static boolean allowed(String producer, String source) {
        Set<String> producers = PRODUCERS.get(source);
        return producers != null && producers.contains(producer);
    }

    static boolean takuPackage(String pkg) {
        if (pkg == null) return false;
        if (TAKU_PACKAGES.contains(pkg)) return true;
        for (String prefix : TAKU_PACKAGE_PREFIXES) if (pkg.startsWith(prefix)) return true;
        return false;
    }

    /** A skipped publication: a loop guard or a non-event, never an error the producer should retry. */
    static JSONObject skipped(String reason) throws Exception {
        return new JSONObject().put("skipped", true).put("reason", reason).put("deliveries", 0);
    }

    /**
     * Publish one first-party event. {@code producer} is the identity the integration layer verified
     * (signed package from the event-source provider, or {@link #BROKER} in process).
     */
    static JSONObject publish(ProactiveEventBus bus, String producer, String source, JSONObject fields, long now) throws Exception {
        if (!firstParty(source)) throw new IllegalArgumentException("EVENT_SOURCE_INVALID");
        if (!allowed(producer, source)) throw new SecurityException("EVENT_PRODUCER_NOT_AUTHORIZED");
        JSONObject in = fields == null ? new JSONObject() : fields;
        Normalized event;
        switch (source) {
            case NOTIFICATION: event = notification(in); break;
            case LOCATION_ARRIVAL: event = arrival(in); break;
            case CALENDAR: event = calendar(in, now); break;
            case MEMORY_NUDGE: event = nudge(producer, in); break;
            default: event = subagent(in); break;
        }
        if (event.skip != null) return skipped(event.skip);
        return bus.publish(ProactiveEventBus.Producer.firstParty(producer, event.origin), source, event.matchKey, event.dedupeKey, event.payload);
    }

    /** What one source makes of its fields. {@code origin} is a conversation the event must never wake. */
    record Normalized(String matchKey, String dedupeKey, JSONObject payload, String origin, String skip) {
        static Normalized skip(String reason) { return new Normalized(null, null, null, null, reason); }
    }

    // ---------------------------------------------------------------- notification

    static Normalized notification(JSONObject in) throws Exception {
        String pkg = in.optString("packageName");
        if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+") || pkg.length() > MAX_NAME) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        // Taku's own notifications (assistant replies, Memory nudges, task status) would wake the agent that caused them.
        if (takuPackage(pkg)) return Normalized.skip("taku_self");
        String title = clip(in.optString("title"), MAX_TITLE, false), text = clip(in.optString("text"), MAX_TEXT, true);
        if (title.isEmpty() && text.isEmpty()) return Normalized.skip("empty");
        long postedAt = in.optLong("postedAt");
        JSONObject payload = new JSONObject().put("packageName", pkg).put("appName", clip(in.optString("appName", pkg), MAX_NAME, false))
                .put("title", title).put("text", text).put("postedAt", postedAt);
        String conversation = clip(in.optString("conversation"), MAX_NAME, false), group = clip(in.optString("group"), MAX_NAME, false);
        if (!conversation.isEmpty()) payload.put("conversation", conversation);
        if (!group.isEmpty()) payload.put("group", group);
        int length = in.optString("text").length();
        if (length > text.length()) payload.put("textTruncated", true).put("textLength", length);
        // Same notification key with the same words is the same event (a repost or an update that changed nothing visible).
        String identity = in.optString("key", Long.toString(postedAt));
        return new Normalized(pkg, "n:" + digest(pkg + "\n" + identity + "\n" + title + "\n" + text), payload, null, null);
    }

    // ---------------------------------------------------------------- location arrival

    static Normalized arrival(JSONObject in) throws Exception {
        String eventId = in.optString("eventId"), placeId = in.optString("placeId");
        if (eventId.isEmpty() || placeId.isEmpty() || eventId.length() > 128 || placeId.length() > 128) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        JSONObject payload = new JSONObject().put("placeId", clip(placeId, 128, false)).put("watchId", clip(in.optString("watchId"), 128, false))
                .put("arrivedAt", in.optLong("arrivedAtMs"));
        if (in.has("latitude") && in.has("longitude"))
            payload.put("center", new JSONObject().put("latitude", round(in.getDouble("latitude"), 3)).put("longitude", round(in.getDouble("longitude"), 3)));
        if (in.has("radiusMeters")) payload.put("radiusMeters", Math.round(in.getDouble("radiusMeters")));
        return new Normalized(key(placeId, "place-"), "arrival:" + printable(eventId), payload, null, null);
    }

    // ---------------------------------------------------------------- calendar

    static Normalized calendar(JSONObject in, long now) throws Exception {
        long eventId = in.optLong("eventId", -1), begin = in.optLong("begin", -1);
        if (eventId < 0 || begin <= 0) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        // The producer scans ahead; anything that already started or is beyond the lead window is not an approaching meeting.
        if (begin < now - 60_000 || begin > now + CALENDAR_LEAD_MS + 60_000) return Normalized.skip("outside_window");
        JSONObject payload = new JSONObject().put("eventId", eventId).put("title", clip(in.optString("title"), MAX_TITLE, false))
                .put("begin", begin).put("end", in.optLong("end", begin)).put("allDay", in.optBoolean("allDay"))
                .put("startsInMinutes", Math.max(0, (begin - now + 59_999) / 60_000));
        for (String field : new String[]{"location", "organizer", "calendarName"}) {
            String value = clip(in.optString(field), field.equals("location") ? MAX_TITLE : MAX_NAME, false);
            if (!value.isEmpty()) payload.put(field, value);
        }
        JSONArray attendees = in.optJSONArray("attendees"), shown = new JSONArray();
        int total = attendees == null ? 0 : attendees.length();
        for (int i = 0; i < total && shown.length() < MAX_ATTENDEES; i++) {
            JSONObject a = attendees.optJSONObject(i);
            if (a == null) continue;
            JSONObject row = new JSONObject();
            String name = clip(a.optString("name"), 80, false), email = clip(a.optString("email"), MAX_NAME, false), status = clip(a.optString("status"), 20, false);
            if (!name.isEmpty()) row.put("name", name);
            if (!email.isEmpty()) row.put("email", email);
            if (!status.isEmpty()) row.put("status", status);
            if (row.length() > 0) shown.put(row);
        }
        if (total > 0) payload.put("attendees", shown).put("attendeeCount", total);
        long calendarId = in.optLong("calendarId", -1);
        String matchKey = calendarId >= 0 ? "cal-" + calendarId : "cal-unknown";
        return new Normalized(matchKey, "cal:" + eventId + ":" + begin, payload, null, null);
    }

    // ---------------------------------------------------------------- memory nudges and accepted Proactivity hints

    static Normalized nudge(String producer, JSONObject in) throws Exception {
        if (PROACTIVITY_APP.equals(producer)) {
            String candidate = in.optString("candidateId"), observer = in.optString("observerId");
            if (candidate.isEmpty() || observer.isEmpty() || candidate.length() > 128) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
            JSONObject payload = new JSONObject().put("origin", "proactivity").put("candidateId", clip(candidate, 128, false))
                    .put("observerId", clip(observer, 128, false)).put("sourcePackage", clip(in.optString("sourcePackage"), MAX_NAME, false))
                    .put("policyRevision", in.optLong("policyRevision")).put("acceptedAt", in.optLong("acceptedAt"))
                    .put("recordCount", in.optInt("recordCount"));
            return new Normalized(key("proactivity:" + observer, "proactivity:"), "hint:" + printable(candidate), payload, null, null);
        }
        long id = in.optLong("nudgeId", -1);
        String kind = in.optString("kind");
        if (id <= 0 || !kind.matches("[a-z][a-z0-9_]{0,31}")) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        String body = in.optString("body");
        JSONObject payload = new JSONObject().put("origin", "memory").put("nudgeId", id).put("kind", kind)
                .put("title", clip(in.optString("title"), MAX_TITLE, false)).put("summary", clip(body, MAX_SUMMARY, true))
                .put("createdAt", in.optLong("createdAt"));
        String anchor = clip(in.optString("anchor"), MAX_NAME, false);
        if (!anchor.isEmpty()) payload.put("anchor", anchor);
        if (body.length() > MAX_SUMMARY) payload.put("summaryTruncated", true);
        return new Normalized("memory:" + kind, "nudge:" + id, payload, null, null);
    }

    // ---------------------------------------------------------------- sub-agent / background task completion

    static Normalized subagent(JSONObject in) throws Exception {
        String taskId = in.optString("taskId"), status = in.optString("status");
        if (!taskId.matches("[0-9]{1,19}") || !status.matches("[a-z][a-z_-]{0,31}")) throw new IllegalArgumentException("EVENT_FIELD_INVALID");
        if (NOT_TERMINAL.contains(status)) return Normalized.skip("not_terminal");
        // A turn the bus itself started never reports back: otherwise A wakes on B's completion, B on A's, forever.
        if (in.optBoolean("eventWake")) return Normalized.skip("event_wake");
        String normalized = status.equals("invalid-record") ? "failed" : status;
        String thread = in.optString("threadId");
        JSONObject payload = new JSONObject().put("taskId", taskId).put("status", normalized)
                .put("summary", clip(in.optString("summary"), MAX_SUMMARY, true)).put("parentTaskId", clip(in.optString("parentTaskId"), 40, false))
                .put("threadId", thread.matches("[a-f0-9-]{36}") ? thread : "").put("finishedAt", in.optLong("finishedAt"));
        if (in.optString("summary").length() > MAX_SUMMARY) payload.put("summaryTruncated", true);
        // The finishing conversation never hears about itself.
        return new Normalized(normalized.replace('-', '_'), "task:" + taskId + ":" + normalized, payload, thread.matches("[a-f0-9-]{36}") ? thread : null, null);
    }

    /**
     * Fields of a finished TaskBroker task, read from its directory (request, state, result). Never
     * throws for a damaged record: a record that cannot be read reports nothing.
     */
    static JSONObject taskFields(File directory, String outcome, long now) throws Exception {
        JSONObject request = readJson(new File(directory, "request.json")), state = readJson(new File(directory, "state.json"));
        String result = readText(new File(directory, "result.txt"));
        String summary = result.isBlank() ? state.optString("message") : result;
        return new JSONObject().put("taskId", directory.getName()).put("status", outcome == null ? "" : outcome.trim())
                .put("summary", summary).put("parentTaskId", request.optString("parentTaskId"))
                .put("threadId", request.optString("conversationId")).put("finishedAt", now)
                .put("eventWake", request.has("eventWake") || "agent_control".equals(request.optString("kind")));
    }

    // ---------------------------------------------------------------- helpers

    /** Control characters removed (newlines kept only in body text), trimmed, cut to {@code max} with an ellipsis. */
    static String clip(String value, int max, boolean multiline) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder();
        value.codePoints().forEach(c -> {
            if (c == '\n' && multiline) out.append('\n');
            else if (Character.isISOControl(c)) out.append(' ');
            else out.appendCodePoint(c);
        });
        String text = out.toString().trim();
        if (text.length() <= max) return text;
        int cut = max - 1;
        if (Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
        return text.substring(0, cut) + "…";
    }

    /** {@code value} as a match key when it is one, otherwise a stable hashed key with {@code prefix}. */
    static String key(String value, String prefix) {
        if (value.length() <= 120 && value.matches("[A-Za-z0-9_.:@/+=-]+")) return value;
        return prefix + digest(value).substring(0, 16);
    }

    static String printable(String value) {
        return value.matches("[\\x21-\\x7e]{1,150}") ? value : digest(value);
    }

    static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 16; i++) hex.append(String.format("%02x", hash[i]));
            return hex.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static double round(double value, int places) {
        if (!Double.isFinite(value)) return 0;
        return new BigDecimal(value).setScale(places, RoundingMode.HALF_UP).doubleValue();
    }

    private static JSONObject readJson(File file) {
        String text = readText(file);
        try { return text.isEmpty() ? new JSONObject() : new JSONObject(text); } catch (Exception damaged) { return new JSONObject(); }
    }

    private static String readText(File file) {
        try {
            if (!file.isFile() || file.length() > 2_097_152) return "";
            return new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (Exception unreadable) {
            return "";
        }
    }
}
