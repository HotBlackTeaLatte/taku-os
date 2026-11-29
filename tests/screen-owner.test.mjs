// SPDX-License-Identifier: Apache-2.0
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {run} from '../examples/extensions/screen-owner/index.mjs';

const root = new URL('../', import.meta.url);
const fake = displays => ({
  call: async method => {
    if (method !== 'displays.status') throw new Error(`Unexpected call: ${method}`);
    if (displays instanceof Error) throw displays;
    return displays;
  }
});
const error = (code, message) => Object.assign(new Error(message), {code, retryable: false});
const withAgent = {displayIds: [0, 11], background: {displayId: 11, active: true}};
const only0 = {displayIds: [0], background: null};

test('act: active agent display, nothing requested', async () => {
  const r = await run(fake(withAgent), {});
  assert.deepEqual([r.verdict, r.displayId], ['act', 11]);
  assert.match(r.why, /display 0 stays with the person/);
});
test('act: explicit non-default display', async () => {
  const r = await run(fake(withAgent), {displayId: 11, package: 'com.example.app'});
  assert.deepEqual([r.verdict, r.displayId], ['act', 11]);
});
test('wait: target is display 0', async () => {
  const r = await run(fake(withAgent), {displayId: 0, personApp: 'com.example.chat'});
  assert.deepEqual([r.verdict, r.displayId], ['wait', 0]);
  assert.match(r.why, /com\.example\.chat/);
});
test('wait: target package already on display 0', async () => {
  const r = await run(fake(withAgent), {package: 'com.example.chat', personApp: 'com.example.chat'});
  assert.equal(r.verdict, 'wait');
  assert.match(r.why, /already on display 0/);
});
test('wait: only display 0 exists', async () => {
  const r = await run(fake(only0), {});
  assert.equal(r.verdict, 'wait');
  assert.match(r.why, /Create an agent display/);
});
test('wait: registered agent display exists but is inactive', async () => {
  const r = await run(fake({displayIds: [0], background: {displayId: 11, active: false}}), {});
  assert.equal(r.verdict, 'wait');
});
test('unknown: displays.status fails; error preserved, no invented display', async () => {
  const r = await run(fake(error('DEVICE_REQUIRED', 'Provide Android transport')), {});
  assert.equal(r.verdict, 'unknown');
  assert.equal(r.displayId, null);
  assert.equal(r.errors['displays.status'].code, 'DEVICE_REQUIRED');
  assert.equal(r.observations['displays.status'], undefined);
});
test('unknown: display 0 missing from listing, or requested display absent', async () => {
  assert.equal((await run(fake({displayIds: [11]}), {})).verdict, 'unknown');
  assert.equal((await run(fake(withAgent), {displayId: 7})).verdict, 'unknown');
});
test('unknown: explicit display is listed but does not belong to the agent', async () => {
  const r = await run(fake({...withAgent, displayIds: [0, 7, 11]}), {displayId: 7});
  assert.deepEqual([r.verdict, r.displayId], ['unknown', null]);
});
test('wait: explicit agent display cannot bypass the display 0 package check', async () => {
  const r = await run(fake(withAgent), {displayId: 11, package: 'com.example.chat', personApp: 'com.example.chat'});
  assert.deepEqual([r.verdict, r.displayId], ['wait', 0]);
  assert.match(r.why, /already on display 0/);
});
test('only probes displays.status in a standard shell', async () => {
  const r = await run(fake(withAgent));
  assert.deepEqual(r.observations, {'displays.status': withAgent});
  assert.deepEqual(r.errors, {});
});
test('registry declares only registered read-only methods', async () => {
  const registry = JSON.parse(await readFile(new URL('spec/extensions.json', root), 'utf8'));
  const entry = registry.find(item => item.id === 'screen-owner');
  assert.equal(entry.entrypoint, 'examples/extensions/screen-owner/index.mjs');
  assert.deepEqual(entry.capabilities, ['displays.status']);
  assert.deepEqual(entry.permissions, ['authorized-adb-shell-or-on-device-shell']);
  await readFile(new URL(entry.entrypoint, root));
});
