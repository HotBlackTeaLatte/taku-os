package org.agentos.assistant;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Handles the taku-account://auth/callback OAuth PKCE redirect inside org.agentos.assistant.
 * Theme.NoDisplay requires finish() before onResume(), so the code exchange runs on the
 * application context after this activity is gone, and the Taku AI page opens straight away to
 * follow the account state.
 */
public final class TakuAccountCallbackActivity extends Activity {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "taku-account-callback");
        thread.setDaemon(true);
        return thread;
    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handle(getIntent());
        finish();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handle(intent);
        finish();
    }

    private void handle(Intent intent) {
        Uri data = intent == null ? null : intent.getData();
        String callbackUrl = data == null ? null : data.toString();
        if (callbackUrl == null || callbackUrl.isEmpty()) return;
        Context app = getApplicationContext();
        TakuAccountTokenServer.ensureStarted(app);
        if (!AgentFrontendLauncher.openRoute(this, "/system-ai?section=account")) {
            AgentFrontendLauncher.showUnavailable(this, R.string.taku_settings_unavailable);
        }
        IO.execute(() -> {
            int message;
            try {
                TakuAuthManager.get(app).completeGoogleOAuthCallback(callbackUrl);
                message = R.string.taku_account_signed_in;
            } catch (Exception e) {
                message = describeError(e.getMessage());
            }
            int finalMessage = message;
            new Handler(Looper.getMainLooper()).post(
                    () -> Toast.makeText(app, finalMessage, Toast.LENGTH_LONG).show());
        });
    }

    private static int describeError(String code) {
        if ("ERR_IMPLICIT_FLOW_REJECTED".equals(code)) return R.string.taku_account_oauth_implicit;
        if ("ERR_OAUTH_EXPIRED".equals(code)) return R.string.taku_account_oauth_expired;
        if ("ERR_OAUTH_CANCELLED".equals(code)) return R.string.taku_account_oauth_cancelled;
        if ("ERR_OAUTH_STATE_INVALID".equals(code)) return R.string.taku_account_oauth_state;
        if ("ERR_TRANSIENT_OFFLINE".equals(code)) return R.string.taku_account_offline;
        return R.string.taku_account_sign_in_failed;
    }
}
