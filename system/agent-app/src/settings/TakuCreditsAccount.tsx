import React, {useCallback, useEffect, useRef, useState} from 'react';
import {ActivityIndicator, Alert, AppState, TextInput, View} from 'react-native';
import {callAgent} from '../native/agent';
import {SecretField, type SecretFieldHandle} from '../native/SecretField';
import type {AccountText} from '../i18n/accounts';
import {colors} from '../theme';
import {Action, Copy, danger, Status, styles, useSecureScreen, useWork, type AccountPalette} from './AccountSettings';

/** `takuAccountRead`: the sanitized `taku_account_state` from TakuAuthManager. */
export type TakuAccountState = {
  authState: 'locked_boot' | 'signed_out' | 'oauth_pending' | 'signed_in' | 'refreshing' | 'expired' | string;
  email?: string | null;
  providerRegistered?: boolean;
  transientOffline?: boolean;
  creditsBalance?: number | null;
};

const idlePollMs = 15_000;
/** States in which the account changes by the second: a browser sign-in or a token refresh. */
const busyStates = ['oauth_pending', 'refreshing'];

/**
 * Taku Credits: Google or email sign-in, balance, refresh and sign-out of an existing taku.ai
 * account. TakuAuthManager owns the session; this view only asks it to act and shows the state it
 * reports. The password is typed into a native field and goes straight to the system gateway.
 */
