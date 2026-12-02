import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {CYCLE_MS, REST_OPACITY, restPose, thinkingPose} from './dotMatrix.ts';

// The same golden file the Java port is checked against (time, nine opacities, nine scales).
const golden = readFileSync(new URL('../../../island/design/dot-matrix-loader/thinking-golden.csv', import.meta.url), 'utf8')
  .trim().split('\n').filter(line => /^-?\d/.test(line)).map(line => line.split(',').map(Number));

test('the chat loader matches the designer thinking loop frame for frame', () => {
  assert.ok(golden.length > 20);
  for (const [time, ...values] of golden) {
    const pose = thinkingPose(time);
    values.slice(0, 9).forEach((value, i) => assert.ok(Math.abs(pose.opacity[i] - value) < 1e-12, `opacity ${i} at ${time}`));
    values.slice(9).forEach((value, i) => assert.ok(Math.abs(pose.scale[i] - value) < 1e-12, `scale ${i} at ${time}`));
  }
});

test('the loop repeats every cycle and rests in the Figma pattern', () => {
  assert.deepEqual(thinkingPose(137), thinkingPose(137 + 3 * CYCLE_MS));
  assert.deepEqual(restPose().opacity, [...REST_OPACITY]);
});
