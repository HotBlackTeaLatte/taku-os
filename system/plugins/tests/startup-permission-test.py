#!/usr/bin/env python3
"""Run the actual deadline/readiness helpers with deterministic in-memory fixtures."""
from pathlib import Path
import os
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[3]
source = (ROOT / 'system/plugins/android/org/taku/plugins/host/AndroidServer.java').read_text()
helpers = '\n'.join(re.search(r'    static '+signature+r'.*?\n    }', source, re.S)[0] for signature in (r'String permissionOutput\(', r'<T> T readyManager\('))
assert 'String output = permissionOutput(proc);' in source
assert 'PluginManager loaded = readyManager(manager);' in source
with tempfile.TemporaryDirectory() as tmp:
    test = Path(tmp) / 'StartupPermissionTest.java'
    test.write_text('''
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
public class StartupPermissionTest {
    static class PluginException extends Exception {
        final String code;
        PluginException(String code, String message) { super(message); this.code = code; }
    }
''' + helpers + '''
    static class Fixture extends Process {
        boolean waited;
        final boolean finished;
        final int code;
        final byte[] bytes;
        Fixture(boolean finished, int code, byte[] bytes) { this.finished=finished; this.code=code; this.bytes=bytes; }
        public boolean waitFor(long timeout, TimeUnit unit) {
            if (unit.toMillis(timeout) != 5000) throw new AssertionError("wrong deadline");
            waited=true; return finished;
        }
        public InputStream getInputStream() {
            if (!waited || !finished || code != 0) throw new AssertionError("read before successful completion");
            return new ByteArrayInputStream(bytes);
        }
        public int exitValue() { return code; }
        public int waitFor() { throw new AssertionError("unbounded wait"); }
        public OutputStream getOutputStream() { throw new AssertionError(); }
        public InputStream getErrorStream() { throw new AssertionError(); }
        public void destroy() { }
    }
    public static void main(String[] args) throws Exception {
        if (permissionOutput(new Fixture(false, 0, null)) != null) throw new AssertionError("timeout");
        if (permissionOutput(new Fixture(true, 1, null)) != null) throw new AssertionError("failed process");
        if (!"ok".equals(permissionOutput(new Fixture(true, 0, "ok".getBytes(StandardCharsets.UTF_8))))) throw new AssertionError("success");
        if (permissionOutput(new Fixture(true, 0, new byte[65537])) != null) throw new AssertionError("output cap");
        if (permissionOutput(new Fixture(true, 0, new byte[65536])).length() != 65536) throw new AssertionError("boundary");
        CompletableFuture<Object> loading = new CompletableFuture<>();
        try { readyManager(loading); throw new AssertionError("must return STARTING immediately"); }
        catch (PluginException expected) { if (!"STARTING".equals(expected.code)) throw expected; }
        Object manager = new Object(); loading.complete(manager);
        if (readyManager(loading) != manager) throw new AssertionError("ready manager");
        System.out.println("PASS: permission deadline, bounded output and immediate STARTING (7 checks)");
    }
}
''')
    java_home = os.environ.get('JAVA_HOME')
    prefix = str(Path(java_home) / 'bin') + '/' if java_home else ''
    subprocess.run([prefix + 'javac', '--release', '17', '-d', tmp, str(test)], check=True)
    subprocess.run([prefix + 'java', '-cp', tmp, 'StartupPermissionTest'], check=True, timeout=10)
