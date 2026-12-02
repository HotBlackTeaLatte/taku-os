import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdirSync, mkdtempSync, readdirSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';

const builder = fileURLToPath(new URL('../tooling/app-kit/menu-app/build.sh', import.meta.url));
const compilerFiles = ['ecj.jar', 'd8.dex', 'android.jar', 'android.classes.jar',
  'apksigner.dex', 'debug.pk8', 'debug.x509.pem'];
const nativeTools = ['aapt', 'aapt2', 'zipalign'];

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'menu build '));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  const compiler = join(root, 'compiler');
  const native = join(root, 'native');
  writeFileSync(join(root, 'menu.json'), '{}');
  const run = arg => spawnSync('sh', [builder, arg], {
    cwd: root, encoding: 'utf8',
    env: {PATH: process.env.PATH, TMPDIR: root, APP_KIT_TOOLCHAIN_DIR: compiler, APP_KIT_NATIVE_DIR: native},
  });
  return {root, compiler, native, run};
}

test('preflight and build report every missing dependency before creating a project', t => {
  const {root, compiler, native, run} = fixture(t);
  const expected = [
    ...compilerFiles.map(name => 'APP_KIT_MISSING=toolchain_file PATH=' + join(compiler, name)),
    ...nativeTools.map(name => 'APP_KIT_MISSING=executable PATH=' + join(native, name)),
    'APP_KIT_MISSING=library_dir PATH=' + join(native, 'lib'),
  ];
  for (const arg of ['--check-env', 'menu.json']) {
    const result = run(arg);
    assert.equal(result.status, 69, result.stderr);
    assert.equal(result.stdout, '');
    const lines = result.stderr.trimEnd().split('\n');
    assert.deepEqual(lines.filter(line => line.startsWith('APP_KIT_MISSING=')), expected);
    assert.ok(lines.includes('APP_KIT_STATUS=missing_files'));
    assert.match(result.stderr, /APP_KIT_TOOLCHAIN_DIR/);
    assert.match(result.stderr, /APP_KIT_NATIVE_DIR/);
    assert.deepEqual(readdirSync(root), ['menu.json']);
  }
});

test('preflight accepts custom tool directories and requires executable native files', t => {
  const {root, compiler, native, run} = fixture(t);
  mkdirSync(compiler);
  mkdirSync(join(native, 'lib'), {recursive: true});
  for (const name of compilerFiles) writeFileSync(join(compiler, name), '');
  for (const name of nativeTools) writeFileSync(join(native, name), '#!/bin/sh\nexit 99\n', {mode: 0o755});
  const before = readdirSync(root, {recursive: true}).sort();
  const ready = run('--check-env');
  assert.equal(ready.status, 0, ready.stderr);
  assert.equal(ready.stdout.trimEnd(), 'APP_KIT_STATUS=files_present');
  assert.equal(ready.stderr, '');
  assert.deepEqual(readdirSync(root, {recursive: true}).sort(), before);

  rmSync(join(native, 'zipalign'));
  writeFileSync(join(native, 'zipalign'), '', {mode: 0o644});
  const incomplete = run('--check-env');
  assert.equal(incomplete.status, 69, incomplete.stderr);
  assert.deepEqual(incomplete.stderr.split('\n').filter(line => line.startsWith('APP_KIT_MISSING=')),
    ['APP_KIT_MISSING=executable PATH=' + join(native, 'zipalign')]);
});
