package org.agentos.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView.ScaleType;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONObject;
import java.util.function.Consumer;

/** Inline requirement for the same native session, shared by full-screen and floating previews. */
public final class WorkspaceRequirementView extends LinearLayout {
    private static final String CHAT_APPEARANCE = "taku_chat_appearance";
    private final ComposerSurface composerSurface;
    private final EditText input;
    private final ImageButton send;
    private final LayoutParams sendSize;
    private final TextView status;
    private final SharedPreferences preferences;
    private final String draftKey;
    private final WorkspaceExecutionRequest request;
    private JSONObject last = new JSONObject();
    private final ContentObserver appearanceObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) { applyAppearance(); }
    };
    private Consumer<Boolean> editingChanged;
    private Runnable attentionRequired;
    private boolean active, updating;
    private boolean inputChinese;
    private String appliedDraftRevision;
    private final Runnable expireAcceptedNotice = this::expireAcceptedNotice;
    private void expireAcceptedNotice() {
        if (active && last.optString("status").equals("accepted")) {
            status.setText(""); status.setVisibility(GONE);
        }
    }

    public WorkspaceRequirementView(Context context, JSONObject lease) {
        this(context, lease, NativeClient::async);
    }
    WorkspaceRequirementView(Context context, JSONObject lease, WorkspaceExecutionRequest.Transport transport) {
        super(context); setOrientation(VERTICAL);
        preferences = context.getSharedPreferences("workspace-interactions", Context.MODE_PRIVATE);
        draftKey = WorkspaceExecutionRequest.identity(lease) + ".requirementDraft";
        LinearLayout row = new LinearLayout(context);
        row.setBaselineAligned(false);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(12), dp(12), dp(12));
        composerSurface = new ComposerSurface(getResources().getDisplayMetrics().density);
        row.setBackground(composerSurface);

        input = new EditText(context);
        input.setBackground(null);
        input.setIncludeFontPadding(false);
        input.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        input.setHint(R.string.workspace_interaction_requirement_hint);
        input.setContentDescription(context.getString(R.string.workspace_interaction_requirement_hint));
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinimumHeight(dp(40));
        input.setMaxHeight(dp(144));
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4000)});
        input.setText(preferences.getString(draftKey, ""));
        applyInputTypography();
        inputChinese = TakuText.isChinese(input.getText());
        appliedDraftRevision = preferences.getString(draftKey + ".revision", "");
        row.addView(input, new LayoutParams(0, -2, 1));
        send = new ImageButton(context);
        send.setScaleType(ScaleType.FIT_CENTER);
        send.setColorFilter(color(R.color.taku_ink));
        GradientDrawable sendSurface = new GradientDrawable();
        sendSurface.setShape(GradientDrawable.OVAL);
        sendSurface.setColor(color(R.color.taku_brand));
        send.setBackground(new RippleDrawable(ColorStateList.valueOf(0x261B1B1B), sendSurface, null));
        send.setPadding(dp(11), dp(11), dp(11), dp(11));
        send.setContentDescription(context.getString(R.string.workspace_interaction_send));
        sendSize = new LayoutParams(dp(40), dp(40));
        row.addView(send, sendSize);
        addView(row);
        applyAppearance();
        status = new TextView(context); status.setTextColor(color(R.color.workspace_viewer_secondary));
        status.setIncludeFontPadding(false); status.setPadding(dp(4), dp(8), dp(4), 0);
        status.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        ChatDesign.text(status, ChatDesign.Role.META); status.setVisibility(GONE); addView(status);
        request = new WorkspaceExecutionRequest(context, lease, "addRequirement", this::receipt, transport);
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable value) {
                boolean chinese = TakuText.isChinese(value);
                if (chinese != inputChinese) {
                    inputChinese = chinese;
                    // Typography changes in place: do not replace the Editable or selection.
                    applyInputTypography();
                }
                if (!updating) {
                    appliedDraftRevision = java.util.UUID.randomUUID().toString();
                    preferences.edit().putString(draftKey, value.toString())
                            .putString(draftKey + ".revision", appliedDraftRevision).apply();
                }
                updateControls();
            }
        });
        input.setOnFocusChangeListener((view, focused) -> { if (editingChanged != null) editingChanged.accept(focused); });
        send.setOnClickListener(view -> {
            if (WorkspaceExecutionRequest.unresolved(last)) { request.refresh(); return; }
            String text = input.getText().toString().trim();
            if (text.isEmpty()) return;
            // Repeated taps cannot generate a new operation while its receipt is unresolved.
            String revision = preferences.getString(draftKey + ".revision", "");
            if (revision.isEmpty()) {
                revision = java.util.UUID.randomUUID().toString();
                if (!preferences.edit().putString(draftKey + ".revision", revision).commit()) return;
            }
            request.submit(text, revision);
        });
        updateControls();
    }
    public void setOnEditingChanged(Consumer<Boolean> listener) { editingChanged = listener; }
    public void setOnAttentionRequired(Runnable listener) {
        attentionRequired = listener;
        if (listener != null && needsAttention()) listener.run();
    }
    public boolean needsAttention() {
        JSONObject saved = request.receipt();
        return WorkspaceExecutionRequest.unresolved(last) || WorkspaceExecutionRequest.unresolved(saved)
                || requiresAttention(last) || requiresAttention(saved);
    }
    private boolean requiresAttention(JSONObject record) {
        return record.optString("status").equals("unknown") || record.optBoolean("requiresReconciliation")
                || record.optString("status").equals("failed");
    }
    public void focusInput() {
        if (!input.isEnabled()) return;
        input.requestFocus();
        input.post(() -> {
            if (!isAttachedToWindow() || !isShown() || !input.hasFocus()) return;
            android.graphics.Rect caret = new android.graphics.Rect(); input.getDrawingRect(caret);
            input.requestRectangleOnScreen(caret, true);
            ((android.view.inputmethod.InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE))
                    .showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        });
    }
    /** Pass the allocated host height after its keyboard/safe-area insets, in pixels. */
    public void setAvailableHeight(int heightPx) {
        int cap = dp(heightPx > 0 && heightPx < dp(500) ? 96 : 144);
        if (input.getMaxHeight() != cap) { input.setMaxHeight(cap); requestLayout(); }
    }
    public void stop() { active = false; removeCallbacks(expireAcceptedNotice); request.stop(); if (editingChanged != null) editingChanged.accept(false); }
    public void start() {
        restoreLatestDraft();
        if (active) return;
        active = true;
        request.start();
    }
    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getContext().getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(CHAT_APPEARANCE), false, appearanceObserver);
        applyAppearance();
        start();
    }

    @Override protected void onDetachedFromWindow() {
        getContext().getContentResolver().unregisterContentObserver(appearanceObserver);
        stop();
        super.onDetachedFromWindow();
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        boolean multiline = input.getLineCount() > 1;
        int radius = dp(multiline ? 24 : 32);
        if (composerSurface.getCornerRadius() != radius) composerSurface.setCornerRadius(radius);
        sendSize.gravity = multiline ? Gravity.BOTTOM : Gravity.CENTER_VERTICAL;
    }

    private void applyAppearance() {
        boolean light = "light".equals(Settings.Secure.getString(getContext().getContentResolver(), CHAT_APPEARANCE));
        composerSurface.setColor(color(light ? R.color.workspace_composer_light_surface : R.color.workspace_composer_dark_surface));
        input.setTextColor(color(light ? R.color.workspace_composer_light_text : R.color.workspace_composer_dark_text));
        input.setHintTextColor(color(light ? R.color.workspace_composer_light_hint : R.color.workspace_composer_dark_hint));
    }

    private void applyInputTypography() {
        ChatDesign.text(input, ChatDesign.Role.BODY);
        // TextView adds line spacing between lines. Include the remaining leading in the padding.
        int leading = Math.max(0, Math.round(input.getLineSpacingExtra()));
        int top = leading / 2;
        input.setPadding(0, dp(8) + top, 0, dp(8) + leading - top);
    }

    private void restoreLatestDraft() {
        String revision = preferences.getString(draftKey + ".revision", "");
        String saved = preferences.getString(draftKey, "");
        if (revision.equals(appliedDraftRevision) && saved.equals(input.getText().toString())) return;
        appliedDraftRevision = revision;
        // Full-screen can survive behind the floating surface. Refresh only a changed draft;
        // never replace the live Editable or its selection for an unchanged lifecycle callback.
        if (!saved.equals(input.getText().toString())) {
            int start = input.getSelectionStart(), end = input.getSelectionEnd();
            updating = true;
            input.setText(saved);
            if (start >= 0 && end >= 0) input.setSelection(Math.min(start, saved.length()), Math.min(end, saved.length()));
            updating = false;
        }
        updateControls();
    }

    private void receipt(JSONObject record) {
        removeCallbacks(expireAcceptedNotice);
        last = record;
        String state = record.optString("status");
        if (state.equals("accepted")) {
            String sent = record.optString("text");
            if (!record.optString("draftRevision").isEmpty()
                    && record.optString("draftRevision").equals(preferences.getString(draftKey + ".revision", ""))
                    && input.getText().toString().trim().equals(sent)) {
                updating = true; input.setText(""); updating = false;
                appliedDraftRevision = java.util.UUID.randomUUID().toString();
                preferences.edit().putString(draftKey, "")
                        .putString(draftKey + ".revision", appliedDraftRevision).apply();
                input.clearFocus();
                ((android.view.inputmethod.InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE))
                        .hideSoftInputFromWindow(input.getWindowToken(), 0);
            }
            long remaining = acceptedNoticeRemaining(record, System.currentTimeMillis());
            if (remaining > 0) {
                status.setText(R.string.workspace_interaction_requirement_accepted);
                postDelayed(expireAcceptedNotice, remaining);
            } else status.setText("");
        } else if (state.equals("pending")) status.setText(R.string.workspace_interaction_sending);
        else if (state.equals("unknown") || record.optBoolean("requiresReconciliation")) status.setText(R.string.workspace_interaction_unknown);
        else if (state.equals("failed")) status.setText(error(getContext(), record.optString("error")));
        else status.setText("");
        ChatDesign.text(status, ChatDesign.Role.META);
        status.setVisibility(status.length() == 0 ? GONE : VISIBLE);
        updateControls();
        if (active && attentionRequired != null && requiresAttention(record)) attentionRequired.run();
    }
    static long acceptedNoticeRemaining(JSONObject record, long now) {
        JSONObject receipt = record.optJSONObject("receipt");
        long acceptedAt = receipt == null ? 0 : receipt.optLong("acceptedAt", 0);
        long age = now - acceptedAt;
        return record.optString("status").equals("accepted") && acceptedAt > 0 && age >= 0 && age < 6000 ? 6000 - age : 0;
    }
    private void updateControls() {
        if (request == null) return;
        boolean pending = last.optString("status").equals("pending");
        boolean unknown = last.optString("status").equals("unknown") || last.optBoolean("requiresReconciliation");
        input.setEnabled(!pending && !unknown);
        boolean hasText = TextUtils.getTrimmedLength(input.getText()) > 0;
        boolean enabled = unknown || hasText && !request.busy();
        send.setVisibility(unknown || hasText ? VISIBLE : GONE);
        send.setEnabled(enabled);
        send.setAlpha(enabled ? 1f : 0.35f);
        boolean retry = last.optString("status").equals("failed") && !last.optBoolean("requiresReconciliation")
                && last.optString("text").equals(input.getText().toString().trim());
        send.setContentDescription(getContext().getString(unknown ? R.string.workspace_interaction_check_status
                : retry ? R.string.workspace_interaction_retry_requirement : R.string.workspace_interaction_send));
        send.setTooltipText(send.getContentDescription());
        send.setImageResource(unknown ? R.drawable.ic_taku_refresh : R.drawable.ic_taku_arrow_up);
    }
    static String error(Context context, String error) {
        int resource = switch (error) {
            case "WORKSPACE_MODEL_DISCONNECTED" -> R.string.workspace_interaction_model_disconnected;
            case "WORKSPACE_MODEL_UNAVAILABLE" -> R.string.workspace_interaction_model_unavailable;
            case "WORKSPACE_MODEL_CHECK_TIMEOUT" -> R.string.workspace_interaction_model_timeout;
            case "WORKSPACE_IMAGE_MODEL_REQUIRED" -> R.string.workspace_interaction_image_model_required;
            default -> 0;
        };
        if (resource != 0) return context.getString(resource);
        resource = error.contains("DRAFT_SUPERSEDED")
                ? R.string.workspace_interaction_draft_changed
                : error.contains("RETURN_AND_CONTINUE_FIRST") || error.contains("USER_CONTROL") || error.contains("PAUSED")
                ? R.string.workspace_interaction_return_first
                : error.contains("WAITING_FOR_USER") || error.contains("REQUEST_PENDING")
                ? R.string.workspace_interaction_answer_first
                : error.contains("GENERATION") || error.contains("REVISION") || error.contains("CHANGED")
                ? R.string.workspace_interaction_changed
                : R.string.workspace_interaction_failed;
        return context.getString(resource);
    }
    private static final class ComposerSurface extends GradientDrawable {
        private final float halfStroke;
        private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix rimMatrix = new Matrix();
        private final LinearGradient rimGradient = new LinearGradient(0, 0, 1, 1,
                new int[] {0x7AFFFFFF, 0x14FFFFFF, 0x05FFFFFF, 0x3DFFFFFF},
                new float[] {0f, 0.35f, 0.65f, 1f}, Shader.TileMode.CLAMP);

        ComposerSurface(float density) {
            halfStroke = density / 2f;
            rim.setStyle(Paint.Style.STROKE);
            rim.setStrokeWidth(density);
            rim.setShader(rimGradient);
        }

        @Override protected void onBoundsChange(Rect bounds) {
            super.onBoundsChange(bounds);
            rimMatrix.setScale(bounds.width(), bounds.height());
            rimMatrix.postTranslate(bounds.left, bounds.top);
            rimGradient.setLocalMatrix(rimMatrix);
        }

        @Override public void draw(Canvas canvas) {
            super.draw(canvas);
            Rect bounds = getBounds();
            float radius = Math.min(getCornerRadius(), Math.min(bounds.width(), bounds.height()) / 2f) - halfStroke;
            if (radius <= 0f) return;
            canvas.drawRoundRect(bounds.left + halfStroke, bounds.top + halfStroke,
                    bounds.right - halfStroke, bounds.bottom - halfStroke, radius, radius, rim);
        }
    }

    private int color(int resource) { return ChatDesign.color(getContext(), resource); }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
