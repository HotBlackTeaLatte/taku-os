package org.agentos.lab;

import java.io.IOException;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.*;

import static org.agentos.lab.DedicatedScreensTest.*;

/** Spec 3/5: real grants and delayed await, controlled cleanup failures, existing host fixtures. */
public final class DedicatedScreensLifecycleTest {
    static void resetPolicy() throws Exception {
        WorkspacePolicy.store = new WorkspacePolicy.Store(
                Files.createTempDirectory("dedicated-lifecycle").resolve("policy.json").toFile());
    }
    static Object field(Object object, String name) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    // Construct only the delay between grantReady and await. Both execute production code;
    // this is not a reproduction of Android/tool-thread scheduling.
    static Object deferredGrant(Rig rig, String pkg) throws Exception {
        Class<?> type = Class.forName("org.agentos.lab.DedicatedScreens$Ticket");
        Constructor<?> constructor = type.getDeclaredConstructor(String.class, Map.class, String.class);
        constructor.setAccessible(true);
        Object ticket = constructor.newInstance(session(1), apps(pkg), "delayed request");
        Field screen = type.getDeclaredField("screen");
        screen.setAccessible(true);
        JSONObject row = rig.screens.list(session(1)).getJSONObject(0);
        screen.set(ticket, rig.screens.exact(session(1), row.getString("screenKey"), row.getString("generation")));
        Method grant = DedicatedScreens.class.getDeclaredMethod("grantReady");
        grant.setAccessible(true);
        try (CleanupWork.Held ledgerHeld = rig.screens.lock()) {
            @SuppressWarnings("unchecked")
            List<Object> waiting = (List<Object>) field(rig.screens, "waiting");
            waiting.add(ticket);
            grant.invoke(rig.screens);
        }
        check((boolean) field(ticket, "granted"), "deferred ticket was granted by grantReady");
        return ticket;
    }

    static void cancel(Rig rig, Object ticket) throws Exception {
        Method await = DedicatedScreens.class.getDeclaredMethod("await", ticket.getClass());
        await.setAccessible(true);
        Thread.currentThread().interrupt();
        try {
            await.invoke(rig.screens, ticket);
            throw new AssertionError("interrupted await returned success");
        } catch (InvocationTargetException error) {
            if (!(error.getCause() instanceof InterruptedException)) throw error;
        } finally {
            Thread.interrupted();
        }
        check((boolean) field(ticket, "withdrawn"), "late ticket is withdrawn even when its occupancy expired");
        check(((List<?>) field(rig.screens, "waiting")).isEmpty(), "withdraw leaves no ticket in the waiting room");
    }

