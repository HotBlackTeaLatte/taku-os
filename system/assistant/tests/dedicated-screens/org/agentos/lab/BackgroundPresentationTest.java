package org.agentos.lab;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.json.JSONObject;
import static org.agentos.lab.DedicatedScreensTest.*;

/** Public viewer acknowledgements and opt-in presentation, without Android or real commands. */
public final class BackgroundPresentationTest {
    private static String opened(String thread) {
        JSONObject result = new JSONObject().put("opened", true).put("threadId", thread);
        return "Result: Bundle[{result={\"ok\":true,\"result\":" + result + "}}]";
    }

    private static void badAck(String output) throws Exception {
        rejects("BACKGROUND_VIEWER_LAUNCH_FAILED", () -> BackgroundPresentation.requireOpened(output, session(1)));
    }

    private static long retainedFor(Rig rig) throws Exception {
        return rig.screens.list(session(1)).getJSONObject(0).getLong("presentationRemainingMs");
    }

    private static void checkUserBinding(Rig rig, PhoneExecutionScreens.Screen screen) throws Exception {
        BackgroundPresentation.Launch unexpected = ignored -> {
            throw new AssertionError("A rejected user must never reach the preview provider");
        };
        PhoneExecutionScreens.Screen secondary = new PhoneExecutionScreens.Screen(
                screen.screenKey, screen.generation, screen.displayId, false, "", 10);
        rejects("BACKGROUND_VIEWER_OWNER_USER_REQUIRED", () ->
                BackgroundPresentation.show(rig.screens, session(1), secondary, 10, () -> 10, unexpected));
        rejects("ANDROID_USER_CHANGED", () ->
                BackgroundPresentation.show(rig.screens, session(1), screen, 10, () -> 10, unexpected));
        check(retainedFor(rig) == 0, "rejected foreground and bound users leave retention untouched");

        var changingUsers = IntStream.of(0, 10).iterator();
        rejects("ANDROID_USER_CHANGED", () ->
                BackgroundPresentation.show(rig.screens, session(1), screen, 10, changingUsers::nextInt, unexpected));
        check(retainedFor(rig) == 0, "a switch before dispatch cancels retention without opening a viewer");

        AtomicInteger activeUser = new AtomicInteger(0);
        rejects("ANDROID_USER_CHANGED", () -> BackgroundPresentation.show(rig.screens, session(1), screen, 10,
                activeUser::get, command -> {
                    List<String> args = List.of(command);
                    check(args.get(args.indexOf("--user") + 1).equals("0"),
                            "a concurrent switch cannot retarget the provider to the new user");
                    activeUser.set(10);
                    return opened(session(1));
                }));
        check(retainedFor(rig) == 0, "a switch during dispatch cancels retention after the exact-user acknowledgement");

        JSONObject receipt = BackgroundPresentation.show(rig.screens, session(1), screen, 10, () -> 0, command -> {
            List<String> args = List.of(command);
            check(args.get(args.indexOf("--user") + 1).equals("0"),
                    "owner preview targets user zero explicitly");
            return opened(session(1));
        });
        check(receipt.getBoolean("viewerLaunched") && retainedFor(rig) == 10_000,
                "a matching foreground owner receives a genuine presentation receipt");
    }

    public static void main(String[] args) throws Exception {
        check(BackgroundPresentation.duration(new JSONObject()) == 600, "default is ten minutes");
        for (int n : new int[]{10, 600, 1800})
            check(BackgroundPresentation.duration(new JSONObject().put("durationSeconds", n)) == n, "valid duration");
        for (Object n : new Object[]{9, 1801, -1, 10.5, "600", true, JSONObject.NULL})
            rejects("INVALID_PRESENTATION_DURATION", () -> BackgroundPresentation.duration(new JSONObject().put("durationSeconds", n)));

        String[] command = BackgroundPresentation.previewCommand(session(1), "screen", "generation", "allocation", 10);
        List<String> previewArgs = List.of(command);
        check(previewArgs.get(previewArgs.indexOf("--user") + 1).equals("10")
                && previewArgs.contains("workspaces/preview"), "the public preview command uses the supplied user explicitly");
        JSONObject lease = new JSONObject(command[command.length - 1]);
        check(lease.length() == 4 && lease.getString("threadId").equals(session(1))
                && lease.getString("screenKey").equals("screen")
                && lease.getString("generation").equals("generation")
                && lease.getString("allocationId").equals("allocation"), "complete exact lease, no arbitrary display");
        BackgroundPresentation.requireOpened(opened(session(1)), session(1));
        check(true, "parses the content provider shell envelope");
        badAck("");
        badAck("{\"ok\":false,\"error\":\"STALE_LEASE\"}");
        badAck("{\"ok\":true,\"result\":{\"opened\":false}}");
        badAck("{\"ok\":true,\"result\":{\"opened\":true,\"threadId\":\"" + session(2) + "\"}}");

        Rig rig = new Rig();
        JSONObject got = rig.request(1, "viewer failure", "com.example.preview");
        PhoneExecutionScreens.Screen screen = new PhoneExecutionScreens.Screen(got.getString("screenKey"), got.getString("generation"), got.getInt("displayId"), false);
        checkUserBinding(rig, screen);
        rejects("BACKGROUND_VIEWER_LAUNCH_FAILED", () -> BackgroundPresentation.show(rig.screens, session(1), screen, 10, () -> 0,
                commandArgs -> { throw new java.util.concurrent.TimeoutException("synthetic viewer timeout"); }));
        check(retainedFor(rig) == 0, "failed viewer launch cancels retention");
        rejects("BACKGROUND_VIEWER_LAUNCH_FAILED", () -> BackgroundPresentation.show(rig.screens, session(1), screen, 10, () -> 0,
                commandArgs -> { throw new InterruptedException("synthetic cancellation"); }));
        check(Thread.interrupted(), "launch cancellation preserves the interrupt");
        check(retainedFor(rig) == 0, "cancelled launch cancels retention");
        Thread release = rig.screens.turnEnded(session(1)); release.join(5000);
        check(!release.isAlive(), "failed launch cannot block turn cleanup");
        System.out.println("BackgroundPresentationTest: " + checks + " checks passed (no device commands)");
    }
}
