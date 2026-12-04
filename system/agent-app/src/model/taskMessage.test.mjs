import assert from 'node:assert/strict';
import test from 'node:test';
import {taskMessage} from './taskMessage.ts';

test('Taku task messages follow the user language (BUG-0057)', () => {
  assert.equal(taskMessage('zh', 'TURN_FAILED', 'This turn failed. Please retry.'), '本轮请求失败，请重试。');
  assert.equal(taskMessage('en', 'TURN_FAILED', 'This turn failed. Please retry.'), 'This turn failed. Please retry.');
  assert.match(taskMessage('zh', 'BROKER_RESTARTED', 'x'), /后台服务已重启/);
  assert.match(taskMessage('zh', 'TURN_TIMED_OUT', 'x'), /超时/);
});

test('a message without a known code is shown as written', () => {
  assert.equal(taskMessage('zh', '', 'The order was placed.'), 'The order was placed.');
  assert.equal(taskMessage('zh', 'SOMETHING_NEW', 'Newer broker text'), 'Newer broker text');
  assert.equal(taskMessage('zh', undefined, '已完成'), '已完成');
});

test('appended notes are localized with their message, in order', () => {
  assert.equal(taskMessage('zh', 'TURN_ENDED', 'x', ['HISTORY_UNSYNCED']), '本轮已结束，实际结果请查看回复。会话记录尚未完全同步，请重新打开会话以刷新。');
  assert.equal(taskMessage('en', 'TURN_ENDED', 'x', ['HISTORY_UNSYNCED']), 'This turn has ended. See the reply for the actual results. History has not fully synchronized. Reopen the conversation to refresh.');
  assert.match(taskMessage('zh', 'TURN_ENDED', 'x', ['HISTORY_UNSYNCED', 'HARNESS_INCOMPLETE']), /同步.*Harness 回执/);
  assert.equal(taskMessage('zh', 'TURN_ENDED', 'English from a newer broker', ['NEWER_NOTE']), 'English from a newer broker');
});

test('the account and damaged-record messages are localized too', () => {
  assert.match(taskMessage('zh', 'NO_ACCOUNT', 'x'), /尚未连接账号/);
  assert.match(taskMessage('zh', 'RECORD_DAMAGED', 'x'), /任务记录已损坏/);
});
