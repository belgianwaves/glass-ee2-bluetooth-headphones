package com.bw.glass.headphonebridge;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * Standalone hands-free Bluetooth HFP phone call HUD for Glass EE2 (`640x360`):
 * - Incoming / Waiting call: Tap to answer, Swipe down to decline.
 * - Active / Outgoing call: Tap to mute/unmute Glass mic, Swipe forward/back to hide HUD,
 *   Swipe down to hang up.
 */
public final class HfpCallActivity extends Activity implements HeadphoneBridgeService.CallListener {
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private GestureDetector gestureDetector;
    private AudioManager audioManager;
    private boolean micMutedByCall;
    private boolean endingScheduled;

    private TextView badgeDot;
    private TextView badgeLabel;
    private TextView callerTitle;
    private TextView callerSubtitle;
    private TextView hintLabel;

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            HeadphoneBridgeService.CallSnapshot snap = HeadphoneBridgeService.getCurrentCall();
            if (snap != null && snap.state == HeadphoneBridgeService.CALL_STATE_ACTIVE && snap.connectedSinceElapsedMs > 0L) {
                renderSnapshot(snap);
                long elapsedSec = (SystemClock.elapsedRealtime() - snap.connectedSinceElapsedMs) / 1000L;
                if (elapsedSec >= 12L) {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
                uiHandler.postDelayed(this, 1000L);
            }
        }
    };

    public static void launch(Context context) {
        try {
            Intent intent = new Intent(context, HfpCallActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_NO_USER_ACTION);
            context.startActivity(intent);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        );
        setContentView(buildHudView());

        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                return handleTap();
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (e1 == null || e2 == null) return false;
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                if (Math.abs(dy) > Math.abs(dx) && dy > 80f) {
                    return handleSwipeDown();
                } else if (Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > 80f) {
                    return handleSwipeSide();
                }
                return false;
            }
        });

        HeadphoneBridgeService.addCallListener(this);
        onCallChanged(HeadphoneBridgeService.getCurrentCall());
    }

    @Override
    public void onCallChanged(HeadphoneBridgeService.CallSnapshot snapshot) {
        uiHandler.post(() -> {
            uiHandler.removeCallbacks(tickRunnable);
            if (snapshot == null || snapshot.state == HeadphoneBridgeService.CALL_STATE_TERMINATED) {
                restoreMicMuteIfNeeded();
                showEndedAndFinish();
            } else {
                endingScheduled = false;
                renderSnapshot(snapshot);
                if (snapshot.state == HeadphoneBridgeService.CALL_STATE_ACTIVE) {
                    uiHandler.postDelayed(tickRunnable, 1000L);
                } else {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            }
        });
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (gestureDetector != null && gestureDetector.onTouchEvent(ev)) {
            return true;
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (gestureDetector != null && gestureDetector.onTouchEvent(event)) {
            return true;
        }
        return super.onTouchEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            if (handleTap()) return true;
        } else if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (handleSwipeDown()) return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        HeadphoneBridgeService.removeCallListener(this);
        uiHandler.removeCallbacksAndMessages(null);
        if (HeadphoneBridgeService.getCurrentCall() == null) {
            restoreMicMuteIfNeeded();
        }
        super.onDestroy();
    }

    private boolean handleTap() {
        HeadphoneBridgeService.CallSnapshot snap = HeadphoneBridgeService.getCurrentCall();
        if (snap == null) return false;
        if (snap.isIncomingOrWaiting()) {
            HeadphoneBridgeService.acceptIncomingCall();
        } else {
            toggleMicMute();
            renderSnapshot(snap);
        }
        return true;
    }

    private boolean handleSwipeDown() {
        if (HeadphoneBridgeService.getCurrentCall() != null) {
            HeadphoneBridgeService.rejectOrTerminateCall();
        }
        restoreMicMuteIfNeeded();
        finish();
        return true;
    }

    private boolean handleSwipeSide() {
        HeadphoneBridgeService.CallSnapshot snap = HeadphoneBridgeService.getCurrentCall();
        if (snap != null && !snap.isIncomingOrWaiting()) {
            finish();
            return true;
        }
        return false;
    }

    private void toggleMicMute() {
        if (audioManager == null) return;
        micMutedByCall = !micMutedByCall;
        try { audioManager.setMicrophoneMute(micMutedByCall); } catch (Throwable ignored) {}
        try { audioManager.setParameters("hfp_set_mic_mute=" + (micMutedByCall ? 1 : 0)); } catch (Throwable ignored) {}
    }

    private void restoreMicMuteIfNeeded() {
        if (!micMutedByCall || audioManager == null) return;
        micMutedByCall = false;
        try { audioManager.setMicrophoneMute(false); } catch (Throwable ignored) {}
        try { audioManager.setParameters("hfp_set_mic_mute=0"); } catch (Throwable ignored) {}
    }

    private void showEndedAndFinish() {
        if (endingScheduled) return;
        endingScheduled = true;
        setPillColor("#EF4444");
        badgeLabel.setText("CALL ENDED");
        hintLabel.setText("");
        uiHandler.postDelayed(this::finish, 450L);
    }

    private void renderSnapshot(HeadphoneBridgeService.CallSnapshot snap) {
        callerTitle.setText(!snap.number.isEmpty() ? snap.number : "Phone Call");
        String devName = snap.device != null ? snap.device.getName() : null;
        callerSubtitle.setText(devName != null && !devName.isEmpty() ? devName : "Bluetooth Hands-Free");

        if (snap.isIncomingOrWaiting()) {
            setPillColor("#38BDF8");
            badgeLabel.setText("INCOMING CALL");
            hintLabel.setText("Tap to answer  ·  Swipe down to decline");
        } else if (snap.state == HeadphoneBridgeService.CALL_STATE_DIALING
                || snap.state == HeadphoneBridgeService.CALL_STATE_ALERTING) {
            setPillColor("#A855F7");
            badgeLabel.setText("CALLING…");
            hintLabel.setText("Tap to mute mic  ·  Swipe down to hang up");
        } else if (snap.state == HeadphoneBridgeService.CALL_STATE_HELD) {
            setPillColor("#F59E0B");
            badgeLabel.setText("ON HOLD");
            hintLabel.setText("Swipe forward to hide  ·  Swipe down to hang up");
        } else {
            long sec = snap.connectedSinceElapsedMs > 0L
                    ? Math.max(0L, (SystemClock.elapsedRealtime() - snap.connectedSinceElapsedMs) / 1000L)
                    : 0L;
            String dur = String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L);
            if (micMutedByCall) {
                setPillColor("#F59E0B");
                badgeLabel.setText("MIC MUTED  ·  " + dur);
                hintLabel.setText("Tap to unmute  ·  Swipe forward to hide  ·  Swipe down to end");
            } else {
                setPillColor("#34D399");
                badgeLabel.setText("ON CALL  ·  " + dur);
                hintLabel.setText("Tap to mute mic  ·  Swipe forward to hide  ·  Swipe down to end");
            }
        }
    }

    private void setPillColor(String hex) {
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(Color.parseColor(hex));
        badgeDot.setBackground(dot);
    }

    private LinearLayout buildHudView() {
        float d = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.BLACK);
        int padH = Math.round(36 * d);
        int padV = Math.round(24 * d);
        root.setPadding(padH, padV, padH, padV);

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(Math.round(16 * d), Math.round(6 * d), Math.round(16 * d), Math.round(6 * d));
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setShape(GradientDrawable.RECTANGLE);
        pillBg.setCornerRadius(20 * d);
        pillBg.setColor(Color.parseColor("#182232"));
        pillBg.setStroke(Math.max(1, Math.round(d)), Color.parseColor("#334155"));
        pill.setBackground(pillBg);

        badgeDot = new TextView(this);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(Math.round(10 * d), Math.round(10 * d));
        dotLp.rightMargin = Math.round(10 * d);
        badgeDot.setLayoutParams(dotLp);

        badgeLabel = new TextView(this);
        badgeLabel.setTextColor(Color.parseColor("#E2E8F0"));
        badgeLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        badgeLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        badgeLabel.setLetterSpacing(0.08f);

        pill.addView(badgeDot);
        pill.addView(badgeLabel);

        callerTitle = new TextView(this);
        callerTitle.setGravity(Gravity.CENTER);
        callerTitle.setTextColor(Color.WHITE);
        callerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f);
        callerTitle.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        callerTitle.setMaxLines(1);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        titleLp.topMargin = Math.round(22 * d);
        callerTitle.setLayoutParams(titleLp);

        callerSubtitle = new TextView(this);
        callerSubtitle.setGravity(Gravity.CENTER);
        callerSubtitle.setTextColor(Color.parseColor("#94A3B8"));
        callerSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        callerSubtitle.setMaxLines(1);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        subLp.topMargin = Math.round(6 * d);
        callerSubtitle.setLayoutParams(subLp);

        hintLabel = new TextView(this);
        hintLabel.setGravity(Gravity.CENTER);
        hintLabel.setTextColor(Color.parseColor("#CBD5E1"));
        hintLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        hintLp.topMargin = Math.round(34 * d);
        hintLabel.setLayoutParams(hintLp);

        root.addView(pill, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        ));
        root.addView(callerTitle);
        root.addView(callerSubtitle);
        root.addView(hintLabel);
        return root;
    }
}
