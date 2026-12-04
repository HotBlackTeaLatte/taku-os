#!/usr/bin/env python3
"""Host compilation and loopback integration tests for adapters/magpie-runtime/magpie-gate.c."""
import http.client
import http.server
import json
import os
import pathlib
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'adapters/magpie-runtime/magpie-gate.c'


def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(('127.0.0.1', 0))
        return s.getsockname()[1]


def wait_port(port, timeout=5.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            with socket.create_connection(('127.0.0.1', port), timeout=0.2):
                return
        except OSError:
            time.sleep(0.05)
    raise TimeoutError(f'127.0.0.1:{port} did not open in time')


class UpstreamHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, format, *args):
        pass

    def _read_body(self):
        if (self.headers.get('Transfer-Encoding') or '').lower() == 'chunked':
            chunks = []
            while True:
                line = self.rfile.readline()
                size = int(line.split(b';', 1)[0].strip(), 16)
                if size == 0:
                    while self.rfile.readline() not in (b'\r\n', b'\n', b''):
                        pass
                    break
                chunks.append(self.rfile.read(size))
                self.rfile.read(2)
            return b''.join(chunks)
        cl = int(self.headers.get('Content-Length') or '0')
        return self.rfile.read(cl) if cl > 0 else b''

    def do_GET(self):
        if self.path == '/sse':
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream')
            self.send_header('Transfer-Encoding', 'chunked')
            self.send_header('Connection', 'close')
            self.end_headers()
            for idx in range(3):
                payload = f'data: {{"chunk":{idx}}}\n\n'.encode('utf-8')
                self.wfile.write(f'{len(payload):x}\r\n'.encode('ascii') + payload + b'\r\n')
                self.wfile.flush()
                time.sleep(0.03)
            self.wfile.write(b'0\r\n\r\n')
            self.wfile.flush()
            return
        body = json.dumps({
            'method': 'GET',
            'path': self.path,
            'auth': self.headers.get('Authorization'),
            'xApiKey': self.headers.get('X-Api-Key'),
            'xff': self.headers.get('X-Forwarded-For'),
            'connection': self.headers.get('Connection'),
        }).encode('utf-8')
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Connection', 'close')
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        req_body = self._read_body()
        body = json.dumps({
            'method': 'POST',
            'path': self.path,
            'auth': self.headers.get('Authorization'),
            'body': req_body.decode('utf-8'),
            'chunked': (self.headers.get('Transfer-Encoding') or '').lower() == 'chunked',
        }).encode('utf-8')
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Connection', 'close')
        self.end_headers()
        self.wfile.write(body)


class MagpieGateTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cc = shutil.which('cc') or shutil.which('clang') or shutil.which('gcc')
        if not cc:
            raise unittest.SkipTest('No host C compiler available')
        cls.tmpdir = tempfile.TemporaryDirectory()
        cls.binary = pathlib.Path(cls.tmpdir.name) / 'taku-magpie-gate'
        res = subprocess.run(
            [cc, '-Wall', '-Wextra', '-Werror', '-std=c11', '-pthread', str(SOURCE), '-o', str(cls.binary)],
            capture_output=True,
            text=True,
        )
        if res.returncode != 0:
            raise AssertionError(f'Failed to compile magpie-gate.c:\n{res.stderr}')

    @classmethod
    def tearDownClass(cls):
        cls.tmpdir.cleanup()

    def start_gate(self, key_hex, extra_args=()):
        upstream = http.server.ThreadingHTTPServer(('127.0.0.1', 0), UpstreamHandler)
        upstream_port = upstream.server_address[1]
        t = threading.Thread(target=upstream.serve_forever, daemon=True)
        t.start()
        self.addCleanup(upstream.shutdown)
        self.addCleanup(upstream.server_close)

        gate_port = free_port()
        key_file = pathlib.Path(self.tmpdir.name) / f'gw-{gate_port}.key'
        key_file.write_text(key_hex + '\n', encoding='utf-8')
        key_file.chmod(0o600)

        env = {
            **os.environ,
            'TAKU_MAGPIE_GATE_LISTEN': f'127.0.0.1:{gate_port}',
            'TAKU_MAGPIE_GATE_UPSTREAM': f'127.0.0.1:{upstream_port}',
            'TAKU_MAGPIE_GATE_KEY_FILE': str(key_file),
        }
        proc = subprocess.Popen(
            [str(self.binary), *extra_args],
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        def cleanup_proc():
            if proc.poll() is None:
                proc.terminate()
                proc.wait(timeout=5)
            if proc.stdout:
                proc.stdout.close()
            if proc.stderr:
                proc.stderr.close()

        self.addCleanup(cleanup_proc)
        wait_port(gate_port)
        return gate_port, proc

    def test_auth_rejection_and_header_sanitization(self):
        key = secrets.token_hex(32)
        port, _ = self.start_gate(key)

        # Missing auth -> 401
        conn = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
        conn.request('GET', '/v1/codex/models')
        resp = conn.getresponse()
        self.assertEqual(resp.status, 401)
        resp.read()
        conn.close()

        # Legacy static token -> 401
        conn = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
        conn.request('GET', '/v1/codex/models', headers={'Authorization': 'Bearer taku-android'})
        resp = conn.getresponse()
        self.assertEqual(resp.status, 401)
        resp.read()
        conn.close()

        # Wrong 64-hex token -> 401
        wrong = ('0' if key[0] != '0' else '1') + key[1:]
        conn = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
        conn.request('GET', '/v1/codex/models', headers={'Authorization': f'Bearer {wrong}'})
        resp = conn.getresponse()
        self.assertEqual(resp.status, 401)
        resp.read()
        conn.close()

        # Conflicting Authorization and X-Api-Key -> 401
        conn = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
        conn.request('GET', '/v1/codex/models', headers={'Authorization': f'Bearer {key}', 'X-Api-Key': wrong})
        resp = conn.getresponse()
        self.assertEqual(resp.status, 401)
        resp.read()
        conn.close()

        # Valid Bearer -> 200; upstream sees normalized Authorization & stripped X-Forwarded-For & Connection: close
        conn = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
        conn.request(
            'GET',
            '/v1/codex/models',
            headers={'Authorization': f'Bearer {key}', 'X-Forwarded-For': '1.2.3.4', 'Connection': 'keep-alive'},
        )
        resp = conn.getresponse()
        self.assertEqual(resp.status, 200)
        data = json.loads(resp.read().decode('utf-8'))
        self.assertEqual(data['auth'], 'Bearer taku-android')
        self.assertIsNone(data['xApiKey'])
        self.assertIsNone(data['xff'])
        self.assertEqual((data['connection'] or '').lower(), 'close')
        conn.close()

        # Valid X-Api-Key -> 200
        conn = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
        conn.request('GET', '/v1/models', headers={'X-Api-Key': key})
        resp = conn.getresponse()
        self.assertEqual(resp.status, 200)
        resp.read()
        conn.close()

    def test_post_content_length_chunked_and_sse_streaming(self):
        key = secrets.token_hex(32)
        port, _ = self.start_gate(key)

        # POST with Content-Length
        payload = json.dumps({'prompt': 'hello taku', 'pad': 'x' * 20000}).encode('utf-8')
        conn = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
        conn.request(
            'POST',
            '/v1/chat/completions',
            body=payload,
            headers={'Authorization': f'Bearer {key}', 'Content-Type': 'application/json'},
        )
        resp = conn.getresponse()
        self.assertEqual(resp.status, 200)
        data = json.loads(resp.read().decode('utf-8'))
        self.assertEqual(data['body'], payload.decode('utf-8'))
        conn.close()

        # POST with Transfer-Encoding: chunked
        with socket.create_connection(('127.0.0.1', port), timeout=5) as s:
            req = (
                f'POST /v1/responses HTTP/1.1\r\n'
                f'Host: 127.0.0.1:{port}\r\n'
                f'Authorization: Bearer {key}\r\n'
                f'Transfer-Encoding: chunked\r\n\r\n'
                f'5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n'
            ).encode('ascii')
            s.sendall(req)
            raw = b''
            while True:
                part = s.recv(4096)
                if not part:
                    break
                raw += part
            self.assertIn(b'200 OK', raw)
            body = json.loads(raw.split(b'\r\n\r\n', 1)[1].decode('utf-8'))
            self.assertEqual(body['body'], 'hello world')
            self.assertTrue(body['chunked'])

        # SSE streaming
        conn = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
        conn.request('GET', '/sse', headers={'Authorization': f'Bearer {key}'})
        resp = conn.getresponse()
        self.assertEqual(resp.status, 200)
        sse_body = resp.read().decode('utf-8')
        self.assertIn('{"chunk":0}', sse_body)
        self.assertIn('{"chunk":2}', sse_body)
        conn.close()

    def test_smuggling_and_startup_fail_closed(self):
        key = secrets.token_hex(32)
        port, _ = self.start_gate(key)

        # Reject combined Content-Length + Transfer-Encoding with 400
        with socket.create_connection(('127.0.0.1', port), timeout=5) as s:
            s.sendall(
                (
                    f'POST /v1/models HTTP/1.1\r\n'
                    f'Host: 127.0.0.1:{port}\r\n'
                    f'Authorization: Bearer {key}\r\n'
                    f'Content-Length: 5\r\n'
                    f'Transfer-Encoding: chunked\r\n\r\n'
                ).encode('ascii')
            )
            raw = s.recv(4096)
            self.assertTrue(raw.startswith(b'HTTP/1.1 400 '), raw)

        # Fail closed on non-loopback listen address
        bad_key = pathlib.Path(self.tmpdir.name) / 'good.key'
        bad_key.write_text(key + '\n', encoding='utf-8')
        res = subprocess.run(
            [str(self.binary)],
            env={
                **os.environ,
                'TAKU_MAGPIE_GATE_LISTEN': '0.0.0.0:3425',
                'TAKU_MAGPIE_GATE_UPSTREAM': '127.0.0.1:3427',
                'TAKU_MAGPIE_GATE_KEY_FILE': str(bad_key),
            },
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(res.returncode, 0)

        # Fail closed on missing or invalid key file
        short_key = pathlib.Path(self.tmpdir.name) / 'short.key'
        short_key.write_text('taku-android\n', encoding='utf-8')
        res = subprocess.run(
            [str(self.binary)],
            env={
                **os.environ,
                'TAKU_MAGPIE_GATE_LISTEN': f'127.0.0.1:{free_port()}',
                'TAKU_MAGPIE_GATE_UPSTREAM': '127.0.0.1:3427',
                'TAKU_MAGPIE_GATE_KEY_FILE': str(short_key),
            },
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(res.returncode, 0)

    def test_child_exit_propagates_for_init_restart(self):
        key = secrets.token_hex(32)
        key_file = pathlib.Path(self.tmpdir.name) / 'child.key'
        key_file.write_text(key + '\n', encoding='utf-8')
        res = subprocess.run(
            [str(self.binary), '/bin/sh', '-c', 'exit 7'],
            env={
                **os.environ,
                'TAKU_MAGPIE_GATE_LISTEN': f'127.0.0.1:{free_port()}',
                'TAKU_MAGPIE_GATE_UPSTREAM': '127.0.0.1:3427',
                'TAKU_MAGPIE_GATE_KEY_FILE': str(key_file),
            },
            capture_output=True,
            text=True,
            timeout=5,
        )
        self.assertEqual(res.returncode, 7)


if __name__ == '__main__':
    unittest.main()
