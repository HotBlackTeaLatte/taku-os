package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import org.json.JSONObject;

/**
 * Bus state as one atomically replaced, owner-only JSON file. Event payloads can hold private content,
 * so unlike task records this file is never world-readable. An unreadable file is preserved beside the
 * store and the bus starts empty, as TaskBroker does with a damaged task record.
 */
final class ProactiveEventStore implements ProactiveEventBus.Persistence {
    /** Hard file limit; the bus applies backpressure well below it (see SOFT_STORE_CHARS). */
    static final long MAX_BYTES = 8L * 1024 * 1024;
    final File directory, file;

    ProactiveEventStore(File directory) throws IOException {
        this.directory = directory;
        this.file = new File(directory, "bus.json");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("EVENT_STORE_UNAVAILABLE");
        owner(directory, "rwx------");
    }

    private static void owner(File path, String mode) {
        try { Files.setPosixFilePermissions(path.toPath(), PosixFilePermissions.fromString(mode)); }
        catch (Exception unsupported) { /* Non-POSIX test filesystems keep their defaults. */ }
    }

    @Override public JSONObject load() throws Exception {
        if (!file.exists()) return null;
        try {
            if (file.length() > MAX_BYTES) throw new IOException("EVENT_STORE_TOO_LARGE");
            JSONObject state = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            if (state.optInt("version") != ProactiveEventBus.VERSION) throw new IOException("EVENT_STORE_UNSUPPORTED_VERSION");
            return state;
        } catch (Exception damaged) {
            File preserved = new File(directory, "bus.invalid-" + System.currentTimeMillis() + ".json");
            if (!file.renameTo(preserved)) throw new IOException("EVENT_STORE_DAMAGED", damaged);
            System.err.println("Event bus store was unreadable and has been preserved as " + preserved.getName());
            return null;
        }
    }

    @Override public void save(JSONObject state) throws Exception {
        byte[] bytes = state.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("EVENT_STORE_FULL");
        File tmp = new File(directory, "bus.json.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            owner(tmp, "rw-------");
            out.write(bytes);
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) throw new IOException("EVENT_STORE_WRITE_FAILED");
    }
}
