import test from 'node:test';
import assert from 'node:assert/strict';
import {projectSession} from '../model/session.ts';
import {textFor} from '../i18n/index.ts';
import {workStatusText, workStep} from './workStatus.ts';

// BUG-0061: "First say Checking now. Read the battery, then the Android version, then report both."
const user = {id: 'u', type: 'userMessage', content: [{type: 'text', text: 'First say Checking now. Then read the battery and the Android version.'}]};
const checking = {id: 'c', type: 'agentMessage', phase: 'commentary', text: 'Checking now.'};
const battery = status => ({id: 't1', type: 'commandExecution', command: 'dumpsys battery', status});
const version = status => ({id: 't2', type: 'commandExecution', command: 'getprop ro.build.version.release', status});
const answer = {id: 'a', type: 'agentMessage', phase: 'final_answer', text: 'Battery: 97%\nAndroid version: 17'};
const reply = (items, running = true) => projectSession({thread: {id: 'thread', turns: [{id: 'turn', status: running ? 'inProgress' : 'completed',
  items: [user, ...items]}]}, native: running ? {activeTurnId: 'turn'} : {}}).blocks[1];
const status = (block, language = 'zh') => { const step = workStep(block); return step && workStatusText(step, key => textFor(language)(key)); };

test('the status follows each step as it happens and only the answer is shown', () => {
  assert.equal(status(reply([])), '处理中…');
  assert.equal(status(reply([checking, battery('inProgress')])), '运行命令中…');
  assert.equal(status(reply([checking, battery('inProgress')]), 'en'), 'Run command…');
  assert.equal(status(reply([checking, battery('completed'), version('completed')])), '处理中…', 'between steps');
  const done = reply([checking, battery('completed'), version('completed'), answer], false);
  assert.deepEqual(done.parts.map(part => part.text), ['Battery: 97%\nAndroid version: 17'], 'the progress message is not shown');
  assert.equal(done.text, 'Battery: 97%\nAndroid version: 17');
});

test('nothing is shown once the turn has ended, nor while the answer itself is being written', () => {
  assert.equal(workStep(reply([checking, battery('completed'), answer], false)), null);
  assert.equal(workStep({...reply([checking, battery('failed')]), status: 'failed'}), null);
  const streaming = reply([checking, battery('completed'), {id: 'a', type: 'agentMessage', phase: 'final_answer', text: 'Battery: 9'}]);
  assert.equal(streaming.parts.at(-1).active, true);
  assert.equal(workStep(streaming), null);
});

test('reasoning in progress reads as thinking', () => {
  const thinking = projectSession({thread: {id: 'thread', turns: [{id: 'turn', status: 'inProgress',
    items: [user, {id: 'r', type: 'reasoning', summary: ['Planning']}]}]}, native: {activeTurnId: 'turn'}}).blocks[1];
  assert.equal(thinking.thinking?.active, true);
  assert.equal(status(thinking, 'en'), 'Thinking…');
  assert.equal(status(thinking), '思考中…');
});

test('a finished reply without an answer shows its last progress message instead of nothing', () => {
  const unanswered = reply([checking, battery('completed')], false);
  assert.deepEqual(unanswered.parts.map(part => part.text), ['Checking now.']);
  assert.deepEqual(reply([checking, battery('inProgress')]).parts, [], 'not while the turn is still running');
});
