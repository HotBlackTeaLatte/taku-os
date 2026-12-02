/**
 * The nine-dot "thinking" loader shown while Taku builds an app (Dynamic Island capsule), for the
 * chat's work status (BUG-0061). A port of `DotMatrixLoader.java`, itself the designer's
 * `system/island/design/dot-matrix-loader/pose.ts` thinking loop; checked against the same
 * `thinking-golden.csv`. Geometry is fixed (a 16 × 16 grid of r 2 dots at 2, 8, 14); only each
 * dot's opacity and scale change. Index is row * 3 + column.
 */
export const CYCLE_MS = 1000;
const CLOCKWISE = [1, 2, 5, 8, 7, 6, 3, 0];
/** The resting pattern (reduced motion): Figma's content tokens. */
export const REST_OPACITY = [0.92, 0.48, 0.24, 0.92, 0.8, 0.64, 0.92, 0.48, 0.24] as const;

export type Pose = {opacity: number[]; scale: number[]};

export function restPose(): Pose {
  return {opacity: [...REST_OPACITY], scale: REST_OPACITY.map(() => 1)};
}

const wrap = (value: number) => ((value % CYCLE_MS) + CYCLE_MS) % CYCLE_MS;

function hit(pose: Pose, dot: number, since: number, peak: number, attack: number, hold: number, decay: number, grow: number) {
  let level: number;
  if (since < attack) { const x = since / attack; level = 1 - (1 - x) * (1 - x); }
  else {
    const fading = since - attack - hold;
    const x = fading / decay;
    level = fading <= 0 ? 1 : x < 1 ? Math.pow(1 - x, 1.6) : 0;
  }
  if (level <= 0) return;
  const base = dot === 4 ? 0.86 : 0.08;
  pose.opacity[dot] = Math.max(pose.opacity[dot], base + (peak - base) * level);
  pose.scale[dot] = Math.max(pose.scale[dot], 1 + grow * level);
}

/** The pose at [timeMs]: a lit dot runs clockwise round a steady centre, one lap a second. */
export function thinkingPose(timeMs: number): Pose {
  const now = wrap(timeMs);
  const pose: Pose = {opacity: [], scale: []};
  for (let i = 0; i < 9; i++) { pose.opacity.push(i === 4 ? 0.86 : 0.08); pose.scale.push(1); }
  for (let step = 0; step < 8; step++) {
    const since = wrap(now - step * 125);
    hit(pose, CLOCKWISE[step], since, 0.66, 40, 50, 110, 0.03);
    hit(pose, 4, since, 0.92, 40, 0, 80, 0);
  }
  for (let i = 0; i < 9; i++) pose.scale[i] = Math.min(1.1, Math.max(0.85, pose.scale[i]));
  return pose;
}
