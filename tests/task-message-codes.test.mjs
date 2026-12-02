// BUG-0057: the broker's task message codes, the messages it writes and the GUI's translations
// stay in step. A broker message without a GUI translation would show in English again.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';

const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');
const broker = read('system/assistant/broker/org/agentos/lab/TaskBroker.java');
const runtime = read('system/assistant/broker/org/agentos/lab/CodexAppServer.java');
const gui = read('system/agent-app/src/model/taskMessage.ts');

const entries = [...broker.matchAll(/Map\.entry\("((?:[^"\\]|\\.)*)", "([A-Z_]+)"\)/g)].map(([, message, code]) => ({message, code}));
const block = name => gui.slice(gui.indexOf(`const ${name}`), gui.indexOf('};', gui.indexOf(`const ${name}`)));
const codesIn = text => new Set([...text.matchAll(/^\s+([A-Z_]+): \[/gm)].map(([, code]) => code));
const brokerNotes = new Set([...(/NOTE_CODES = Map\.of\(([^;]*)\);/.exec(broker)?.[1] ?? '').matchAll(/"([A-Z_]+)"/g)].map(([, code]) => code));

test('every broker message code has a GUI translation and vice versa', () => {
  assert.ok(entries.length >= 10, 'MESSAGE_CODES was found');
  assert.deepEqual(new Set(entries.map(entry => entry.code)), codesIn(block('MESSAGES')));
});

test('every note the broker appends has a GUI translation and vice versa', () => {
  assert.ok(brokerNotes.size >= 2, 'NOTE_CODES was found');
  assert.deepEqual(brokerNotes, codesIn(block('NOTES')));
});

test('every coded message is text the broker actually writes', () => {
  const sources = broker.replace(/MESSAGE_CODES[\s\S]*?\);/, '') + runtime;
  for (const {message} of entries) assert.ok(sources.includes(`"${message}"`), `not written anywhere: ${message}`);
});
