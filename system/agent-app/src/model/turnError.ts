/**
 * The chat banner's view of a failed turn (BUG-0055). The runtime keeps the provider's full
 * error, which the Agent and CLI read as is; the banner leads with a short localized summary and
 * keeps the full text behind "Show details", so a gateway's diagnostics (loopback URLs, whole
 * model catalogs) never take over the conversation.
 */
export type TurnErrorKind = 'model' | 'auth' | 'rateLimit' | 'context' | 'network' | 'server' | 'other';

export type TurnError = {
  kind: TurnErrorKind;
  /** One or two lines for the banner. */
  summary: string;
  /** The full error for the details view; empty when the summary already is the whole error. */
  detail: string;
};

/** A plain error at most this long, without a URL, is shown as it is. */
const SHORT_ERROR = 160;

const KINDS: [TurnErrorKind, RegExp][] = [
  ['model', /knows no model|model[_ ]not[_ ]found|unknown model|no such model|model .{0,80}(?:does not exist|is not available|unavailable|not supported)/i],
  ['auth', /\b(?:401|403)\b|unauthori[sz]ed|forbidden|invalid[_ ]api[_ ]key|incorrect api key|authentication|not signed in/i],
  ['rateLimit', /\b429\b|rate[_ -]?limit|too many requests|insufficient[_ ]quota|quota exceeded|usage limit/i],
  ['context', /context[_ ](?:length|window)|maximum context|too many tokens|prompt is too long|input is too long/i],
  ['network', /connection (?:refused|reset|closed)|econnrefused|econnreset|timed? ?out|unreachable|failed to connect|could not connect|stream disconnected|network error|\bdns\b/i],
  ['server', /\b5\d\d\b|internal server error|bad gateway|service unavailable|gateway timeout|overloaded/i],
];

// Each fits the banner's two lines on a phone.
const SUMMARIES: Record<TurnErrorKind, [string, string]> = {
  model: ['The selected model is unavailable. Choose another one in Taku AI settings.', '所选模型不可用，请在 Taku AI 设置中重新选择。'],
  auth: ['The model service rejected the sign-in or API key. Check Taku AI settings.', '模型服务拒绝了登录或 API Key，请检查 AI 设置。'],
  rateLimit: ['The model service is rate-limited or out of quota. Try again later.', '模型服务限流或额度不足，请稍后重试。'],
  context: ['This conversation is too long for the model. Start a new one.', '会话超出模型上下文长度，请新建会话继续。'],
  network: ['Could not reach the model service. Check the network and try again.', '无法连接模型服务，请检查网络后重试。'],
  server: ['The model service ran into a problem. Try again later.', '模型服务出现异常，请稍后重试。'],
  other: ['This turn failed. Try again, or show details.', '本轮请求失败，请重试或展开详情。'],
};

export function turnErrorKind(raw: string): TurnErrorKind {
  for (const [kind, pattern] of KINDS) if (pattern.test(raw)) return kind;
  return 'other';
}

export function turnError(raw: string, zh: boolean): TurnError {
  const text = raw.trim();
  const kind = turnErrorKind(text);
  // Short, plain messages (often written by Taku itself) already read well.
  if (kind === 'other' && text.length <= SHORT_ERROR && !/https?:\/\/|\n/.test(text)) return {kind, summary: text, detail: ''};
  return {kind, summary: SUMMARIES[kind][zh ? 1 : 0], detail: text};
}

/**
 * Identifies one runtime error for dismissal (BUG-0056): the conversation, its latest turn and
 * the text. The runtime keeps a turn's error until the next turn starts, so a refresh reads the
 * same key and stays dismissed, while a later failure, even with the same text, shows again.
 */
export function turnErrorKey(threadId: string | undefined, turnIds: readonly string[] | undefined, error: string): string {
  if (!error) return '';
  return [threadId ?? '', turnIds?.[turnIds.length - 1] ?? '', error].join('\n');
}
