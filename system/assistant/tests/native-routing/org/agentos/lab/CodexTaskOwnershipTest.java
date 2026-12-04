package org.agentos.lab;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises the real broker pump against a controlled stdio runtime. */
public final class CodexTaskOwnershipTest {
    private static final String THREAD="10000000-0000-4000-8000-000000000001";
    private static final String OTHER="20000000-0000-4000-8000-000000000002";
    private static final String IMAGE_HISTORY_THREAD = "30000000-0000-4000-8000-000000000003";
    private static final String INLINE_IMAGE = "data:image/jpeg;base64,AAAA";
    private static final String EXTERNAL_IMAGE = "https://example.test/image.jpg?ref=data:image/jpeg;base64,AAAA";
    private static final String NON_IMAGE_DATA = "data:text/plain;base64,SGk=";
    private static final String HISTORY_TEXT = "帧 \"imageUrl\": \"" + INLINE_IMAGE + "\"\n原始路径 C:\\notebook";
    private static int checks;
    private static final int ASK_ID=9001;
    /** A sub-agent THREAD spawned, and a main session of its own. */
    private static final String CHILD="40000000-0000-4000-8000-000000000004", UNRELATED="50000000-0000-4000-8000-000000000005";
    private static JSONObject threadMetadata(String id) {
        JSONObject thread = new JSONObject().put("id", id).put("turns", new JSONArray());
        if (id.equals(CHILD)) thread.put("source", new JSONObject().put("subAgent", new JSONObject()
                .put("thread_spawn", new JSONObject().put("parent_thread_id", THREAD).put("agent_path", "/root/child"))));
        return thread;
    }
    private static JSONObject ask(int id, String thread, String turn, String text) {
        return new JSONObject().put("id", id).put("method", "item/tool/call").put("params", new JSONObject()
                .put("threadId", thread).put("turnId", turn).put("callId", "call-" + id).put("namespace", "taku_phone")
                .put("tool", "ask_user").put("arguments", new JSONObject().put("question", text)
                        .put("options", new JSONArray().put("Shoulder").put("Wrist"))));
    }
    private static void check(boolean value,String message) {checks++;if(!value)throw new AssertionError(message);}
    private static JSONObject result(JSONObject request,JSONObject value) {return new JSONObject().put("id",request.getInt("id")).put("result",value);}
    private static JSONObject turn(String id,String status) {return new JSONObject().put("id",id).put("status",status);}
    private static void emit(JSONObject value) {System.out.println(value);System.out.flush();}
    private static void event(String method,String thread,String turn,JSONObject item) {
        JSONObject params=new JSONObject().put("threadId",thread).put("turnId",turn);
        if(method.startsWith("turn/"))params.put("turn",turn(turn,method.equals("turn/completed")?"completed":"inProgress"));
        if(item!=null)params.put("item",item);
        emit(new JSONObject().put("method",method).put("params",params));
    }
    private static JSONObject message(String id) {return new JSONObject().put("id",id).put("type","agentMessage").put("text",id);}
    private static JSONObject imageHistory() {
        String sheet = INLINE_IMAGE + "A".repeat(2_250_000);
        JSONArray items = new JSONArray();
        for (int i = 0; i < 2; i++) {
            JSONObject receipt = new JSONObject().put("schema", "taku.notebook.video/1").put("postId", "700" + i);
            JSONArray content = new JSONArray()
                    .put(new JSONObject().put("type", "inputText").put("text", receipt.toString()));
            for (int j = 0; j < 2; j++) {
                content.put(new JSONObject().put("type", "inputImage").put("imageUrl", sheet));
            }
            items.put(new JSONObject().put("id", "notebook-" + i).put("type", "dynamicToolCall")
                    .put("namespace", "taku_phone").put("tool", "notebook_read_video")
                    .put("success", true).put("contentItems", content));
        }
        items.put(message("history-reply").put("text", HISTORY_TEXT));
        JSONObject thread = new JSONObject().put("id", IMAGE_HISTORY_THREAD).put("turns",
                new JSONArray().put(turn("image-turn", "completed").put("items", items)));
        return new JSONObject().put("thread", thread).put("model", "host-model")
                .put("wireExamples", new JSONArray()
                        .put(new JSONObject().put("image_url", INLINE_IMAGE))
                        .put(new JSONObject().put("image_url", new JSONObject().put("url", INLINE_IMAGE)))
                        .put(new JSONObject().put("imageUrl", EXTERNAL_IMAGE).put("url", NON_IMAGE_DATA))
                        .put(new JSONObject().put("text", INLINE_IMAGE)));
    }
    private static void runtime() throws Exception {
        String askMode = "";
        JSONObject owner=null;List<JSONObject> nativeStarts=new ArrayList<>();
        JSONObject goal = new JSONObject().put("goal", JSONObject.NULL);
        JSONObject starting = null;
        JSONArray interruptions = new JSONArray();
        int goalMutations = 0;
        try(BufferedReader input=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8))) {
            String line;
            while((line=input.readLine())!=null) {
                JSONObject request=new JSONObject(line);String method=request.optString("method");
                if(!request.has("id"))continue;
                if(method.isEmpty() && request.has("error")) continue; // a withdrawn card: the turn waits on
                if(method.isEmpty() && request.optInt("id")==ASK_ID && askMode.equals("sequential")) {
                    // Answered: the model asks its next question at once, in the same pump.
                    emit(ask(ASK_ID + 1, THREAD, "ask-turn", "Second question?"));
                    continue;
                }
                if(method.isEmpty() && (request.optInt("id")==ASK_ID || request.optInt("id")==ASK_ID + 1)) {
                    // The user's answer reached the turn: it finishes normally.
                    if(askMode.equals("child")) event("turn/completed", CHILD, "child-turn", null);
                    event("item/completed", THREAD, "ask-turn", message("asked-reply"));
                    event("turn/completed", THREAD, "ask-turn", null);
                    continue;
                }
                JSONObject params=request.optJSONObject("params");
                if(method.equals("turn/start")) {
                    String text=params.getJSONArray("input").getJSONObject(0).getString("text");
                    if (text.equals("owned:live")) {
                        emit(result(request, new JSONObject().put("turn", turn("live-turn", "inProgress"))));
                        event("turn/started", THREAD, "live-turn", null);
                        continue;
                    }
                    if (text.equals("owned:starting")) { starting = request; continue; }
                    if (text.startsWith("owned:ask")) {
                        // owned:ask, owned:ask-sequential, owned:ask-child, owned:ask-unrelated
                        askMode = text.equals("owned:ask") ? "single" : text.substring("owned:ask-".length());
                        emit(result(request, new JSONObject().put("turn", turn("ask-turn", "inProgress"))));
                        event("turn/started", THREAD, "ask-turn", null);
                        String asker = THREAD, askTurn = "ask-turn";
                        if (askMode.equals("child")) { asker = CHILD; askTurn = "child-turn"; }
                        if (askMode.equals("unrelated")) { asker = UNRELATED; askTurn = "other-turn"; }
                        if (!asker.equals(THREAD)) event("turn/started", asker, askTurn, null);
                        emit(ask(ASK_ID, asker, askTurn, "Which joint?"));
                        continue;
                    }
                    if (text.equals("owned:completed")) {
                        emit(result(request, new JSONObject().put("turn", turn("completed-turn", "inProgress"))));
                        event("turn/started", THREAD, "completed-turn", null);
                        event("item/completed", THREAD, "completed-turn", message("completed-reply"));
                        event("turn/completed", THREAD, "completed-turn", null);
                        continue;
                    }
                    if(text.startsWith("owned:"))owner=request;else nativeStarts.add(request);
                    if(owner==null||nativeStarts.size()!=3)continue;
                    for(int i=0;i<2;i++) {
                        JSONObject nativeStart=nativeStarts.get(i);String thread=nativeStart.getJSONObject("params").getString("threadId"),turn="foreign-"+i;
                        emit(result(nativeStart,new JSONObject().put("turn",turn(turn,"inProgress"))));
                        event("turn/started",thread,turn,null);event("item/completed",thread,turn,message(turn));
                    }
                    event("turn/started",THREAD,"owned-turn",null);
                    event("item/completed",THREAD,"owned-turn",message("owned-reply"));
                    if(owner.getJSONObject("params").getJSONArray("input").getJSONObject(0).getString("text").equals("owned:reject")) {
                        emit(new JSONObject().put("id",owner.getInt("id")).put("error",new JSONObject().put("code",-32600).put("message","rejected")));
                    } else emit(result(owner,new JSONObject().put("turn",turn("owned-turn","inProgress"))));
                    JSONObject late=nativeStarts.get(2);
                    emit(result(late,new JSONObject().put("turn",turn("late-foreign","inProgress"))));
                    event("turn/started",THREAD,"late-foreign",null);
                    event("item/completed",THREAD,"late-foreign",message("late-foreign"));
                    emit(new JSONObject().put("method","turn/completed").put("params",new JSONObject().put("threadId",THREAD).put("turn",turn("late-foreign","interrupted"))));
                    event("turn/completed",THREAD,"owned-turn",null);
                } else if(method.equals("account/read"))emit(result(request,new JSONObject().put("account",new JSONObject().put("type","host"))));
                else if(method.equals("model/list"))emit(result(request,new JSONObject().put("data",new JSONArray().put(new JSONObject().put("model","host-model").put("isDefault",true)))));
                else if (method.equals("thread/read") && params.optBoolean("includeTurns")
                        && IMAGE_HISTORY_THREAD.equals(params.optString("threadId"))) emit(result(request, imageHistory()));
                else if(method.equals("thread/resume")||method.equals("thread/read"))emit(result(request,new JSONObject().put("model","host-model").put("thread",threadMetadata(params.getString("threadId")))));
                else if (method.equals("thread/goal/get")) {
                    emit(result(request, goal));
                    if (starting != null) {
                        emit(result(starting, new JSONObject().put("turn", turn("starting-turn", "inProgress"))));
                        event("turn/started", THREAD, "starting-turn", null);
                        event("item/completed", THREAD, "starting-turn", message("starting-reply"));
                        event("turn/completed", THREAD, "starting-turn", null);
                        starting = null;
                    }
                }
                else if (method.equals("test/goal")) { goal = new JSONObject().put("goal", params.opt("goal") == null ? JSONObject.NULL : params.opt("goal")); emit(result(request, new JSONObject())); }
                else if (method.equals("test/goal-response")) { goal = params; emit(result(request, new JSONObject())); }
                else if (method.equals("thread/goal/set") || method.equals("thread/goal/clear")) {
                    goalMutations++; emit(result(request, new JSONObject()));
                } else if (method.equals("turn/interrupt")) {
                    interruptions.put(params);
                    emit(result(request, new JSONObject()));
                    emit(new JSONObject().put("method", "turn/completed").put("params", new JSONObject().put("threadId", params.getString("threadId"))
                            .put("turn", turn(params.getString("turnId"), "interrupted"))));
                } else if (method.equals("test/observed")) emit(result(request, new JSONObject().put("interruptions", interruptions).put("goalMutations", goalMutations)));
                else emit(result(request,new JSONObject()));
            }
        }
    }
    private static void ownership(String mode) throws Exception {
        File root=Files.createTempDirectory("codex-task-ownership-").toFile();TaskBroker.ROOT=root;
        File directory=new File(root,"101");directory.mkdirs();File info=new File(directory,"runtime-info.json");
        String prior=new JSONObject().put("taskId","101").put("threadId",OTHER).put("turnId","immutable-original").toString();
        if(mode.equals("conflict"))TaskBroker.write(info,prior);
        List<NativeBridge.Call> foreign=new ArrayList<>();List<String> replies=new ArrayList<>();
        HarnessContext.prepareHook=request->{
            if(!request.has("id"))return;
            for(String thread:List.of(OTHER,THREAD,THREAD)) {
                NativeBridge.Call call=new NativeBridge.Call("turn/start",new JSONObject().put("threadId",thread)
                        .put("input",new JSONArray().put(new JSONObject().put("type","text").put("text","foreign"))));
                check(NativeBridge.enqueue(call),"Foreign native start was not admitted");foreign.add(call);
            }
        };
        AgentViews.eventHook=event->{
            JSONObject params=event.optJSONObject("params");if(params==null||!event.optString("method").equals("item/completed"))return;
            String thread=params.getString("threadId"),turn=params.getString("turnId");
            if(thread.equals(OTHER)) {
                check(mode.equals("conflict")?Files.readString(info.toPath()).equals(prior):!info.exists(),"An unrelated native start rebound the active task before its own response");
                return;
            }
            check(mode.equals("success"),"A reply escaped without a successful immutable task binding");
            JSONObject association=new JSONObject(Files.readString(info.toPath()));
            check(association.getString("taskId").equals("101")&&association.getString("threadId").equals(THREAD)&&association.getString("turnId").equals("owned-turn"),"A reply became visible before the owning RPC persisted its exact task/thread/turn");
            replies.add(turn);
        };
        JSONObject request=new JSONObject().put("id","101").put("conversationId",THREAD).put("prompt","owned:"+mode)
                .put("panelUpdate",new JSONObject().put("originThreadId",THREAD));
        try {
            try {CodexAppServer.run(directory,request);check(mode.equals("success"),"A conflicting or rejected start unexpectedly completed");}
            catch(IOException failure) {
                check(!mode.equals("success"),"The owning start failed: "+failure.getMessage());
                if(mode.equals("conflict"))check(failure.getMessage().equals("SOURCE_CHANGED"),"Conflicting runtime association was not rejected");
            }
            if(mode.equals("success")) {
                check(foreign.size()==3&&foreign.stream().allMatch(call->call.result.isDone()),"The response interleaving did not exercise all native starts");
                check(replies.equals(List.of("foreign-1","owned-turn","late-foreign")),"Deferred replies lost their stream order");
                JSONObject association=new JSONObject(Files.readString(info.toPath()));
                check(association.getString("taskId").equals("101")&&association.getString("threadId").equals(THREAD)&&association.getString("turnId").equals("owned-turn"),"A later native response or same-thread notification replaced immutable task ownership");
                JSONObject manifest=new JSONObject(Files.readString(new File(directory,"panel-completion.json").toPath()));
                check(manifest.getString("taskId").equals("101")&&manifest.getString("threadId").equals(THREAD)&&manifest.getString("turnId").equals("owned-turn"),"Panel completion used a foreign turn");
                check(Files.readString(new File(directory,"done").toPath()).equals("completed"),"A foreign terminal turn completed the task");
            } else {
                check(replies.isEmpty(),"Rejected binding exposed buffered replies");
                check(mode.equals("conflict")?Files.readString(info.toPath()).equals(prior):!info.exists(),"Unowned start wrote task runtime information");
            }
        } finally {
            HarnessContext.prepareHook=null;AgentViews.eventHook=null;
            if(CodexAppServer.shared!=null)CodexAppServer.shared.close();CodexAppServer.shared=null;
            NativeBridge.inbox.clear();
        }
    }
    private interface Checked { void run() throws Exception; }
    private static void rejects(String code, Checked operation) throws Exception {
        try { operation.run(); }
        catch (IOException expected) {
            check(code.equals(expected.getMessage()), "Expected " + code + ", got " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected " + code);
    }
    private static JSONObject liveInput(String id, String text, String action) {
        return new JSONObject().put("op", "liveTask").put("action", action).put("threadId", THREAD).put("taskId", id)
                .put("requestId", "30000000-0000-4000-8000-000000000003").put("text", text);
    }
    private static JSONObject live(JSONObject input, NativeBridge.Call... following) throws Exception {
        NativeBridge.Call call = new NativeBridge.Call("taku/liveTask", input);
        check(NativeBridge.enqueue(call), "Live control was not admitted");
        for (NativeBridge.Call pending : following) check(NativeBridge.enqueue(pending), "Concurrent control was not admitted");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!call.result.isDone()) {
            if (System.nanoTime() > deadline) throw new AssertionError("Live control did not finish");
            CodexAppServer.shared.pump(10);
        }
        try { return call.result.get(); }
        catch (java.util.concurrent.ExecutionException failure) { throw (Exception) failure.getCause(); }
    }
    private static File publish(String id, String text, String permission) throws Exception {
        File directory = new File(new File(TaskBroker.ROOT, "tasks"), id); directory.mkdirs();
        JSONObject request = new JSONObject().put("id", id).put("conversationId", THREAD).put("prompt", text).put("permissionMode", permission);
        TaskBroker.write(new File(directory, "request.json"), request.toString());
        TaskBroker.state(directory, request, "queued", "");
        TaskBroker.write(new File(directory, "ready"), "1");
        return directory;
    }
    private static long millis(long value) { return java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(value); }
    /** The key of the pending card the runtime asked with [id]. */
    private static String waitForQuestion(int id) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            try (CleanupWork.Held held = NativeBridge.lock()) {
                for (JSONObject request : NativeBridge.requests.values()) if (request.optInt("id") == id) return request.getString("key");
            }
            Thread.sleep(5);
        }
        throw new AssertionError("Card " + id + " never became pending");
    }
    private static String state(File task) throws Exception { return new JSONObject(TaskBroker.read(new File(task, "state.json"))).getString("state"); }
    private interface User { void act() throws Exception; }
    /** Runs one task while [user] answers (or not) from another thread, as the GUI or Agent would. */
    private static String runAsking(String id, String prompt, User user) throws Exception {
        File task = publish(id, prompt, "full");
        String[] failure = {null};
        Thread answering = new Thread(() -> { try { user.act(); } catch (Throwable e) { failure[0] = String.valueOf(e); } });
        answering.start();
        CodexAppServer.run(task, new JSONObject(TaskBroker.read(new File(task, "request.json"))));
        answering.join(15_000);
        check(failure[0] == null, "User side failed: " + failure[0]);
        return state(task);
    }
    private static void resetQuestions() {
        NativeBridge.state.clear(); NativeBridge.requests.clear(); NativeBridge.phonePermissions.clear();
    }
    /**
     * Waiting for an answer does not spend the execution budget, for the task's own cards and its
     * sub-agents' cards alike; every card has its own deadline on a clock that counts sleep, and an
     * unanswered card ends the task as needs_user.
     */
    private static void questionBudget() throws Exception {
        TaskBroker.ROOT = Files.createTempDirectory("question-budget-").toFile();
        resetQuestions();
        long execution = CodexAppServer.executionLimitNanos, limit = QuestionClock.limitMs;
        java.util.function.LongSupplier realClock = QuestionClock.now;
        List<Integer> notices = new ArrayList<>();
        PhoneQuestionNotices.reset();
        PhoneQuestionNotices.executor = Runnable::run;
        PhoneQuestionNotices.send = () -> { try { java.util.Set<String> shown = PhoneQuestionNotices.keys(NativeBridge.pendingPhoneQuestions()); notices.add(shown.size()); return shown; } catch (Exception e) { throw new AssertionError(e); } };
        try {
            CodexAppServer.shared();
            PhoneQuestionNotices.check();

            // Own card, answered well after the execution budget would have run out.
            CodexAppServer.executionLimitNanos = millis(800); QuestionClock.limitMs = 20_000;
            String done = runAsking("301", "owned:ask", () -> {
                String key = waitForQuestion(ASK_ID);
                JSONObject pending = NativeBridge.pendingPhoneQuestions().getJSONArray("requests").getJSONObject(0);
                check(pending.getLong("answerBy") - pending.getLong("askedAt") == 20_000, "answerBy is askedAt plus the card limit: " + pending);
                Thread.sleep(2_000);
                NativeBridge.respond(key, new JSONObject().put("optionIndex", 1));
            });
            check(done.equals("completed"), "Time spent waiting for the answer counted against execution: " + done);
            CodexAppServer.tick();
            check(notices.equals(List.of(0, 1, 0)), "Question notices were not posted and withdrawn: " + notices);

            // R1-M1: two cards back to back, each answered inside its own limit, together past it.
            resetQuestions();
            CodexAppServer.executionLimitNanos = millis(60_000); QuestionClock.limitMs = 1_400;
            done = runAsking("302", "owned:ask-sequential", () -> {
                String first = waitForQuestion(ASK_ID);
                Thread.sleep(900);
                NativeBridge.respond(first, new JSONObject().put("optionIndex", 0));
                String second = waitForQuestion(ASK_ID + 1);
                Thread.sleep(900);
                NativeBridge.respond(second, new JSONObject().put("optionIndex", 0));
            });
            check(done.equals("completed"), "The second card inherited the first card's deadline: " + done);

            // R1-M2: the task waits on its sub-agent's card; the budget pauses for it too.
            resetQuestions();
            CodexAppServer.executionLimitNanos = millis(800); QuestionClock.limitMs = 20_000;
            done = runAsking("303", "owned:ask-child", () -> {
                String key = waitForQuestion(ASK_ID);
                Thread.sleep(2_000);
                NativeBridge.respond(key, new JSONObject().put("optionIndex", 0));
            });
            check(done.equals("completed"), "A sub-agent's card did not pause the task: " + done);

            // R1-M2: an unanswered sub-agent card ends the task as needs_user and is withdrawn.
            resetQuestions();
            CodexAppServer.executionLimitNanos = millis(60_000); QuestionClock.limitMs = 600;
            done = runAsking("304", "owned:ask-child", () -> waitForQuestion(ASK_ID));
            check(done.equals("needs_user"), "An expired sub-agent card did not end the task as needs_user: " + done);
            check(NativeBridge.pendingQuestions().isEmpty(), "The expired sub-agent card is still pending");

            // R1-M2: a card from an unrelated session never pauses this task.
            resetQuestions();
            CodexAppServer.executionLimitNanos = millis(800); QuestionClock.limitMs = 60_000;
            done = runAsking("305", "owned:ask-unrelated", () -> waitForQuestion(ASK_ID));
            check(done.equals("failed"), "Another session's card paused this task's budget: " + done);
            check(NativeBridge.pendingQuestions().size() == 1, "The unrelated card was taken away from its own session");

            // An own card nobody answers: needs_user, not a timeout, and its notice is withdrawn.
            resetQuestions();
            CodexAppServer.tick();
            notices.clear();
            CodexAppServer.executionLimitNanos = millis(60_000); QuestionClock.limitMs = 600;
            long started = System.nanoTime();
            done = runAsking("306", "owned:ask", () -> waitForQuestion(ASK_ID));
            check(done.equals("needs_user"), "An unanswered card did not end as needs_user: " + done);
            check(System.nanoTime() - started < java.util.concurrent.TimeUnit.SECONDS.toNanos(10), "The card limit did not stop the turn promptly");
            check(NativeBridge.requests.isEmpty(), "The expired card is still pending");
            CodexAppServer.tick();
            check(notices.equals(List.of(1, 0)), "An expired card's notice was not withdrawn: " + notices);

            // R1-M4: the device slept. Awake time barely moves, elapsed time passes the limit: the card
            // expires on waking, and a late answer is refused.
            resetQuestions();
            java.util.concurrent.atomic.AtomicLong elapsed = new java.util.concurrent.atomic.AtomicLong(1_000_000);
            QuestionClock.now = elapsed::get;
            CodexAppServer.executionLimitNanos = millis(60_000); QuestionClock.limitMs = java.util.concurrent.TimeUnit.MINUTES.toMillis(30);
            started = System.nanoTime();
            done = runAsking("307", "owned:ask", () -> {
                String key = waitForQuestion(ASK_ID);
                elapsed.addAndGet(java.util.concurrent.TimeUnit.MINUTES.toMillis(31));
                try { NativeBridge.respond(key, new JSONObject().put("optionIndex", 0)); throw new AssertionError("An answer after the deadline was accepted"); }
                catch (IOException refused) { /* expired, or already withdrawn */ }
            });
            check(done.equals("needs_user"), "A card past its deadline across sleep did not expire: " + done);
            check(System.nanoTime() - started < java.util.concurrent.TimeUnit.SECONDS.toNanos(10), "Sleep time was not counted toward the card");
            QuestionClock.now = realClock;

            // R1-M3: a failed notice is sent again, with backoff, though the card set does not change.
            resetQuestions();
            PhoneQuestionNotices.reset();
            java.util.concurrent.atomic.AtomicLong noticeClock = new java.util.concurrent.atomic.AtomicLong(0);
            PhoneQuestionNotices.clock = noticeClock::get;
            List<Boolean> attempts = new ArrayList<>();
            PhoneQuestionNotices.send = () -> {
                boolean ok = attempts.size() >= 2; attempts.add(ok);
                try { return ok ? PhoneQuestionNotices.keys(NativeBridge.pendingPhoneQuestions()) : null; } catch (Exception e) { throw new AssertionError(e); }
            };
            NativeBridge.state.put(THREAD, new JSONObject().put("activeTurnId", "ask-turn"));
            String key = "60000000-0000-4000-8000-000000000006";
            NativeBridge.requests.put(key, new JSONObject().put("key", key).put("id", 1).put("method", "phone/askUser").put("deadline", Long.MAX_VALUE)
                    .put("params", new JSONObject().put("threadId", THREAD).put("turnId", "ask-turn")
                            .put("arguments", new JSONObject().put("question", "Which joint?").put("options", new JSONArray().put("A")))));
            PhoneQuestionNotices.check();
            for (int i = 0; i < 50; i++) PhoneQuestionNotices.check();
            check(attempts.equals(List.of(false)), "A failed notice was retried without waiting: " + attempts);
            noticeClock.set(PhoneQuestionNotices.FIRST_RETRY_MS);
            PhoneQuestionNotices.check();
            check(attempts.equals(List.of(false, false)), "A failed notice was not retried after 1 s: " + attempts);
            noticeClock.set(PhoneQuestionNotices.FIRST_RETRY_MS + 1_000);
            PhoneQuestionNotices.check();
            check(attempts.size() == 2, "The second retry did not back off to 2 s: " + attempts);
            noticeClock.set(PhoneQuestionNotices.FIRST_RETRY_MS + 2_000);
            PhoneQuestionNotices.check();
            for (int i = 0; i < 50; i++) PhoneQuestionNotices.check();
            check(attempts.equals(List.of(false, false, true)), "Delivery did not recover, or repeated after success: " + attempts);
            NativeBridge.requests.clear();
            PhoneQuestionNotices.check();
            check(attempts.size() == 4, "Withdrawing the card did not notify again: " + attempts);

            // R2-M1: the receipt is what the app read, not the broker's snapshot. The broker sent an
            // empty set, the app read a newer card and showed it, then the card was answered: the
            // set is empty again but the app still shows the card, so it is sent again.
            PhoneQuestionNotices.reset(); noticeClock.set(0);
            List<java.util.Set<String>> receipts = new ArrayList<>(List.of(java.util.Set.of(key), java.util.Set.of()));
            List<String> sent = new ArrayList<>();
            PhoneQuestionNotices.send = () -> { sent.add("sent"); return receipts.remove(0); };
            PhoneQuestionNotices.check();
            for (int i = 0; i < 100; i++) PhoneQuestionNotices.check();
            check(sent.size() == 2, "The app was left showing an answered card: " + sent.size() + " sends");
            for (int i = 0; i < 100; i++) PhoneQuestionNotices.check();
            check(sent.size() == 2, "Notices repeated after the app confirmed the current set");

            // R2-M1: the app showed a card but its receipt was lost; the card is then answered, back to
            // the last confirmed set. The app's state is unknown, so it is sent again after the backoff.
            PhoneQuestionNotices.reset(); noticeClock.set(0); sent.clear();
            receipts.clear(); receipts.add(java.util.Set.of()); receipts.add(null); receipts.add(java.util.Set.of());
            PhoneQuestionNotices.check();
            NativeBridge.requests.put(key, new JSONObject().put("key", key).put("id", 1).put("method", "phone/askUser").put("deadline", Long.MAX_VALUE)
                    .put("params", new JSONObject().put("threadId", THREAD).put("turnId", "ask-turn")
                            .put("arguments", new JSONObject().put("question", "Which joint?").put("options", new JSONArray().put("A")))));
            PhoneQuestionNotices.check();
            NativeBridge.requests.clear();
            for (int i = 0; i < 100; i++) PhoneQuestionNotices.check();
            check(sent.size() == 2, "A failed receipt was retried before the backoff: " + sent.size());
            noticeClock.set(PhoneQuestionNotices.FIRST_RETRY_MS);
            for (int i = 0; i < 100; i++) PhoneQuestionNotices.check();
            check(sent.size() == 3 && receipts.isEmpty(), "An unconfirmed notice was not repaired once the card set went back: " + sent.size());

            String receipt = "Broadcasting: Intent { act=org.agentos.assistant.QUESTIONS_CHANGED }\nBroadcast completed: result=-1, data=\"keys:" + key + "\"\n";
            check(java.util.Set.of(key).equals(PhoneQuestionNotices.receipt(receipt)), "Receipt keys were not read: " + receipt);
            check(PhoneQuestionNotices.receipt("Broadcast completed: result=-1, data=\"keys:\"").isEmpty(), "An empty receipt is not an empty set");
            check(PhoneQuestionNotices.receipt("Broadcast completed: result=0") == null, "A broadcast nobody reconciled counted as delivered");
        } finally {
            CodexAppServer.executionLimitNanos = execution; QuestionClock.limitMs = limit; QuestionClock.now = realClock;
            PhoneQuestionNotices.reset(); PhoneQuestionNotices.send = () -> new java.util.TreeSet<>();
            PhoneQuestionNotices.clock = () -> java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
            if (CodexAppServer.shared != null) CodexAppServer.shared.close(); CodexAppServer.shared = null;
            NativeBridge.inbox.clear(); resetQuestions();
        }
    }
    private static void liveTaskControl(String action) throws Exception {
        TaskBroker.ROOT = Files.createTempDirectory("live-task-control-").toFile();
        NativeBridge.state.clear(); NativeBridge.requests.clear(); NativeBridge.phonePermissions.clear();
        try {
            CodexAppServer server = CodexAppServer.shared();
            File queued = publish("201", "Queued query", "readOnly");
            JSONObject read = liveInput("201", "Queued query", "read"), control = liveInput("201", "Queued query", action);
            JSONObject queuedState = live(read);
            check(!queuedState.getBoolean("terminal") && !queuedState.has("turnId") && !new File(queued, "cancel").exists(), "Reading queued work changed it");
            rejects("LIVE_TASK_MISMATCH", () -> live(new JSONObject(read.toString()).put("threadId", OTHER)));
            rejects("LIVE_TASK_MISMATCH", () -> live(new JSONObject(control.toString()).put("threadId", OTHER)));
            rejects("LIVE_TASK_MISMATCH", () -> live(new JSONObject(control.toString()).put("text", "Changed query")));
            NativeBridge.state.put(THREAD, new JSONObject().put("activeTurnId", "unrelated"));
            rejects("TURN_CHANGED", () -> live(control));
            check(!new File(queued, "cancel").exists(), "Live cancellation affected unrelated active work");
            NativeBridge.state.clear();
            server.call("test/goal", new JSONObject().put("goal", new JSONObject().put("status", "active")));
            rejects("LIVE_GOAL_ACTIVE", () -> live(control));
            check(!new File(queued, "cancel").exists(), "An authoritative active goal was changed");
            NativeBridge.Call outer = new NativeBridge.Call("taku/liveTask", control), nested = new NativeBridge.Call("taku/liveTask", read);
            boolean[] overlapped = {false};
            nested.result.whenComplete((value, failure) -> overlapped[0] = !outer.result.isDone());
            check(NativeBridge.enqueue(outer) && NativeBridge.enqueue(nested), "Live controls were not admitted");
            long drained = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (!outer.result.isDone() || !nested.result.isDone()) {
                if (System.nanoTime() > drained) throw new AssertionError("Queued live controls did not finish");
                server.pump(10);
            }
            check(!overlapped[0], "An inbox call ran inside another live control's blocking goal read");
            rejects("LIVE_GOAL_ACTIVE", () -> {
                try { outer.result.get(); }
                catch (java.util.concurrent.ExecutionException failure) { throw (Exception) failure.getCause(); }
            });
            for (JSONObject unconfirmed : new JSONObject[]{new JSONObject(), new JSONObject().put("goal", new JSONObject()),
                    new JSONObject().put("goal", 7), new JSONObject().put("goal", new JSONObject().put("status", " ")),
                    new JSONObject().put("goal", new JSONObject().put("status", "unknown"))}) {
                server.call("test/goal-response", unconfirmed);
                rejects("LIVE_GOAL_UNCONFIRMED", () -> live(control));
                check(!new File(queued, "cancel").exists(), "An unconfirmed goal allowed cancellation");
            }
            server.call("test/goal", new JSONObject());
            for (String method : new String[]{"thread/goal/set", "thread/goal/clear"}) {
                NativeBridge.Call mutation = new NativeBridge.Call(method, new JSONObject().put("threadId", THREAD).put("status", "paused"));
                rejects("LIVE_GOAL_UNCONFIRMED", () -> live(control, mutation));
                server.call("test/observed", new JSONObject());
                check(mutation.result.isDone() && !new File(queued, "cancel").exists(), "An in-flight goal change allowed cancellation");
            }
            File unrestricted = publish("202", "Unrestricted query", "full");
            rejects("LIVE_TASK_NOT_READ_ONLY", () -> live(liveInput("202", "Unrestricted query", "replace")));
            if (action.equals("cancel")) {
                JSONObject cancelled = live(liveInput("202", "Unrestricted query", "cancel"));
                check(cancelled.getBoolean("cancellationRequested") && !cancelled.getBoolean("terminal"), "Explicit cancellation required read-only permission");
                CodexAppServer.run(unrestricted, new JSONObject(TaskBroker.read(new File(unrestricted, "request.json"))));
                check(live(liveInput("202", "Unrestricted query", "cancel")).getString("state").equals("cancelled"), "Repeated cancellation lost the terminal state");
            }
            JSONObject cancellation = live(control);
            check(cancellation.getBoolean("cancellationRequested") && !cancellation.getBoolean("terminal") && new File(queued, "cancel").isFile(), "Queued cancellation was reported as completion");
            check(live(control).getBoolean("cancellationRequested"), "Repeated queued cancellation lost its receipt");
            CodexAppServer.run(queued, new JSONObject(TaskBroker.read(new File(queued, "request.json"))));
            check(live(read).getBoolean("terminal") && live(read).getString("state").equals("cancelled"), "Queued cancellation never reached its actual terminal record");
            File startingTask = publish("204", "owned:starting", "readOnly");
            NativeBridge.Call startingControl = new NativeBridge.Call("taku/liveTask", liveInput("204", "owned:starting", action));
            HarnessContext.prepareHook = request -> {
                if (request.optString("id").equals("204")) check(NativeBridge.enqueue(startingControl), "Startup control was not admitted");
            };
            CodexAppServer.run(startingTask, new JSONObject(TaskBroker.read(new File(startingTask, "request.json"))));
            HarnessContext.prepareHook = null;
            rejects("LIVE_TASK_STARTING", () -> {
                try { startingControl.result.get(); }
                catch (java.util.concurrent.ExecutionException failure) { throw (Exception) failure.getCause(); }
            });
            check(!new File(startingTask, "cancel").exists() && TaskBroker.read(new File(startingTask, "done")).equals("completed"), "Unbound startup cancellation affected the running turn");
            File running = publish("203", "owned:live", action.equals("cancel") ? "full" : "readOnly");
            AgentViews.eventHook = event -> {
                if (!event.optString("method").equals("turn/started")) return;
                JSONObject params = event.getJSONObject("params");
                if (!params.getJSONObject("turn").getString("id").equals("live-turn")) return;
                JSONObject query = liveInput("203", "owned:live", "read"), stop = liveInput("203", "owned:live", action);
                check(live(query).getString("turnId").equals("live-turn"), "Live read lost the exact owning turn");
                // Real-time execution progress from active turn items, plan and non-secret pending questions.
                AgentViews.threads.put(THREAD, new JSONObject().put("id", THREAD).put("turns", new JSONArray().put(
                        new JSONObject().put("id", "live-turn").put("status", "inProgress").put("items", new JSONArray()
                                .put(new JSONObject().put("id", "u1").put("type", "userMessage").put("text", "Open Xiaohongshu"))
                                .put(new JSONObject().put("id", "s1").put("type", "dynamicToolCall").put("tool", "taku_phone.open_app")
                                        .put("arguments", new JSONObject().put("app", "小红书")).put("status", "inProgress"))
                                .put(new JSONObject().put("id", "m1").put("type", "agentMessage").put("phase", "commentary")
                                        .put("text", "Launching Xiaohongshu now"))))));
                NativeBridge.state.get(THREAD).put("plan", new JSONObject().put("plan", new JSONArray()
                        .put(new JSONObject().put("step", "Launch Xiaohongshu").put("status", "in_progress"))
                        .put(new JSONObject().put("step", "Confirm home feed").put("status", "pending"))));
                JSONObject runningProgress = live(query);
                check(runningProgress.getInt("stepCount") == 1
                        && runningProgress.getString("progress").contains("Opening 小红书")
                        && runningProgress.getString("progress").contains("Plan 1/2: Launch Xiaohongshu")
                        && runningProgress.getString("progress").contains("Launching Xiaohongshu now"),
                        "Live read omitted real-time step/plan/note progress: " + runningProgress);
                NativeBridge.requests.put("foreign", new JSONObject().put("params", new JSONObject().put("threadId", THREAD).put("turnId", "other-turn")));
                check(!live(query).getBoolean("needsUser"), "An unrelated pending request leaked into the owned task");
                NativeBridge.requests.put("owned", new JSONObject().put("key", "owned-question-1").put("params", new JSONObject().put("threadId", THREAD).put("turnId", "live-turn")
                        .put("arguments", new JSONObject().put("question", "Choose an account"))));
                JSONObject askSnapshot = live(query);
                check(askSnapshot.getBoolean("needsUser") && askSnapshot.getString("progress").contains("Choose an account"),
                        "Owned non-secret question was omitted from progress: " + askSnapshot);
                // CON-373 R5-M4: each pending question carries its identity so Live Talk announces it once.
                check("owned-question-1".equals(askSnapshot.optString("pendingKey")), "Pending question identity missing: " + askSnapshot);
                NativeBridge.requests.put("owned", new JSONObject().put("params", new JSONObject().put("threadId", THREAD).put("turnId", "live-turn")
                        .put("arguments", new JSONObject().put("question", "Enter banking PIN").put("isSecret", true))));
                JSONObject secretSnapshot = live(query);
                check(secretSnapshot.getBoolean("needsUser") && !secretSnapshot.getString("progress").contains("banking PIN"),
                        "Secret question leaked into live progress: " + secretSnapshot);
                NativeBridge.requests.clear();
                AgentViews.threads.remove(THREAD);
                NativeBridge.state.get(THREAD).remove("plan");
                File info = new File(running, "runtime-info.json");
                String binding = TaskBroker.read(info);
                TaskBroker.write(info, new JSONObject(binding).put("turnId", "foreign-turn").toString());
                rejects("LIVE_TASK_MISMATCH", () -> live(query));
                rejects("LIVE_TASK_MISMATCH", () -> live(stop));
                TaskBroker.write(info, binding);
                NativeBridge.state.get(THREAD).put("activeTurnId", "unrelated");
                rejects("TURN_CHANGED", () -> live(stop));
                NativeBridge.state.get(THREAD).put("activeTurnId", "live-turn");
                NativeBridge.phonePermissions.put(THREAD, "full");
                rejects("LIVE_TASK_NOT_READ_ONLY", () -> live(liveInput("203", "owned:live", "replace")));
                if (action.equals("replace")) NativeBridge.phonePermissions.put(THREAD, "readOnly");
                NativeBridge.state.get(THREAD).put("goal", new JSONObject().put("status", "active"));
                rejects("LIVE_GOAL_ACTIVE", () -> live(stop));
                NativeBridge.state.get(THREAD).remove("goal");
                check(server.call("test/observed", new JSONObject()).getJSONArray("interruptions").length() == 0, "A rejected live cancellation interrupted work");
                JSONObject stopped = live(stop);
                check(stopped.getBoolean("cancellationRequested") && !stopped.getBoolean("terminal"), "Interruption receipt claimed terminal completion");
            };
            CodexAppServer.run(running, new JSONObject(TaskBroker.read(new File(running, "request.json"))));
            AgentViews.eventHook = null;
            JSONObject stopped = live(liveInput("203", "owned:live", "read"));
            check(stopped.getBoolean("terminal") && stopped.getString("state").equals("cancelled")
                    && stopped.getString("turnId").equals("live-turn") && !stopped.has("reply") && !stopped.has("progress"),
                    "Cancelled work exposed a completion reply or stale progress");
            check(!new File(running, "cancel").exists(), "Running cancellation armed the ordinary queued-cancel path");
            JSONObject observed = server.call("test/observed", new JSONObject());
            JSONArray interruptions = observed.getJSONArray("interruptions");
            check(interruptions.length() == 1 && interruptions.getJSONObject(0).getString("threadId").equals(THREAD)
                    && interruptions.getJSONObject(0).getString("turnId").equals("live-turn") && observed.getInt("goalMutations") == 2,
                    "Live cancellation changed a goal or interrupted another turn");
            TaskBroker.state(running, new JSONObject().put("id", "203"), "completed", "");
            TaskBroker.write(new File(running, "done"), "completed");
            TaskBroker.write(new File(running, "result.txt"), "a".repeat(3999) + "\uD83D\uDE00" + "latest");
            JSONObject completed = live(liveInput("203", "owned:live", "read"));
            check(completed.getString("reply").equals("a".repeat(3999)) && completed.getBoolean("replyTruncated"), "Bounded final reply split a surrogate or leaked excess content");
            TaskBroker.write(new File(running, "done"), "cancelled");
            rejects("LIVE_TASK_MISMATCH", () -> live(liveInput("203", "owned:live", "read")));
            File finished = publish("205", "owned:completed", action.equals("cancel") ? "full" : "readOnly");
            CodexAppServer.run(finished, new JSONObject(TaskBroker.read(new File(finished, "request.json"))));
            JSONObject finishedControl = liveInput("205", "owned:completed", action);
            NativeBridge.state.put(THREAD, new JSONObject().put("activeTurnId", "new-unrelated-turn")
                    .put("goal", new JSONObject().put("status", "active")));
            JSONObject before = live(liveInput("205", "owned:completed", "read"));
            String current = NativeBridge.state.get(THREAD).toString();
            String terminal = TaskBroker.read(new File(finished, "done"));
            String reply = TaskBroker.read(new File(finished, "result.txt"));
            server.call("test/goal", new JSONObject().put("goal", new JSONObject().put("status", "active")));
            JSONObject completedControl = live(finishedControl);
            check(completedControl.similar(before) && completedControl.getBoolean("terminal")
                    && completedControl.getString("state").equals("completed") && !completedControl.getBoolean("cancellationRequested")
                    && completedControl.getString("reply").equals("Completed reply"), "Cancellation replaced a completed outcome");
            server.call("test/goal-response", new JSONObject());
            check(live(finishedControl).similar(before), "Repeated terminal cancellation depended on goal confirmation");
            check(!new File(finished, "cancel").exists() && TaskBroker.read(new File(finished, "done")).equals(terminal)
                    && TaskBroker.read(new File(finished, "result.txt")).equals(reply)
                    && NativeBridge.state.get(THREAD).toString().equals(current), "Terminal cancellation mutated task or conversation state");
            check(server.call("test/observed", new JSONObject()).similar(observed), "Terminal cancellation interrupted a turn or changed a goal");
        } finally {
            HarnessContext.prepareHook = null; AgentViews.eventHook = null;
            if (CodexAppServer.shared != null) CodexAppServer.shared.close(); CodexAppServer.shared = null;
            NativeBridge.inbox.clear(); NativeBridge.requests.clear(); NativeBridge.state.clear(); NativeBridge.phonePermissions.clear();
        }
    }
    private static void readingImageHistoryKeepsTheStdioConnection() throws Exception {
        try (CodexAppServer server = new CodexAppServer(new File("/dev/null"), event -> {})) {
            JSONObject response = server.call("thread/read", new JSONObject()
                    .put("threadId", IMAGE_HISTORY_THREAD).put("includeTurns", true));
            JSONObject thread = response.getJSONObject("thread");
            JSONObject turn = thread.getJSONArray("turns").getJSONObject(0);
            check(thread.getString("id").equals(IMAGE_HISTORY_THREAD) && turn.getString("id").equals("image-turn")
                    && turn.getString("status").equals("completed"), "large history retains thread and turn metadata");
            JSONArray items = turn.getJSONArray("items");
            check(items.length() == 3, "large history retains all item positions");
            for (int i = 0; i < 2; i++) {
                JSONObject item = items.getJSONObject(i);
                check(item.getString("type").equals("dynamicToolCall") && item.getString("id").equals("notebook-" + i)
                        && item.getString("namespace").equals("taku_phone")
                        && item.getString("tool").equals("notebook_read_video") && item.getBoolean("success"),
                        "large history retains notebook call identity");
                JSONArray content = item.getJSONArray("contentItems");
                JSONObject receipt = new JSONObject(content.getJSONObject(0).getString("text"));
                check(content.getJSONObject(0).getString("type").equals("inputText")
                        && receipt.getString("schema").equals("taku.notebook.video/1")
                        && receipt.getString("postId").equals("700" + i), "large history retains notebook receipt text");
                check(content.length() == 3, "large history retains the position of both contact sheets");
                for (int j = 1; j < 3; j++) {
                    JSONObject image = content.getJSONObject(j);
                    check(image.getString("type").equals("inputImage") && image.getString("imageUrl").isEmpty(),
                            "image payload is omitted without removing the native image block");
                }
            }
            check(items.getJSONObject(2).getString("text").equals(HISTORY_TEXT),
                    "quoted field names inside text, line escapes and ordinary Unicode survive unchanged");
            JSONArray examples = response.getJSONArray("wireExamples");
            check(examples.getJSONObject(0).getString("image_url").isEmpty()
                    && examples.getJSONObject(1).getJSONObject("image_url").getString("url").isEmpty(),
                    "inline image URL aliases also omit image data");
            check(examples.getJSONObject(2).getString("imageUrl").equals(EXTERNAL_IMAGE)
                    && examples.getJSONObject(2).getString("url").equals(NON_IMAGE_DATA)
                    && examples.getJSONObject(3).getString("text").equals(INLINE_IMAGE),
                    "external URLs, non-image URLs and literal data-shaped text stay intact");
            JSONObject next = server.call("model/list", new JSONObject());
            check(next.getJSONArray("data").getJSONObject(0).getString("model").equals("host-model"),
                    "the same app-server connection handles the next RPC");
        }
    }
    public static void main(String[] args) throws Exception {
        if(args.length>0&&args[0].equals("runtime")){runtime();return;}
        PhoneQuestionNotices.send=()->new java.util.TreeSet<>();
        ownership("success");ownership("conflict");ownership("reject");
        liveTaskControl("replace");
        liveTaskControl("cancel");
        readingImageHistoryKeepsTheStdioConnection();
        questionBudget();
        System.out.println("CodexTaskOwnershipTest: "+checks+" ownership assertions passed");
    }
}

final class TaskBroker {
    static final String HISTORY_UNSYNCED = " History has not fully synchronized. Reopen the conversation to refresh.";
    static final String HARNESS_INCOMPLETE = " Some Harness receipts have not been saved; native execution results are unchanged.";
    static File ROOT=new File(System.getProperty("java.io.tmpdir"),"unused-task-broker");
    static String read(File file) throws IOException {return Files.readString(file.toPath());}
    static void write(File file,String value) throws IOException {
        file.getParentFile().mkdirs();File temporary=new File(file.getPath()+".tmp");
        Files.writeString(temporary.toPath(),value);
        Files.move(temporary.toPath(),file.toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
    }
    static void state(File directory,JSONObject request,String state,String message) throws IOException {write(new File(directory,"state.json"),new JSONObject().put("id",request.getString("id")).put("state",state).toString());}
    /** Production also publishes a `subagent` event; the bus is outside this test. */
    static void finish(File directory,String outcome) throws IOException {write(new File(directory,"done"),outcome);}
    static String command(String... command) {throw new AssertionError("Device commands are outside this host test");}
    static void controls() {}
}
