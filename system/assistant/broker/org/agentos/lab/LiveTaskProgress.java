package org.agentos.lab;

import java.util.Collection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Formats bounded, privacy-safe real-time progress for an active Live Talk delegated task from the
 * broker's live turn projection, plan, and pending user requests. Shared between the broker
 * ({@link CodexAppServer}) and the assistant APK fallback for older broker ROMs.
 */
public final class LiveTaskProgress {
    private LiveTaskProgress() {}

    public static void append(
            JSONObject result,
            String thread,
            String turn,
            JSONObject threadView,
            JSONObject nativeState,
            Collection<JSONObject> pendingRequests,
            boolean needsUser) throws JSONException {
        if (result == null || turn == null || turn.isEmpty()) return;
        String waiting = null;
        if (needsUser) {
            if (pendingRequests != null) {
                for (JSONObject pending : pendingRequests) {
                    if (pending == null) continue;
                    JSONObject params = pending.optJSONObject("params");
                    if (params == null || !thread.equals(params.optString("threadId")) || !turn.equals(params.optString("turnId"))) {
                        continue;
                    }
                    // Identity of this question, so Live Talk announces each distinct question once.
                    String key = pending.optString("key");
                    if (!key.isEmpty() && key.length() <= 128) result.put("pendingKey", key);
                    JSONObject args = params.optJSONObject("arguments");
                    if (args != null && args.optBoolean("isSecret")) {
                        waiting = "Waiting for private input on screen";
                    } else {
                        String prompt = args == null ? "" : firstNonBlank(
                                args.optString("question"), args.optString("prompt"), args.optString("message"));
                        if (prompt.isEmpty()) prompt = cleanSnippet(pending.optString("reason"), 180);
                        waiting = prompt.isEmpty()
                                ? "Waiting for user input on screen"
                                : "Waiting for user: " + cleanSnippet(prompt, 180);
                    }
                    break;
                }
            }
            if (waiting == null) waiting = "Waiting for user input on screen";
        }

        int stepCount = 0;
        int doneSteps = 0;
        String activeStep = null;
        String lastCompletedStep = null;
        String latestNote = null;
        String latestReasoning = null;

        JSONArray turns = threadView == null ? null : threadView.optJSONArray("turns");
        JSONObject turnView = null;
        if (turns != null) {
            for (int i = turns.length() - 1; i >= 0; i--) {
                JSONObject candidate = turns.optJSONObject(i);
                if (candidate != null && turn.equals(candidate.optString("id"))) {
                    turnView = candidate;
                    break;
                }
            }
        }
        JSONArray items = turnView == null ? null : turnView.optJSONArray("items");
        if (items != null) {
            int lastUser = -1;
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item != null && "userMessage".equals(item.optString("type"))) lastUser = i;
            }
            for (int i = lastUser + 1; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                String type = item.optString("type");
                if ("agentMessage".equals(type)) {
                    String note = cleanSnippet(item.optString("text"), 160);
                    if (!note.isEmpty()) latestNote = note;
                } else if ("reasoning".equals(type)) {
                    JSONArray summary = item.optJSONArray("summary");
                    if (summary != null) {
                        for (int s = summary.length() - 1; s >= 0; s--) {
                            String part = cleanSnippet(summary.optString(s), 140);
                            if (!part.isEmpty()) { latestReasoning = part; break; }
                        }
                    }
                } else {
                    String label = formatProgressStep(item, type);
                    if (label == null) continue;
                    stepCount++;
                    String itemStatus = item.optString("status");
                    boolean running = "inProgress".equals(itemStatus) || "in_progress".equals(itemStatus)
                            || (!item.has("status") && !item.optBoolean("_streamCompleted", true));
                    if (running) activeStep = label;
                    else { doneSteps++; lastCompletedStep = label; }
                }
            }
        }

        String planHint = formatPlanHint(nativeState == null ? null : nativeState.optJSONObject("plan"));
        if (stepCount > 0) result.put("stepCount", stepCount);
        if (waiting != null) {
            result.put("progress", boundUtf16(waiting, 400));
            return;
        }
        StringBuilder progress = new StringBuilder();
        if (activeStep != null) {
            progress.append(activeStep);
            if (doneSteps > 0) progress.append(" (step ").append(doneSteps + 1).append(')');
        } else if (lastCompletedStep != null) {
            progress.append("Completed ").append(doneSteps).append(doneSteps == 1 ? " step" : " steps")
                    .append(" (last: ").append(lastCompletedStep).append(')');
        }
        if (planHint != null) {
            if (progress.length() > 0) progress.append(" — ");
            progress.append(planHint);
        }
        String note = latestNote != null ? latestNote : latestReasoning;
        if (note != null && !note.isEmpty()) {
            if (progress.length() > 0) progress.append(" — ");
            progress.append(note);
        }
        if (progress.length() > 0) result.put("progress", boundUtf16(progress.toString(), 400));
    }

    private static String formatPlanHint(JSONObject planObj) {
        if (planObj == null) return null;
        JSONArray steps = planObj.optJSONArray("plan");
        if (steps == null || steps.length() == 0) return null;
        int total = steps.length();
        int done = 0;
        String inProgress = null;
        for (int i = 0; i < total; i++) {
            JSONObject entry = steps.optJSONObject(i);
            if (entry == null) continue;
            String st = entry.optString("status");
            if ("completed".equals(st)) done++;
            else if (inProgress == null && ("in_progress".equals(st) || "inProgress".equals(st))) {
                String text = cleanSnippet(entry.optString("step"), 80);
                if (!text.isEmpty()) inProgress = text;
            }
        }
        if (inProgress != null) return "Plan " + Math.min(done + 1, total) + "/" + total + ": " + inProgress;
        return done > 0 ? "Plan " + done + "/" + total + " done" : null;
    }

    private static String formatProgressStep(JSONObject item, String type) {
        switch (type) {
            case "webSearch": {
                JSONObject action = item.optJSONObject("action");
                String url = action == null ? "" : action.optString("url");
                if (action != null && "openPage".equals(action.optString("type")) && !url.isEmpty()) {
                    return "Reading " + hostOf(url);
                }
                String query = firstNonBlank(item.optString("query"), action == null ? "" : action.optString("query"));
                return query.isEmpty() ? "Searching the web" : "Searching " + cleanSnippet(query, 64);
            }
            case "commandExecution": {
                String cmd = cleanSnippet(item.optString("command"), 48);
                return cmd.isEmpty() ? "Running a command" : "Running " + cmd;
            }
            case "fileChange":
                return "Editing files";
            case "collabAgentToolCall":
            case "collabToolCall":
                return "Working with another agent";
            case "dynamicToolCall":
            case "mcpToolCall": {
                String rawTool = item.optString("tool");
                String tool = shortToolName(rawTool);
                if (tool.isEmpty()) return null;
                JSONObject args = parseArgs(item.opt("arguments"));
                String url = args == null ? "" : args.optString("url");
                if (url.startsWith("http://") || url.startsWith("https://")) return "Reading " + hostOf(url);
                switch (tool) {
                    case "open_app": {
                        String app = args == null ? "" : firstNonBlank(args.optString("app"), args.optString("package"));
                        return app.isEmpty() ? "Opening an app" : "Opening " + cleanSnippet(app, 48);
                    }
                    case "observe_background":
                    case "observe":
                    case "screenshot":
                        return "Looking at the screen";
                    case "tap":
                        return "Tapping on the screen";
                    case "swipe":
                    case "scroll":
                        return "Scrolling on the screen";
                    case "type_text":
                        return "Typing";
                    case "press_key":
                    case "back":
                    case "home":
                        return "Navigating on the phone";
                    case "apps":
                        return "Checking installed apps";
                    case "device_info":
                        return "Checking the phone";
                    case "screen_status":
                        return "Checking background screens";
                    case "release_apps":
                        return "Releasing background apps";
                    default:
                        return "Using " + tool.replace('_', ' ');
                }
            }
            default:
                return null;
        }
    }

    private static String shortToolName(String tool) {
        if (tool == null || tool.isEmpty()) return "";
        int idx = tool.lastIndexOf("__");
        String tail = idx >= 0 ? tool.substring(idx + 2) : tool;
        int slash = Math.max(tail.lastIndexOf('/'), tail.lastIndexOf('.'));
        return slash >= 0 ? tail.substring(slash + 1) : tail;
    }

    private static JSONObject parseArgs(Object raw) {
        if (raw instanceof JSONObject) return (JSONObject) raw;
        if (raw instanceof String && !((String) raw).isEmpty()) {
            try { return new JSONObject((String) raw); } catch (Exception ignored) { return null; }
        }
        return null;
    }

    private static String hostOf(String url) {
        int scheme = url.indexOf("://");
        String rest = scheme >= 0 ? url.substring(scheme + 3) : url;
        int slash = rest.indexOf('/');
        String host = slash >= 0 ? rest.substring(0, slash) : rest;
        return host.startsWith("www.") ? host.substring(4) : host;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) if (v != null && !v.isBlank()) return v.trim();
        return "";
    }

    private static String cleanSnippet(String raw, int limit) {
        if (raw == null || raw.isBlank()) return "";
        String collapsed = raw.trim().replaceAll("\\s+", " ");
        return boundUtf16(collapsed, limit);
    }

    private static String boundUtf16(String text, int limit) {
        if (text.length() <= limit) return text;
        int end = limit;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end);
    }
}