    static void spec3() throws Exception {
        for (int next : new int[] {1, 2}) {
            Rig rig = new Rig();
            JSONObject first = rig.request(1, "old turn", "com.base");
            Object ticket = deferredGrant(rig, "com.clock");
            Object screen = field(ticket, "screen");
            rig.screens.turnEnded(session(1)).join(5_000);
            JSONObject second = rig.request(next, "next turn", "com.clock");
            check(first.getString("screenKey").equals(second.getString("screenKey")), "next turn reuses the physical screen");
            cancel(rig, ticket);
            check(holder(rig, "com.clock").equals(next == 1 ? "001" : "002"),
                    "Spec 3: late await must preserve the new occupancy, including the same session");
            check(field(ticket, "occupancy") != field(screen, "occupancy"), "idle reuse renews occupancy");
        }

        Rig current = new Rig();
        current.request(1, "current turn", "com.base");
        Object append = deferredGrant(current, "com.clock");
        Object screen = field(append, "screen");
        Object occupancy = field(screen, "occupancy");
        check(occupancy != null && occupancy == field(append, "occupancy"), "new screen and grant share one occupancy");
        cancel(current, append);
        check(holder(current, "com.base").equals("001") && app(current, "com.clock") == null,
                "current-occupancy cancellation removes only this grant");
        current.screens.release(session(1), List.of("com.base"));
        check(field(screen, "occupancy") == occupancy, "partial/last App release preserves occupancy");
        WorkspacePolicy.configure(new JSONObject().put("maxActiveScreens", 1));
        try {
            current.clock.advance(DedicatedScreens.HOLD_MS);
            current.request(2, "reclaimed", "com.clock");
            check(field(screen, "occupancy") != occupancy, "30-second reclaim renews occupancy");
            cancel(current, append);
            check(holder(current, "com.clock").equals("002"), "expired grant cannot undo a reclaimed screen's grant");
        } finally {
            resetPolicy();
        }

        for (String ending : List.of("turn", "archive", "close", "lost", "codex")) {
            Rig rig = new Rig();
            JSONObject got = rig.request(1, "lifecycle", "com.base");
            Object ticket = deferredGrant(rig, "com.clock");
            PhoneExecutionScreens.Lease lease = (PhoneExecutionScreens.Lease) field(ticket, "screen");
            if (ending.equals("turn") || ending.equals("archive")) {
                lease.inputLock().lock();
                Thread release;
                try {
                    release = ending.equals("archive") ? rig.screens.sessionGone(session(1))
                            : rig.screens.turnEnded(session(1));
                    awaitParked(release);
                    check(field(lease, "occupancy") == null, "leave invalidates occupancy before cleanup");
                    cancel(rig, ticket);
                    check(holder(rig, "com.clock").equals("001"), "old ticket cannot release Apps still awaiting cleanup");
                    check(rig.screens.turnEnded(session(1)) == null, "another turn end skips the release already in flight");
                } finally {
                    lease.inputLock().unlock();
                }
                release.join(5_000);
            } else if (ending.equals("close")) {
                rig.screens.close(session(1), got.getString("screenKey"), got.getString("generation"), null);
            } else if (ending.equals("lost")) {
                rig.host.unplug(got.getString("screenKey"));
                rejects("SCREEN_LOST", () -> rig.screens.withScreen(session(1), DedicatedScreens.Use.LOOK,
                        null, s -> rig.host.status(s.screenKey)));
            } else {
                rig.screens.codexGone().join(5_000);
            }
            check(field(lease, "occupancy") == null, ending + " invalidates occupancy");
        }

        Rig paused = new Rig();
        paused.request(1, "borrowed", "com.clock");
        String[] keys = lease(paused, 1);
        Object borrowed = paused.screens.exact(session(1), keys[0], keys[1]);
        Object original = field(borrowed, "occupancy");
        for (String owner : List.of("paused", "user", "agent")) {
            paused.screens.beginPause(session(1), keys[0], keys[1]);
            JSONObject pausing = paused.screens.list().getJSONObject(0);
            check(pausing.getString("status").equals("stopping") && pausing.getBoolean("homePreviewEligible"),
                    "Home keeps the screen during pause and takeover");
            JSONObject controlled = paused.screens.finishControl(session(1), keys[0], keys[1], owner);
            check(controlled.getBoolean("homePreviewEligible"), owner + " keeps the screen on Home");
            check(field(borrowed, "occupancy") == original, owner + " retains occupancy");
        }

        Object unmarked = deferredGrant(paused, "com.base");
        Field mark = unmarked.getClass().getDeclaredField("occupancy");
        mark.setAccessible(true);
        mark.set(unmarked, null);
        cancel(paused, unmarked);
        check(holder(paused, "com.base").equals("001"), "an unmarked granted ticket cannot remove a live grant");

        Rig closing = new Rig();
        JSONObject closeGrant = closing.request(1, "close", "com.base");
        Object closeTicket = deferredGrant(closing, "com.clock");
        Object closeScreen = field(closeTicket, "screen");
        Object closeOccupancy = field(closeScreen, "occupancy");
        closing.screens.beginClose(session(1), closeGrant.getString("screenKey"), closeGrant.getString("generation"));
        JSONObject closingRow = closing.screens.list().getJSONObject(0);
        check(closingRow.getBoolean("stopping") && closingRow.getBoolean("homePreviewEligible"),
                "Home counts the screen while its close is still in flight");
        check(field(closeScreen, "occupancy") == null, "beginClose invalidates occupancy before stopping the old tool thread");
        closing.host.stopFailure = "unconfirmed close";
        CountDownLatch stopping = new CountDownLatch(1), proceed = new CountDownLatch(1);
        closing.host.beforeStop = key -> {
            stopping.countDown();
            try { if (!proceed.await(5, TimeUnit.SECONDS)) throw new AssertionError("close gate timed out"); }
            catch (InterruptedException error) { throw new AssertionError(error); }
        };
        CompletableFuture<String> outcome = new CompletableFuture<>();
        Thread close = daemon(() -> {
            try { closing.screens.close(session(1), closeGrant.getString("screenKey"), closeGrant.getString("generation"), null, true); }
            catch (Exception error) { outcome.complete(error.getMessage()); }
        });
        check(stopping.await(2, TimeUnit.SECONDS), "explicit close waits for physical confirmation");
        check(field(closeScreen, "occupancy") == null, "explicit close invalidates occupancy while cleanup is in flight");
        cancel(closing, closeTicket);
        check(holder(closing, "com.clock").equals("001"), "late ticket cannot release Apps during explicit close");
        proceed.countDown(); join(close);
        closing.screens.controlFailed(session(1), closeGrant.getString("screenKey"), closeGrant.getString("generation"), "unconfirmed close");
        check(outcome.get(2, TimeUnit.SECONDS).equals("unconfirmed close")
                        && field(closeScreen, "occupancy") == closeOccupancy,
                "failed confirmed close restores the retained allocation's occupancy");
        check(!closing.screens.list().getJSONObject(0).getBoolean("stopping"),
                "the retained screen can be controlled again after a failed close");
        String closeKey = closeGrant.getString("screenKey"), closeGeneration = closeGrant.getString("generation");
        String allocation = closingRow.getString("allocationId");
        closing.host.unplug(closeKey);
        closing.screens.beginControl(session(1), closeKey, closeGeneration, allocation, -1, true);
        closing.screens.close(session(1), closeKey, closeGeneration, allocation, null, true);
        check(closing.screens.list().isEmpty() && holder(closing, "com.clock").equals("-"),
                "retry after a delayed host exit frees the allocation and its app reservation");
    }

    static final class Cleanup {
        final Rig parts = new Rig();
        final AtomicInteger lists = new AtomicInteger(), removes = new AtomicInteger();
        final List<String> warnings = new CopyOnWriteArrayList<>();
        volatile int listFailures, removeFailureAt;
        volatile boolean failLists, failRemoves;
        volatile java.util.function.IntConsumer beforeList = attempt -> {};
        final DedicatedScreens screens = new DedicatedScreens(parts.host, new PhoneTasks() {
            public List<Task> list() throws Exception {
                int attempt = lists.incrementAndGet();
                beforeList.accept(attempt);
                if (failLists || attempt <= listFailures) throw new IOException("injected task query failure");
                return parts.tasks.list();
            }
            public void remove(int id) throws Exception {
                int attempt = removes.incrementAndGet();
                if (failRemoves || attempt == removeFailureAt) throw new IOException("injected task removal failure");
                parts.tasks.remove(id);
            }
        }, parts.clock, parts.codex::call, () -> "en", warnings::add);

