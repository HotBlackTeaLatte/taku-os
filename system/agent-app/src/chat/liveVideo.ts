import type {ChatTextKey} from './chatText';
import type {LiveTalkState, LiveVideoState} from './useLiveTalk';

export type LiveVideoSource = 'none' | 'screen' | 'camera';

/** The video button cycles off → screen → camera → off. */
export function nextVideoSource(current: LiveVideoSource): LiveVideoSource {
  return current === 'none' ? 'screen' : current === 'screen' ? 'camera' : 'none';
}

/** Video is offered only by providers whose engine driver streams frames, on a live, unmuted connection. */
export function liveVideoSupported(provider: string | null | undefined, lifecycle: string | undefined, muted: boolean | undefined): boolean {
  return provider === 'moss-live' && lifecycle === 'active' && !muted;
}

/** Accessibility label key describing what the next press does. */
export function liveVideoLabel(current: LiveVideoSource, supported: boolean) {
  if (!supported) return 'liveVideoUnavailable' as const;
  return current === 'none' ? 'liveVideoShareScreen' as const : current === 'screen' ? 'liveVideoUseCamera' as const : 'liveVideoStop' as const;
}

/** Human-visible status for the current Live video state, including switching, throttle, privacy mask and errors. */
export function liveVideoStatus(video: LiveVideoState | null | undefined): {key: ChatTextKey; tone: 'normal' | 'warn' | 'error'} | null {
  if (!video) return null;
  const phase = video.phase ?? (video.active ? 'active' : video.masked ? 'masked' : video.reason === 'NETWORK_THROTTLED' ? 'paused' : video.reason ? 'error' : 'off');
  if (phase === 'switching') {
    return {key: video.source === 'camera' ? 'liveVideoSwitchingCamera' : 'liveVideoSwitchingScreen', tone: 'normal'};
  }
  if (phase === 'paused' || video.reason === 'NETWORK_THROTTLED') {
    return {key: 'liveVideoThrottled', tone: 'warn'};
  }
  if (phase === 'masked' || video.masked) {
    if (video.reason === 'FLAG_SECURE') return {key: 'liveVideoMaskedSecure', tone: 'warn'};
    if (video.reason === 'STANDBY') return {key: 'liveVideoMaskedStandby', tone: 'normal'};
    return {key: 'liveVideoMasked', tone: 'normal'};
  }
  if (phase === 'error' || (video.source === 'none' && !!video.reason)) {
    if (video.reason === 'PERMISSION_DENIED') return {key: 'liveVideoPermissionDenied', tone: 'error'};
    return {key: 'liveVideoFailed', tone: 'error'};
  }
  if (phase === 'active' && video.source !== 'none') {
    return {key: video.source === 'camera' ? 'liveVideoSharingCamera' : 'liveVideoSharingScreen', tone: 'normal'};
  }
  return null;
}

export type LiveConnectionBanner = {
  key: ChatTextKey;
  params?: Record<string, string | number>;
  tone: 'normal' | 'warn' | 'error';
  action: 'fal' | 'audioSettings' | 'reconnect' | null;
};

/** Maps authoritative LiveTalkState (connecting, reconnecting, signal quality, errors) to visible UI copy and action. */
export function liveConnectionBanner(state: LiveTalkState | null | undefined): LiveConnectionBanner | null {
  if (!state || state.lifecycle === 'closed') return null;
  if (state.setup === 'fal') {
    return {key: 'liveFalKeyMissing', tone: 'error', action: 'fal'};
  }
  if (state.lifecycle === 'connecting') {
    const conn = state.connection;
    if (conn?.phase === 'reconnecting' && conn.attempt > 0) {
      return {key: 'liveReconnecting', params: {attempt: conn.attempt, max: conn.maxAttempts || 3}, tone: 'warn', action: null};
    }
    if (conn?.phase === 'handshaking') {
      return {key: 'liveHandshaking', tone: 'normal', action: null};
    }
    return {key: 'liveConnecting', tone: 'normal', action: null};
  }
  if (state.lifecycle === 'disconnected' || state.lifecycle === 'failed') {
    switch (state.error) {
      case 'PROVIDER_BILLING': return {key: 'liveErrBilling', tone: 'error', action: 'audioSettings'};
      case 'PROVIDER_AUTH_FAILED': return {key: 'liveErrAuth', tone: 'error', action: 'audioSettings'};
      case 'PROVIDER_NOT_CONFIGURED':
      case 'PROVIDER_REMOVED': return {key: 'liveErrNotConfigured', tone: 'error', action: 'audioSettings'};
      case 'PROVIDER_RATE_LIMITED': return {key: 'liveErrRateLimited', tone: 'warn', action: 'reconnect'};
      case 'PROVIDER_PROTOCOL_ERROR': return {key: 'liveErrProtocol', tone: 'error', action: 'reconnect'};
      case 'PROVIDER_REJECTED': return {key: 'liveErrRejected', tone: 'error', action: 'audioSettings'};
      case 'CONNECT_TIMEOUT': return {key: 'liveErrTimeout', tone: 'error', action: 'reconnect'};
      case 'NETWORK_FAILED':
      case 'PROVIDER_DISCONNECTED':
      case 'SESSION_EXPIRED': return {key: 'liveErrNetwork', tone: 'error', action: 'reconnect'};
      case 'PERMISSION_DENIED': return {key: 'liveErrPermission', tone: 'error', action: 'audioSettings'};
      case 'AEC_UNAVAILABLE': return {key: 'liveErrAec', tone: 'error', action: null};
      case 'DEVICE_LOCKED': return {key: 'liveErrLocked', tone: 'warn', action: 'reconnect'};
      case 'BATTERY_LOW': return {key: 'liveErrBattery', tone: 'warn', action: 'reconnect'};
      case 'STANDBY_LIMIT': return {key: 'liveErrStandbyLimit', tone: 'warn', action: 'reconnect'};
      default: return {key: state.lifecycle === 'disconnected' ? 'liveDisconnected' : 'liveFailed', tone: 'error', action: 'reconnect'};
    }
  }
  if (state.lifecycle === 'active' && !state.muted) {
    const conn = state.connection;
    // MOSS-Live reconnects inside the Audio Engine; the session stays active meanwhile, through the
    // new connection's handshake, and the last RTT is stale until it is connected again.
    if (conn?.phase === 'reconnecting' || conn?.phase === 'connecting' || conn?.phase === 'handshaking') {
      return {key: 'liveReconnectingEngine', tone: 'warn', action: null};
    }
    if (conn?.quality === 'poor') {
      return conn.rttMs != null
        ? {key: 'liveSignalWeak', params: {rtt: conn.rttMs}, tone: 'warn', action: null}
        : {key: 'liveSignalPoor', tone: 'warn', action: null};
    }
    if (conn?.rttMs != null) {
      return {key: 'liveSignalGood', params: {rtt: conn.rttMs}, tone: 'normal', action: null};
    }
  }
  return null;
}

export function formatLiveTemplate(template: string, params?: Record<string, string | number>): string {
  if (!params) return template;
  return Object.entries(params).reduce((acc, [k, v]) => acc.replaceAll(`{${k}}`, String(v)), template);
}
