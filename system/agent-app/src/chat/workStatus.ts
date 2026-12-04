/**
 * The live work status under a reply (BUG-0061): one short line naming what Taku is doing right
 * now, after the nine-dot loader. It follows the work step by step and is gone once the turn ends;
 * finished tool calls are not listed.
 */
import {activityName, type Activity, type MessageBlock} from '../model/session.ts';

export type WorkStep = {kind: 'tool'; activity: Activity} | {kind: 'thinking'} | {kind: 'working'};

/** What the reply is doing now, or null when nothing should show (finished, or its text is streaming). */
export function workStep(block: Pick<MessageBlock, 'role' | 'active' | 'status' | 'activity' | 'parts' | 'thinking'>): WorkStep | null {
  if (block.role !== 'assistant' || !block.active || ['completed', 'failed', 'stopped'].includes(block.status)) return null;
  // Text being written is its own progress.
  if (block.parts.some(part => part.active && part.text)) return null;
  for (let i = block.activity.length - 1; i >= 0; i--) {
    if (block.activity[i].status === 'running') return {kind: 'tool', activity: block.activity[i]};
  }
  if (block.thinking?.active) return {kind: 'thinking'};
  return {kind: 'working'};
}

export function workStatusText(step: WorkStep, translate: (key: string) => string): string {
  if (step.kind === 'tool') return translate('workStep').replace('{step}', () => activityName(step.activity, translate));
  return translate(step.kind === 'thinking' ? 'workThinking' : 'working');
}