        JSONObject request(int n, String pkg) throws Exception {
            return screens.request(session(n), apps(pkg), "cleanup test");
        }
        String holder(String pkg) throws Exception {
            for (Object row : screens.status(session(0)).getJSONArray("apps"))
                if (((JSONObject) row).getString("packageName").equals(pkg)) return ((JSONObject) row).optString("heldBy");
            return "";
        }
    }

    static void join(Thread thread) throws Exception {
        thread.join(5_000);
        check(!thread.isAlive(), "cleanup worker completed");
    }

    static synchronized boolean scheduled(Clock clock, long at) {
        synchronized (clock) {
            return clock.due.stream().anyMatch(due -> due.at() == at);
        }
    }

    static void spec5() throws Exception {
        for (String failure : List.of("query", "partial removal")) {
            Cleanup rig = new Cleanup();
            JSONObject got = rig.request(1, "com.clock");
            int display = got.getInt("displayId");
            rig.parts.tasks.open("com.clock", display);
            rig.parts.tasks.open("com.jump", display);
            if (failure.equals("query")) rig.listFailures = 1;
            else rig.removeFailureAt = 2;
            CountDownLatch retry = new CountDownLatch(1), proceed = new CountDownLatch(1);
            rig.beforeList = attempt -> {
                if (attempt != 2) return;
                retry.countDown();
                try { if (!proceed.await(5, TimeUnit.SECONDS)) throw new AssertionError("retry gate timed out"); }
                catch (InterruptedException error) { throw new AssertionError(error); }
            };
            Thread release = rig.screens.turnEnded(session(1));
            check(retry.await(2, TimeUnit.SECONDS), "Spec 5: first " + failure + " failure must retry task cleanup");
            check(rig.holder("com.clock").equals(session(1)), "retry keeps App reserved");
            check(rig.screens.turnEnded(session(1)) == null, "duplicate turn end cannot start another cleanup");
            proceed.countDown();
            join(release);
            check(rig.parts.tasks.list().isEmpty(), "retry clears every remaining task");
            check(rig.request(2, "com.clock").getString("screenKey").equals(got.getString("screenKey")), "successful retry reuses clean screen");
            check(rig.parts.host.stopped.isEmpty(), "successful cleanup retry keeps cached screen");
        }

        Cleanup closed = new Cleanup();
        JSONObject got = closed.request(1, "com.clock");
        closed.parts.tasks.open("com.clock", got.getInt("displayId"));
        closed.failRemoves = true;
        CountDownLatch stopping = new CountDownLatch(1), confirm = new CountDownLatch(1);
        closed.parts.host.beforeStop = key -> {
            check(!closed.screens.lockHeld(), "physical close runs outside ledger lock");
            stopping.countDown();
            try { if (!confirm.await(5, TimeUnit.SECONDS)) throw new AssertionError("close gate timed out"); }
            catch (InterruptedException error) { throw new AssertionError(error); }
        };
        WorkspacePolicy.configure(new JSONObject().put("maxActiveScreens", 1));
        try {
            Thread release = closed.screens.turnEnded(session(1));
            check(stopping.await(2, TimeUnit.SECONDS), "Spec 5: two task failures must fall back to host.stop");
            check(closed.holder("com.clock").equals(session(1)), "App stays reserved until physical close confirms");
            rejects("SCREEN_LIMIT_REACHED", () -> closed.request(2, "com.other"));
            confirm.countDown();
            join(release);
            check(closed.parts.host.stopped.equals(List.of(got.getString("screenKey"))) && closed.holder("com.clock").isEmpty(), "confirmed close frees App and capacity");
            check(!closed.request(2, "com.clock").getString("screenKey").equals(got.getString("screenKey")), "fallback creates a new screen instead of reusing old page");
        } finally { resetPolicy(); }

        Cleanup failed = new Cleanup();
        JSONObject bad = failed.request(1, "com.clock");
        failed.parts.tasks.open("com.clock", bad.getInt("displayId"));
        failed.failLists = true;
        failed.parts.host.stopFailure = "injected unconfirmed host stop";
        join(failed.screens.turnEnded(session(1)));
        check(failed.holder("com.clock").equals(session(1)), "unconfirmed close retains App");
        JSONObject row = failed.screens.list(session(1)).getJSONObject(0);
        check(row.getString("status").equals("cleanup_failed") && !row.getBoolean("canResume")
                        && row.getString("lastError").contains("injected unconfirmed host stop"), "failure remains discoverable without Android task query");
        check(failed.screens.describe(session(1)).getString("status").equals("cleanup_failed"), "session state exposes same failure");
        check(failed.screens.status(session(0)).getInt("idleScreens") == 0, "faulted screen is never reported idle");
        check(!failed.warnings.isEmpty(), "cleanup failure is logged");
        check(field(((List<?>) field(failed.screens, "ledger")).get(0), "occupancy") == null,
                "failed cleanup keeps resources reserved with the ended occupancy invalidated");
        failed.screens.sessionGone(session(1)).join(5_000);
        failed.screens.codexGone().join(5_000);
        check(failed.parts.host.stopped.isEmpty(), "archive/Codex disconnect do not bypass failed cleanup");
        failed.request(1, "com.other");
        JSONArray mixed = failed.screens.list(session(1));
        check(mixed.length() == 2 && mixed.getJSONObject(0).getString("status").equals("running")
                        && mixed.getJSONObject(1).getString("status").equals("cleanup_failed"),
                "new same-session occupancy and old fault stay separate even with task query unavailable");
        check(failed.screens.status(session(0)).getJSONArray("screens").length() == 2,
                "screen_status also preserves mixed failure visibility");
        CompletableFuture<String> waiting = new CompletableFuture<>();
        daemon(() -> {
            try { failed.screens.request(session(1), apps("com.clock"), "new queued request"); }
            catch (Exception error) { waiting.complete(error.getMessage()); }
        });
        long queued = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (failed.screens.status(session(0)).getJSONArray("apps").getJSONObject(0).getInt("waiting") == 0
                && System.nanoTime() < queued) Thread.yield();
        check(failed.screens.status(session(0)).getJSONArray("screens").getJSONObject(0)
                        .getString("taskTitle").equals("cleanup test"),
                "the old fault never borrows its session's new queued task title");
        failed.failLists = false;
        join(failed.screens.turnEnded(session(1)));
        check(waiting.get(2, TimeUnit.SECONDS).contains("TURN_ENDED"), "new queued request is withdrawn independently of the old fault");
        failed.failLists = true;
        failed.parts.clock.advance(29_999);
        check(failed.parts.host.stopped.isEmpty(), "retry waits 30 seconds");
        failed.parts.clock.advance(1);
        long reschedule = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!scheduled(failed.parts.clock, 60_000) && System.nanoTime() < reschedule) Thread.yield();
        check(scheduled(failed.parts.clock, 60_000), "a repeated failed stop schedules another bounded-delay retry");
        failed.parts.host.stopFailure = "";
        CountDownLatch recovered = new CountDownLatch(1);
        failed.parts.host.beforeStop = key -> recovered.countDown();
        failed.parts.clock.advance(30_000);
        check(recovered.await(2, TimeUnit.SECONDS), "scheduled recovery retries physical close");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!failed.screens.list(session(1)).isEmpty() && System.nanoTime() < deadline) Thread.yield();
        check(failed.screens.list(session(1)).isEmpty() && failed.holder("com.clock").isEmpty(), "retry confirmation removes fault and releases resources");
    }

    static void nativeStart(Rig rig, String turn) throws Exception {
        check(rig.screens.turnStarted(session(1), null), "ordinary native turn is admitted");
        rig.screens.nativeTurnStarted(session(1), turn);
    }

    static void openApp(Rig rig, String turn, String pkg) throws Exception {
        rig.screens.withScreen(session(1), turn, DedicatedScreens.Use.OPEN, pkg, screen -> {
            rig.tasks.open(pkg, screen.displayId);
            return new JSONObject();
        });
    }

    static void returnTurn(Rig rig, String turn, boolean subAgent) throws Exception {
        String[] key = lease(rig, 1);
        rig.screens.beginReturn(session(1), key[0], key[1]);
        rig.screens.finishControl(session(1), key[0], key[1], "agent");
        if (subAgent) rig.screens.resumeGranted(session(1), key[0], key[1]);
        // The real admission path: the broker's own handback carries a ticket marked handback; a
        // sub-agent's resumed turn is started by Codex and arrives with no ticket at all.
        WorkspaceAdmissions admissions = new WorkspaceAdmissions(() -> rig.screens);
        if (!subAgent) {
            WorkspaceAdmissions.Ticket ticket = admissions.queue("turn/start", session(1));
            ticket.handback = true;
            admissions.beforeSend(1, ticket);
            admissions.response(1, true);
        }
        WorkspaceAdmissions.TurnStart start = admissions.turnStarted(session(1));
        check(start != WorkspaceAdmissions.TurnStart.REJECTED, "the handback's native admission is accepted");
        check(subAgent ? start == WorkspaceAdmissions.TurnStart.ADMITTED : start == WorkspaceAdmissions.TurnStart.HANDBACK,
                "only the broker's own handback arrives marked; the sub-agent's carries no ticket");
        rig.screens.nativeTurnStarted(session(1), turn, start == WorkspaceAdmissions.TurnStart.HANDBACK);
    }

    static void ready(Rig rig, JSONObject allocation) throws Exception {
        JSONObject row = rig.screens.list(session(1)).getJSONObject(0);
        check(row.getString("screenKey").equals(allocation.getString("screenKey"))
                        && row.getString("generation").equals(allocation.getString("generation"))
                        && row.getInt("displayId") == allocation.getInt("displayId")
                        && row.getBoolean("admitted") && row.getBoolean("homePreviewEligible")
                        && row.getString("status").equals("ready") && !row.getBoolean("stopping"),
                "completed workspace stays on Home with its exact live binding and ready status");
        check(!rig.tasks.list().isEmpty() && holder(rig, "com.game").equals("001"),
                "retention keeps the Android task and its App reservation");
    }

    static void completionRetention() throws Exception {
        Rig opened = new Rig();
        nativeStart(opened, "open-only");
        JSONObject allocation = opened.request(1, "reopen game and weather", "com.game", "com.weather");
        openApp(opened, "open-only", "com.game");
        openApp(opened, "open-only", "com.weather");
        opened.screens.withScreen(session(1), DedicatedScreens.Use.LOOK, null, screen -> new JSONObject());
        check(opened.screens.turnEnded(session(1), "open-only", true) == null,
                "open plus observe retains the workspace on successful completion");
        ready(opened, allocation);
        check(opened.screens.turnEnded(session(1), "open-only", true) == null,
                "duplicate native completion does not start cleanup");
        ready(opened, allocation);
        nativeStart(opened, "ordinary-next");
        check(opened.screens.list(session(1)).getJSONObject(0).getString("status").equals("running"),
                "the next native turn leaves ready status");
        opened.screens.withScreen(session(1), DedicatedScreens.Use.LOOK, null, screen -> new JSONObject());
        check(opened.screens.turnEnded(session(1), "ordinary-next", true) == null,
                "a read-only follow-up does not release a ready screen");
        ready(opened, allocation);
        check(opened.tasks.list().size() == 2 && opened.screens.list().length() == 1,
                "the two Android tasks still share one preview after the follow-up");

        for (String ending : List.of("mutation", "failed-mutation", "release", "failure")) {
            Rig rig = new Rig();
            nativeStart(rig, ending);
            rig.request(1, "open then " + ending, "com.game", "com.other");
            openApp(rig, ending, "com.game");
            if (ending.equals("mutation") || ending.equals("failed-mutation")) {
                try {
                    rig.screens.withScreen(session(1), DedicatedScreens.Use.ACT, null, screen -> {
                        if (ending.equals("failed-mutation")) throw new IOException("uncertain input");
                        return new JSONObject();
                    });
                } catch (IOException error) {
                    check(error.getMessage().equals("uncertain input"), "failed mutation reaches its caller");
                }
            } else if (ending.equals("release")) {
                rig.screens.release(session(1), List.of("com.other"));
            }
            join(rig.screens.turnEnded(session(1), ending, !ending.equals("failure")));
            check(rig.screens.list().isEmpty() && rig.tasks.list().isEmpty(),
                    ending + " preserves ordinary turn cleanup");
        }

        Rig misdirected = new Rig();
        nativeStart(misdirected, "misdirected");
        misdirected.request(1, "open fails", "com.game");
        rejects("APP_NOT_OPENED_ON_SCREEN", () -> misdirected.screens.withScreen(session(1), "misdirected",
                DedicatedScreens.Use.OPEN, "com.game", screen -> {
                    misdirected.tasks.open("com.game", 99);
                    return new JSONObject();
                }));
        join(misdirected.screens.turnEnded(session(1), "misdirected", true));
        check(misdirected.screens.list().isEmpty() && misdirected.tasks.list().get(0).displayId() == 99,
                "an App on another display neither arms retention nor gets removed");

        Rig stale = new Rig();
        nativeStart(stale, "old");
        stale.request(1, "old task", "com.game");
        openApp(stale, "old", "com.game");
        nativeStart(stale, "new");
        check(stale.screens.turnEnded(session(1), "old", true) == null,
                "old completion cannot release the new turn's allocation");
        stale.screens.withScreen(session(1), "old", DedicatedScreens.Use.OPEN, "com.game", screen -> {
            return new JSONObject();
        });
        join(stale.screens.turnEnded(session(1), "new", true));
        check(stale.screens.list().isEmpty(), "a late open result cannot arm the new native turn");

        Rig policy = new Rig();
        nativeStart(policy, "policy-turn");
        policy.request(1, "open before revocation", "com.game", "com.other");
        openApp(policy, "policy-turn", "com.game");
        try {
            List<DedicatedScreens.RevokedScreen> revoked = policy.screens.configurePolicy(
                    new JSONObject().put("blockedPackages", new JSONArray().put("com.other")));
            policy.screens.releaseRevoked(revoked.get(0), screen -> new JSONObject());
            join(policy.screens.turnEnded(session(1), "policy-turn", true));
            check(policy.screens.list().isEmpty() && policy.tasks.list().isEmpty(),
                    "policy revocation disarms open-only retention before successful completion");
        } finally {
            resetPolicy();
        }

        Rig reused = new Rig();
        nativeStart(reused, "retained");
        JSONObject original = reused.request(1, "first allocation", "com.game");
        openApp(reused, "retained", "com.game");
        reused.screens.turnEnded(session(1), "retained", true);
        JSONObject oldRow = reused.screens.list(session(1)).getJSONObject(0);
        reused.screens.release(session(1), List.of("com.game"));
        check(reused.screens.list(session(1)).getJSONObject(0).getString("status").equals("ready"),
                "release after completion does not claim the native turn is still running");
        nativeStart(reused, "cleanup-empty");
        join(reused.screens.turnEnded(session(1), "cleanup-empty", true));
        nativeStart(reused, "reallocated");
        JSONObject next = reused.request(1, "new allocation", "com.game");
        JSONObject nextRow = reused.screens.list(session(1)).getJSONObject(0);
        check(next.getString("screenKey").equals(original.getString("screenKey"))
                        && nextRow.getString("generation").equals(oldRow.getString("generation")),
                "fixture reuses the physical display for a new allocation");
        check(!nextRow.getString("allocationId").equals(oldRow.getString("allocationId")),
                "a viewer can distinguish the replacement from the released allocation");
        for (boolean close : List.of(false, true)) {
            try {
                reused.screens.beginControl(session(1), oldRow.getString("screenKey"),
                        oldRow.getString("generation"), oldRow.getString("allocationId"), -1, close);
                throw new AssertionError("obsolete selection changed the replacement allocation");
            } catch (IOException expected) {
                check(expected.getMessage().equals("SCREEN_LEASE_CHANGED"), "stale selection is refused");
            }
        }
        JSONObject unchanged = reused.screens.list(session(1)).getJSONObject(0);
        check(unchanged.getString("allocationId").equals(nextRow.getString("allocationId"))
                        && unchanged.getLong("controlRevision") == nextRow.getLong("controlRevision")
                        && unchanged.getString("controlOwner").equals("agent") && !unchanged.getBoolean("stopping"),
                "stale takeover and close leave the replacement operable by its Agent");
        reused.tasks.open("com.game", next.getInt("displayId"));
        check(reused.screens.turnEnded(session(1), "retained", true) == null,
                "old completion cannot affect a reused display");
        join(reused.screens.turnEnded(session(1), "reallocated", true));
        check(reused.screens.list().isEmpty() && reused.tasks.list().isEmpty(),
                "retention disposition never carries into a replacement allocation");

        Rig stopping = new Rig();
        nativeStart(stopping, "original");
        JSONObject beforeReturn = stopping.request(1, "return while stopping", "com.game");
        stopping.tasks.open("com.game", beforeReturn.getInt("displayId"));
        control(stopping, 1, "user");
        String[] returning = lease(stopping, 1);
        stopping.screens.beginReturn(session(1), returning[0], returning[1]);
        check(stopping.screens.turnEnded(session(1), "original", false) == null,
                "the interrupted original turn cannot consume a pending handback");
        stopping.screens.finishControl(session(1), returning[0], returning[1], "agent");
        check(stopping.screens.turnStarted(session(1), stopping.screens.admission(session(1))),
                "handback remains admitted after the original turn stops");
        stopping.screens.nativeTurnStarted(session(1), "after-stop", true);
        check(stopping.screens.turnEnded(session(1), "after-stop", true) == null,
                "the successful handback retains the allocation after that interruption");
        ready(stopping, beforeReturn);

        for (boolean subAgent : new boolean[]{false, true}) {
            Rig rig = new Rig();
            allocation = rig.request(1, "completed original task", "com.game");
            rig.tasks.open("com.game", allocation.getInt("displayId"));
            control(rig, 1, "user");
            returnTurn(rig, "return-one", subAgent);
            control(rig, 1, "user");
            check(rig.screens.turnEnded(session(1), "return-one", false) == null,
                    "taking over an interrupted handback keeps the user's screen");
            returnTurn(rig, "return-two", subAgent);
            check(rig.screens.turnEnded(session(1), "return-one", true) == null,
                    "a late first handback completion cannot end the second");
            rig.screens.withScreen(session(1), DedicatedScreens.Use.LOOK, null, screen -> new JSONObject());
            rig.screens.withScreen(session(1), DedicatedScreens.Use.ACT, null, screen -> new JSONObject());
            check(rig.screens.turnEnded(session(1), "return-two", true) == null,
                    "a successful explicit handback retains its live allocation");
            ready(rig, allocation);
            control(rig, 1, "user");
            returnTurn(rig, "return-failed", subAgent);
            join(rig.screens.turnEnded(session(1), "return-failed", false));
            check(rig.screens.list().isEmpty() && rig.tasks.list().isEmpty(),
                    "failed handback still releases an agent-owned workspace");
        }

        Rig explicit = new Rig();
        nativeStart(explicit, "open-close");
        allocation = explicit.request(1, "open and close", "com.game");
        openApp(explicit, "open-close", "com.game");
        explicit.screens.turnEnded(session(1), "open-close", true);
        explicit.screens.beginClose(session(1), allocation.getString("screenKey"), allocation.getString("generation"));
        explicit.screens.close(session(1), allocation.getString("screenKey"), allocation.getString("generation"), null);
        check(explicit.screens.list().isEmpty() && explicit.tasks.list().isEmpty(),
                "explicit close removes a retained workspace and its task");
    }

    static void jevClose() throws Exception {
        Rig rig = new Rig();
        nativeStart(rig, "open");
        JSONObject allocation = rig.request(1, "shared screen", "com.game");
        openApp(rig, "open", "com.game");
        rig.screens.turnEnded(session(1), "open", true);

        WorkspacePolicy.configure(new JSONObject().put("jevCloseEnabled", false));
        nativeStart(rig, "off");
        rig.screens.turnEnded(session(1), "off", true, close -> {
            throw new AssertionError("Disabled Jev must receive no request");
        });
        ready(rig, allocation);

        try {
            WorkspacePolicy.configure(new JSONObject().put("jevCloseEnabled", true));
            Rig opened = new Rig();
            nativeStart(opened, "open-and-finish");
            opened.request(1, "open then finish", "com.game");
            openApp(opened, "open-and-finish", "com.game");
            CompletableFuture<Runnable> openDecision = new CompletableFuture<>();
            opened.screens.turnEnded(session(1), "open-and-finish", true, openDecision::complete);
            openDecision.get(2, TimeUnit.SECONDS).run();
            DedicatedScreensFamilyTest.until(() -> opened.screens.list().isEmpty() && opened.tasks.list().isEmpty(),
                    "a current close decision also releases a screen opened in this turn");
            for (String invalidation : List.of("new-admission", "policy-change", "takeover", "none")) {
                nativeStart(rig, "decision-" + invalidation);
                CompletableFuture<Runnable> close = new CompletableFuture<>();
                rig.screens.turnEnded(session(1), "decision-" + invalidation, true, close::complete);
                ready(rig, allocation);
                if (invalidation.equals("new-admission")) rig.screens.admission(session(1));
                if (invalidation.equals("policy-change")) {
                    WorkspacePolicy.configure(new JSONObject().put("jevCloseEnabled", false));
                    WorkspacePolicy.configure(new JSONObject().put("jevCloseEnabled", true));
                }
                if (invalidation.equals("takeover")) control(rig, 1, "user");
                close.get(2, TimeUnit.SECONDS).run();
                if (invalidation.equals("takeover")) {
                    check(rig.screens.list().getJSONObject(0).getString("controlOwner").equals("user")
                            && rig.tasks.list().size() == 1, "late close preserves the user's control and task");
                    returnTurn(rig, "handback", false);
                    rig.screens.turnEnded(session(1), "handback", true, ignored -> {
                        throw new AssertionError("Broker-generated handback text must not reach Jev");
                    });
                }
                if (!invalidation.equals("none")) ready(rig, allocation);
            }
            DedicatedScreensFamilyTest.until(() -> rig.screens.list().isEmpty() && rig.tasks.list().isEmpty(),
                    "a current close decision releases the workspace and Android task");
        } finally {
            resetPolicy();
        }
    }

    /**
     * BUG-0006: an App waiting for the user (a login page reached with taps) must stay on its screen
     * after the turn, so the conversation shows the screen's card to open and take over, instead of
     * the Agent only telling the user to go and act while the screen is released.
     */
    static void handOverRetention() throws Exception {
        Rig rig = new Rig();
        nativeStart(rig, "login");
        JSONObject allocation = rig.request(1, "log in to the App", "com.game");
        openApp(rig, "login", "com.game");
        rig.screens.withScreen(session(1), "login", DedicatedScreens.Use.ACT, null, screen -> new JSONObject());
        JSONObject handed = rig.screens.keepForUser(session(1), "login");
        check(handed.getBoolean("handedOver") && handed.getString("screenKey").equals(allocation.getString("screenKey"))
                && handed.getString("generation").equals(allocation.getString("generation")),
                "hand_over_screen names the exact screen the conversation will show");
        check(rig.screens.turnEnded(session(1), "login", true) == null,
                "a handed-over screen is not released when the turn ends, even after taps");
        ready(rig, allocation);
        check(rig.tasks.list().size() == 1, "the login page's Android task stays for the user");

        Rig cancelled = new Rig();
        nativeStart(cancelled, "changed-mind");
        cancelled.request(1, "hand over then act", "com.game");
        openApp(cancelled, "changed-mind", "com.game");
        cancelled.screens.keepForUser(session(1), "changed-mind");
        cancelled.screens.withScreen(session(1), "changed-mind", DedicatedScreens.Use.ACT, null, screen -> new JSONObject());
        join(cancelled.screens.turnEnded(session(1), "changed-mind", true));
        check(cancelled.screens.list().isEmpty(), "a screen action after hand_over_screen cancels it");

        Rig wrongTurn = new Rig();
        nativeStart(wrongTurn, "current");
        wrongTurn.request(1, "hand over from another turn", "com.game");
        openApp(wrongTurn, "current", "com.game");
        rejects("TURN_NOT_ACTIVE", () -> wrongTurn.screens.keepForUser(session(1), "other"));
        rejects("TURN_NOT_ACTIVE", () -> wrongTurn.screens.keepForUser(session(1), ""));
        join(wrongTurn.screens.turnEnded(session(1), "current", false));
        check(wrongTurn.screens.list().isEmpty(), "a refused hand-over keeps ordinary cleanup");

        Rig none = new Rig();
        nativeStart(none, "no-screen");
        rejects("APPS_NOT_REQUESTED", () -> none.screens.keepForUser(session(1), "no-screen"));

        Rig taken = new Rig();
        nativeStart(taken, "taken");
        taken.request(1, "user takes the screen", "com.game");
        openApp(taken, "taken", "com.game");
        control(taken, 1, "user");
        rejects("SCREEN_AGENT_PAUSED", () -> taken.screens.keepForUser(session(1), "taken"));

        try {
            WorkspacePolicy.configure(new JSONObject().put("jevCloseEnabled", true));
            Rig jev = new Rig();
            nativeStart(jev, "login-jev");
            JSONObject waiting = jev.request(1, "login with Jev close on", "com.game");
            openApp(jev, "login-jev", "com.game");
            jev.screens.withScreen(session(1), "login-jev", DedicatedScreens.Use.ACT, null, screen -> new JSONObject());
            jev.screens.keepForUser(session(1), "login-jev");
            check(jev.screens.turnEnded(session(1), "login-jev", true, close -> {
                throw new AssertionError("A screen waiting for the user must not be offered to Jev to close");
            }) == null, "Jev close does not release a handed-over screen");
            ready(jev, waiting);
        } finally {
            resetPolicy();
        }
    }

    /**
     * Code review 1 and 6: no path may keep a screen that nothing will ever close. With Jev close on,
     * a failed turn, an internal steer (no decision) releases as with Jev off; a handback that did
     * not give control back must not turn an unrelated later turn into a handback.
     */
    static void retentionLeaks() throws Exception {
        try {
            WorkspacePolicy.configure(new JSONObject().put("jevCloseEnabled", true));
            for (String ending : List.of("stopped", "steer")) {
                Rig rig = new Rig();
                nativeStart(rig, ending);
                rig.request(1, "act then " + ending, "com.game");
                openApp(rig, ending, "com.game");
                rig.screens.withScreen(session(1), ending, DedicatedScreens.Use.ACT, null, screen -> new JSONObject());
                join(ending.equals("stopped")
                        ? rig.screens.turnEnded(session(1), ending, false, close -> {
                            throw new AssertionError("a failed turn is not offered to Jev");
                        })
                        : rig.screens.turnEnded(session(1), ending, true, null));
                check(rig.screens.list().isEmpty() && rig.tasks.list().isEmpty(),
                        "with Jev close on, a " + ending + " turn still releases its screen");
            }
        } finally {
            resetPolicy();
        }

        for (String failure : List.of("paused", "failed")) {
            Rig rig = new Rig();
            nativeStart(rig, "original");
            JSONObject allocation = rig.request(1, "return that fails: " + failure, "com.game");
            openApp(rig, "original", "com.game");
            control(rig, 1, "user");
            String[] key = lease(rig, 1);
            rig.screens.beginReturn(session(1), key[0], key[1]);
            if (failure.equals("paused")) rig.screens.finishControl(session(1), key[0], key[1], "paused");
            else rig.screens.controlFailed(session(1), key[0], key[1], "WORKSPACE_EXECUTION_STOP_UNCONFIRMED");
            rig.screens.finishControl(session(1), key[0], key[1], "agent");
            check(rig.screens.turnStarted(session(1), rig.screens.admission(session(1))),
                    "the user gives the screen back later: " + failure);
            rig.screens.nativeTurnStarted(session(1), "unrelated");
            rig.screens.withScreen(session(1), "unrelated", DedicatedScreens.Use.ACT, null, screen -> new JSONObject());
            join(rig.screens.turnEnded(session(1), "unrelated", true));
            check(rig.screens.list().isEmpty(),
                    "a " + failure + " return does not make an unrelated acting turn keep the screen (" + allocation.getString("screenKey") + ")");
        }
    }

    /** A turn whose turn/started was lost still ends the allocation it requested, and only that. */
    static void lostTurnStart() throws Exception {
        Rig lost = new Rig();
        JSONObject allocation = lost.screens.request(session(1), apps("com.game"), "lost start", "lost-turn");
        lost.tasks.open("com.game", allocation.getInt("displayId"));
        check(lost.screens.turnEnded(session(1), "other-turn", false) == null && lost.screens.list().length() == 1,
                "another turn's completion does not end an allocation it did not request");
        join(lost.screens.turnEnded(session(1), "lost-turn", false));
        check(lost.screens.list().isEmpty() && lost.tasks.list().isEmpty() && holder(lost, "com.game").equals("-"),
                "a failed turn whose start was lost releases its workspace slot and App");

        Rig newer = new Rig();
        newer.screens.request(session(1), apps("com.game"), "lost start", "old-turn");
        nativeStart(newer, "new-turn");
        check(newer.screens.turnEnded(session(1), "old-turn", false) == null && newer.screens.list().length() == 1,
                "a late completion of a lost turn leaves a newer recorded turn alone");

        Rig kept = new Rig();
        nativeStart(kept, "first");
        allocation = kept.request(1, "kept", "com.game");
        openApp(kept, "first", "com.game");
        check(kept.screens.turnEnded(session(1), "first", true) == null && kept.screens.list().length() == 1,
                "an App left open keeps the screen after its turn");
        check(kept.screens.turnEnded(session(1), "unseen", false) == null && kept.screens.list().length() == 1,
                "a lost turn that requested nothing does not release a screen kept from an earlier turn");
        JSONObject reused = kept.screens.request(session(1), apps("com.game"), "reuse", "unseen");
        check(reused.getString("screenKey").equals(allocation.getString("screenKey"))
                        && reused.getString("generation").equals(allocation.getString("generation")),
                "request_apps reuses the retained screen");
        check(kept.screens.turnEnded(session(1), "unseen", false) == null
                        && kept.screens.list().length() == 1
                        && app(kept, "com.game").getString("heldBy").equals(session(1))
                        && !tasksOn(kept, allocation.getInt("displayId")).isEmpty(),
                "a failed turn whose start was lost leaves the reused screen and its App open");
    }

    /** The management page's close: a host that does not stop keeps the row for a retry. */
    static void confirmedCloseTimeout() throws Exception {
        Rig rig = new Rig();
        JSONObject got = rig.request(1, "close", "com.game");
        String key = got.getString("screenKey"), generation = got.getString("generation");
        String allocation = rig.screens.list().getJSONObject(0).getString("allocationId");
        rig.screens.beginControl(session(1), key, generation, allocation, -1, true);
        rig.host.stopFailure = "HOST_STOP_TIMEOUT";
        rejects("HOST_STOP_TIMEOUT", () -> rig.screens.close(session(1), key, generation, allocation, null, true));
        rig.screens.controlFailed(session(1), key, generation, allocation, "HOST_STOP_TIMEOUT");
        JSONObject row = rig.screens.list().getJSONObject(0);
        check(row.getString("status").equals("paused") && row.getString("lastError").equals("HOST_STOP_TIMEOUT")
                        && rig.host.slots.containsKey(key) && holder(rig, "com.game").equals("001"),
                "a host stop timeout keeps the paused workspace, its host and its App for a retry");
        rig.host.stopFailure = "";
        rig.screens.beginControl(session(1), key, generation, allocation, -1, true);
        rig.screens.close(session(1), key, generation, allocation, null, true);
        check(rig.screens.list().isEmpty() && !rig.host.slots.containsKey(key) && holder(rig, "com.game").equals("-"),
                "retrying the close stops the host and then removes the workspace");
    }

    public static void main(String[] args) throws Exception {
        resetPolicy();
        if (args.length == 0 || args[0].equals("spec3")) spec3();
        if (args.length == 0 || args[0].equals("spec5")) spec5();
        if (args.length == 0 || args[0].equals("completion")) completionRetention();
        if (args.length == 0 || args[0].equals("jev")) jevClose();
        if (args.length == 0 || args[0].equals("handover")) handOverRetention();
        if (args.length == 0 || args[0].equals("leaks")) retentionLeaks();
        if (args.length == 0 || args[0].equals("lost")) lostTurnStart();
        if (args.length == 0 || args[0].equals("close")) confirmedCloseTimeout();
        System.out.println("DedicatedScreensLifecycleTest: " + checks + " checks passed");
    }
}