export function TakuCreditsAccount({palette, t, onChanged}: {palette: AccountPalette; t: AccountText; onChanged?: () => void}) {
  const [account, setAccount] = useState<TakuAccountState | null>(null);
  const [unavailable, setUnavailable] = useState(false);
  const [notice, setNotice] = useState('');
  const [email, setEmail] = useState('');
  const [passwordForm, setPasswordForm] = useState(false);
  const password = useRef<SecretFieldHandle>(null);
  const {busy, error, setError, work, running, mounted, isMounted} = useWork(t);
  const reading = useRef(false);
  const state = useRef('');
  const lastRead = useRef(0);
  const changed = useRef(onChanged);
  useEffect(() => { changed.current = onChanged; }, [onChanged]);

  const show = useCallback((next: TakuAccountState) => {
    if (!isMounted()) return;
    setAccount(next);
    setUnavailable(false);
    if (state.current && state.current !== next.authState) changed.current?.();
    state.current = next.authState;
  }, [isMounted]);

  useEffect(() => {
    let foreground = AppState.currentState === 'active';
    const read = (now = false) => {
      if (!foreground || reading.current || running.current) return;
      if (!now && !busyStates.includes(state.current) && Date.now() - lastRead.current < idlePollMs) return;
      lastRead.current = Date.now();
      reading.current = true;
      void callAgent<TakuAccountState>('takuAccountRead')
        .then(show, () => { if (mounted.current) setUnavailable(true); })
        .finally(() => { reading.current = false; });
    };
    read(true);
    // A Google sign-in finishes in the browser and comes back through the callback activity.
    const timer = setInterval(() => read(), 1000);
    const subscription = AppState.addEventListener('change', next => {
      foreground = next === 'active';
      if (foreground) read(true);
    });
    return () => { clearInterval(timer); subscription.remove(); };
  }, [mounted, running, show]);

  const signedOut = account?.authState === 'signed_out';
  // The password field must not reach screenshots or the recents preview.
  useSecureScreen(signedOut && passwordForm);

  const command = (action: 'takuAccountGoogle' | 'takuAccountCancel' | 'takuAccountRefresh' | 'takuAccountClearExpired', done?: Parameters<AccountText>[0]) =>
    void work(async () => {
      setNotice('');
      show(await callAgent<TakuAccountState>(action));
      if (done && mounted.current) setNotice(t(done));
    });
  const signIn = () => {
    const field = password.current;
    if (!field) return;
    void work(async () => {
      setNotice('');
      if (!email.trim()) throw new Error('TAKU_EMAIL_EMPTY');
      try {
        show(await field.submit<TakuAccountState>('takuAccountLogin', {email: email.trim()}));
      } catch (problem) {
        if (problem instanceof Error && problem.message === 'SECRET_EMPTY') throw new Error('TAKU_PASSWORD_EMPTY');
        throw problem;
      }
      if (mounted.current) setPasswordForm(false);
    });
  };
  const signOut = () => Alert.alert(t('takuSignOutTitle'), t('takuSignOutBody'), [
    {text: t('cancel'), style: 'cancel'},
    {text: t('takuSignOut'), style: 'destructive', onPress: () => void work(async () => {
      setNotice('');
      show(await callAgent<TakuAccountState>('takuAccountLogout'));
      if (mounted.current) setNotice(t('takuSignedOutNotice'));
    })},
  ]);

  const signedIn = account?.authState === 'signed_in' || account?.authState === 'refreshing';
  const balance = typeof account?.creditsBalance === 'number'
    ? t('takuBalance', {balance: account.creditsBalance.toFixed(2)}) : t('takuBalanceUnknown');
  const availability = !account ? '' : account.transientOffline ? t('takuOffline')
    : account.providerRegistered ? t('takuAvailable') : t('takuConnecting');

  return <View style={styles.block}>
    <Copy color={palette.ink} size={16} medium>{t('takuTitle')}</Copy>
    <Copy color={palette.sub} size={13}>{t('takuIntro')}</Copy>
    {!account && !unavailable ? <ActivityIndicator color={colors.brand}/> : null}
    {unavailable ? <Copy color={danger}>{t('statusUnavailable')}</Copy> : null}
    {account?.authState === 'locked_boot' ? <Copy color={palette.sub}>{t('takuLocked')}</Copy> : null}
    {signedIn ? <>
      <Copy color={palette.ink} size={15} medium>{t('takuSignedInAs', {email: account?.email || ''})}</Copy>
      <Copy color={palette.ink} size={20} medium>{balance}</Copy>
      <Copy color={account?.transientOffline ? danger : palette.sub} size={13}>{availability}</Copy>
      <Action palette={palette} label={t('takuRefresh')} disabled={busy} onPress={() => command('takuAccountRefresh', 'takuRefreshed')}/>
      <Action palette={palette} destructive label={t('takuSignOut')} disabled={busy} onPress={signOut}/>
    </> : null}
    {account?.authState === 'oauth_pending' ? <>
      <Copy color={palette.sub}>{t('takuPending')}</Copy>
      <Action palette={palette} destructive label={t('cancelSignIn')} disabled={busy} onPress={() => command('takuAccountCancel')}/>
    </> : null}
    {account?.authState === 'expired' ? <>
      <Copy color={danger}>{t('takuExpired')}</Copy>
      <Action palette={palette} primary label={t('takuSignInAgain')} disabled={busy} onPress={() => command('takuAccountClearExpired')}/>
    </> : null}
    {signedOut ? <>
      <Copy color={palette.sub}>{t('takuSignedOut')}</Copy>
      <Action palette={palette} primary label={t('takuGoogle')} disabled={busy} onPress={() => command('takuAccountGoogle')}/>
      {passwordForm ? <View style={[styles.key, {borderColor: palette.line}]}>
        <View style={[styles.field, {borderColor: palette.line}]}>
          <TextInput value={email} onChangeText={setEmail} placeholder={t('takuEmailField')} placeholderTextColor={palette.sub}
            autoCapitalize="none" autoComplete="email" autoCorrect={false} keyboardType="email-address" inputMode="email"
            textContentType="username" style={[styles.input, {color: palette.ink, fontFamily: 'TakuChinese'}]}/>
        </View>
        <View style={[styles.field, {borderColor: palette.line}]}>
          <SecretField ref={password} placeholder={t('takuPasswordField')} textColor={palette.ink} placeholderColor={palette.sub}
            onSubmitEditing={signIn} style={styles.input}/>
        </View>
        <View style={styles.pair}>
          <View style={styles.half}><Action palette={palette} label={t('cancel')} disabled={busy} onPress={() => { setPasswordForm(false); setError(''); }}/></View>
          <View style={styles.half}><Action palette={palette} primary label={t('takuEmailSignIn')} disabled={busy} onPress={signIn}/></View>
        </View>
      </View> : <Action palette={palette} label={t('takuEmailSignIn')} disabled={busy} onPress={() => { setNotice(''); setPasswordForm(true); }}/>}
    </> : null}
    <Status busy={busy} error={error} notice={notice} palette={palette} t={t}/>
  </View>;
}
