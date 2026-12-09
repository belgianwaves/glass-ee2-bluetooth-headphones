package com.bw.glass.headphonebridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.Parcelable;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Bridges Android 8.1's `A2dpSinkService` / `A2dpMediaBrowserService` AND `HeadsetClientService`
 * on Google Glass EE2 so Glass behaves like Glass Explorer Edition (XE) with persistent
 * `Phone calls` (`HFP 1.6 Hands-Free Client`) and `Media audio` (`A2DP Sink` + `AVRCP`).
 */
public final class HeadphoneBridgeService extends Service {
    private static final String TAG = "GlassHeadphoneBridge";
    private static final String CHANNEL_ID = "glass_a2dp_headphone_bridge";
    private static final int NOTIFICATION_ID = 1108;

    private static final int PROFILE_A2DP_SINK = 11;
    private static final int PROFILE_HEADSET_CLIENT = 16;
    private static final int PRIORITY_ON = 100;
    private static final int STATE_PLAYING = 10;
    private static final int STATE_NOT_PLAYING = 11;
    private static final int HFP_AUDIO_STATE_DISCONNECTED = 0;
    private static final int HFP_AUDIO_STATE_CONNECTED = 2;

    private static final long SDP_READY_POLL_MS = 150L;
    private static final long SDP_READY_TIMEOUT_MS = 4500L;
    private static final long SDP_POST_BIND_SETTLE_MS = 650L;
    private static final long POST_STARTUP_HFP_RECONNECT_MS = 1600L;
    private static final long POST_STARTUP_SINK_RECONNECT_MS = 2500L;

    public static final int CALL_STATE_ACTIVE = 0;
    public static final int CALL_STATE_HELD = 1;
    public static final int CALL_STATE_DIALING = 2;
    public static final int CALL_STATE_ALERTING = 3;
    public static final int CALL_STATE_INCOMING = 4;
    public static final int CALL_STATE_WAITING = 5;
    public static final int CALL_STATE_TERMINATED = 7;
    private static final int CALL_ACCEPT_NONE = 0;

    private static final ParcelUuid UUID_AUDIO_SOURCE =
            ParcelUuid.fromString("0000110a-0000-1000-8000-00805f9b34fb");
    private static final ParcelUuid UUID_AUDIO_SINK =
            ParcelUuid.fromString("0000110b-0000-1000-8000-00805f9b34fb");
    private static final ParcelUuid UUID_HFP_HF =
            ParcelUuid.fromString("0000111e-0000-1000-8000-00805f9b34fb");
    private static final ParcelUuid UUID_HFP_AG =
            ParcelUuid.fromString("0000111f-0000-1000-8000-00805f9b34fb");
    private static final ParcelUuid UUID_HSP_AG =
            ParcelUuid.fromString("00001112-0000-1000-8000-00805f9b34fb");

    private static final String ACTION_A2DP_SINK_CONNECTION_STATE_CHANGED =
            "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED";
    private static final String ACTION_A2DP_SINK_PLAYING_STATE_CHANGED =
            "android.bluetooth.a2dp-sink.profile.action.PLAYING_STATE_CHANGED";
    private static final String ACTION_HFP_CLIENT_CONNECTION_STATE_CHANGED =
            "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED";
    private static final String ACTION_HFP_CLIENT_AUDIO_STATE_CHANGED =
            "android.bluetooth.headsetclient.profile.action.AUDIO_STATE_CHANGED";
    private static final String ACTION_HFP_CLIENT_CALL_CHANGED =
            "android.bluetooth.headsetclient.profile.action.AG_CALL_CHANGED";
    private static final String EXTRA_HFP_CLIENT_CALL =
            "android.bluetooth.headsetclient.extra.CALL";

    private static final ComponentName MBS_COMPONENT = new ComponentName(
            "com.android.bluetooth",
            "com.android.bluetooth.a2dpsink.mbs.A2dpMediaBrowserService"
    );
    private static final ComponentName HFP_CLIENT_COMPONENT = new ComponentName(
            "com.android.bluetooth",
            "com.android.bluetooth.hfpclient.HeadsetClientService"
    );

    public static final class CallSnapshot {
        public final BluetoothDevice device;
        public final Object callObj;
        public final String number;
        public final int state;
        public final long connectedSinceElapsedMs;

        CallSnapshot(BluetoothDevice device, Object callObj, String number, int state, long connectedSinceElapsedMs) {
            this.device = device;
            this.callObj = callObj;
            this.number = number != null ? number : "";
            this.state = state;
            this.connectedSinceElapsedMs = connectedSinceElapsedMs;
        }

        public boolean isIncomingOrWaiting() {
            return state == CALL_STATE_INCOMING || state == CALL_STATE_WAITING;
        }
    }

    public interface CallListener {
        void onCallChanged(CallSnapshot snapshot);
    }

    private static volatile HeadphoneBridgeService activeInstance;
    private static volatile CallSnapshot currentCall;
    private static final CopyOnWriteArrayList<CallListener> callListeners = new CopyOnWriteArrayList<>();

    public static CallSnapshot getCurrentCall() {
        return currentCall;
    }

    public static void addCallListener(CallListener l) {
        callListeners.addIfAbsent(l);
    }

    public static void removeCallListener(CallListener l) {
        callListeners.remove(l);
    }

    public static boolean acceptIncomingCall() {
        HeadphoneBridgeService inst = activeInstance;
        return inst != null && inst.doAcceptCall();
    }

    public static boolean rejectOrTerminateCall() {
        HeadphoneBridgeService inst = activeInstance;
        return inst != null && inst.doRejectOrTerminateCall();
    }

    private static void publishCallSnapshot(CallSnapshot snap) {
        currentCall = snap;
        for (CallListener l : callListeners) {
            try {
                l.onCallChanged(snap);
            } catch (Throwable ignored) {
            }
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private MediaBrowser mediaBrowser;
    private MediaController mediaController;
    private BluetoothProfile sinkProxy;
    private BluetoothProfile hfpProxy;
    private boolean sinkBindingInFlight;
    private boolean hfpBindingInFlight;
    private boolean receiverRegistered;
    private boolean pendingPlayGrant;
    private boolean waitingForSdpRecords;
    private long sdpWaitDeadlineElapsedMs;
    private long proxiesReadySinceElapsedMs;
    private long activeCallStartElapsedMs;

    private final Runnable reconnectHfpAfterStartup = new Runnable() {
        @Override
        public void run() {
            reconnectProfileOnceIfDisconnected(hfpProxy, "HFP Client");
        }
    };

    private final Runnable reconnectSinkAfterStartup = new Runnable() {
        @Override
        public void run() {
            reconnectProfileOnceIfDisconnected(sinkProxy, "A2DP Sink");
        }
    };

    private final Runnable sdpReadinessPoll = new Runnable() {
        @Override
        public void run() {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || adapter.getState() != BluetoothAdapter.STATE_ON) {
                waitingForSdpRecords = false;
                return;
            }
            bindProxiesIfNeeded();
            boolean ready = areHeadsetSdpRecordsReady(adapter);
            long now = SystemClock.elapsedRealtime();
            if (ready || now >= sdpWaitDeadlineElapsedMs) {
                waitingForSdpRecords = false;
                Log.i(TAG, "Headset SDP readiness gate complete (ready=" + ready + ") — enabling SCAN_MODE_CONNECTABLE");
                ensureConnectableScanMode(true);
                connectBrowserIfNeeded();
                schedulePostStartupHeadsetReconnect();
            } else {
                mainHandler.postDelayed(this, SDP_READY_POLL_MS);
            }
        }
    };

    public static boolean isGlassMateInstalled(Context context) {
        try {
            context.getPackageManager().getPackageInfo("com.bw.glassmate.app", 0);
            return true;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    public static void start(Context context) {
        Intent svc = new Intent(context, HeadphoneBridgeService.class);
        context.startForegroundService(svc);
    }

    private final BluetoothProfile.ServiceListener profileListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile == PROFILE_A2DP_SINK) {
                sinkBindingInFlight = false;
                sinkProxy = proxy;
                Log.i(TAG, "Bound BluetoothA2dpSink profile proxy");
                updateProxiesReadyTimestamp();
                syncSinkFromProxy(proxy);
            } else if (profile == PROFILE_HEADSET_CLIENT) {
                hfpBindingInFlight = false;
                hfpProxy = proxy;
                Log.i(TAG, "Bound BluetoothHeadsetClient profile proxy");
                updateProxiesReadyTimestamp();
                syncHfpFromProxy(proxy);
            }
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile == PROFILE_A2DP_SINK) {
                sinkBindingInFlight = false;
                sinkProxy = null;
                proxiesReadySinceElapsedMs = 0L;
                Log.w(TAG, "BluetoothA2dpSink profile proxy disconnected");
            } else if (profile == PROFILE_HEADSET_CLIENT) {
                hfpBindingInFlight = false;
                hfpProxy = null;
                proxiesReadySinceElapsedMs = 0L;
                activeCallStartElapsedMs = 0L;
                publishCallSnapshot(null);
                Log.w(TAG, "BluetoothHeadsetClient profile proxy disconnected");
            }
        }
    };

    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (ACTION_A2DP_SINK_CONNECTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                Log.i(TAG, "A2DP Sink connection state=" + state + " device=" + (dev != null ? dev.getAddress() : "null"));

                if (state == BluetoothProfile.STATE_CONNECTED) {
                    if (dev != null) {
                        ensureProfilePriorityOn(dev, sinkProxy, "A2DP Sink");
                    }
                    exitDiscoverableIfActive();
                    ensureConnectableScanMode(false);
                    connectBrowserIfNeeded();
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    ensureConnectableScanMode(true);
                    mainHandler.postDelayed(() -> ensureConnectableScanMode(true), 1200L);
                }
            } else if (ACTION_HFP_CLIENT_CONNECTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                Log.i(TAG, "HFP Client connection state=" + state + " device=" + (dev != null ? dev.getAddress() : "null"));

                if (state == BluetoothProfile.STATE_CONNECTED) {
                    if (dev != null) {
                        ensureProfilePriorityOn(dev, hfpProxy, "HFP Client");
                        refreshHfpCalls(dev, true);
                    }
                    exitDiscoverableIfActive();
                    ensureConnectableScanMode(false);
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    activeCallStartElapsedMs = 0L;
                    publishCallSnapshot(null);
                    ensureConnectableScanMode(true);
                    mainHandler.postDelayed(() -> ensureConnectableScanMode(true), 1200L);
                }
            } else if (ACTION_HFP_CLIENT_AUDIO_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, HFP_AUDIO_STATE_DISCONNECTED);
                Log.i(TAG, "HFP Client SCO audio state=" + state);
                if (state == HFP_AUDIO_STATE_CONNECTED) {
                    ensureSpeakerRouteForCall();
                }
            } else if (ACTION_HFP_CLIENT_CALL_CHANGED.equals(action)) {
                Parcelable callObj = intent.getParcelableExtra(EXTRA_HFP_CLIENT_CALL);
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (dev == null && callObj != null) {
                    dev = extractCallDevice(callObj);
                }
                handleCallChanged(dev, callObj);
            } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                mainHandler.postDelayed(() -> ensureConnectableScanMode(true), 400L);
                mainHandler.postDelayed(() -> ensureConnectableScanMode(true), 1500L);
            } else if (ACTION_A2DP_SINK_PLAYING_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, STATE_NOT_PLAYING);
                Log.i(TAG, "A2DP Sink playing state=" + state);
                if (state == STATE_PLAYING) {
                    grantSinkAudioFocus();
                }
            } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_ON) {
                    proxiesReadySinceElapsedMs = 0L;
                    gateScanModeUntilSdpReady();
                } else if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                    waitingForSdpRecords = false;
                    proxiesReadySinceElapsedMs = 0L;
                    mainHandler.removeCallbacks(sdpReadinessPoll);
                    cancelPostStartupHeadsetReconnect();
                    activeCallStartElapsedMs = 0L;
                    publishCallSnapshot(null);
                    releaseProxies();
                    disconnectBrowser();
                }
            } else if (BluetoothAdapter.ACTION_SCAN_MODE_CHANGED.equals(action)) {
                int mode = intent.getIntExtra(BluetoothAdapter.EXTRA_SCAN_MODE, BluetoothAdapter.SCAN_MODE_NONE);
                if (mode == BluetoothAdapter.SCAN_MODE_NONE && !waitingForSdpRecords) {
                    mainHandler.postDelayed(() -> ensureConnectableScanMode(true), 250L);
                }
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                int bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE);
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (bondState == BluetoothDevice.BOND_BONDED && dev != null) {
                    ensureProfilePriorityOn(dev, sinkProxy, "A2DP Sink");
                    ensureProfilePriorityOn(dev, hfpProxy, "HFP Client");
                    exitDiscoverableIfActive();
                }
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        startMinimalForegroundNotification();
        if (isGlassMateInstalled(this)) {
            Log.i(TAG, "GlassMate detected — stopping standalone bridge service.");
            stopSelf();
            return;
        }
        activeInstance = this;
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_A2DP_SINK_CONNECTION_STATE_CHANGED);
        filter.addAction(ACTION_A2DP_SINK_PLAYING_STATE_CHANGED);
        filter.addAction(ACTION_HFP_CLIENT_CONNECTION_STATE_CHANGED);
        filter.addAction(ACTION_HFP_CLIENT_AUDIO_STATE_CHANGED);
        filter.addAction(ACTION_HFP_CLIENT_CALL_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        registerReceiver(btReceiver, filter);
        receiverRegistered = true;
        gateScanModeUntilSdpReady();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (isGlassMateInstalled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        activeInstance = this;
        gateScanModeUntilSdpReady();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (activeInstance == this) {
            activeInstance = null;
        }
        waitingForSdpRecords = false;
        mainHandler.removeCallbacks(sdpReadinessPoll);
        cancelPostStartupHeadsetReconnect();
        if (receiverRegistered) {
            try {
                unregisterReceiver(btReceiver);
            } catch (Throwable ignored) {
            }
            receiverRegistered = false;
        }
        releaseProxies();
        disconnectBrowser();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /**
     * AdapterService broadcasts STATE_ON before child ProfileServices (A2dpSinkService and
     * HeadsetClientService) finish registering 0x110B and 0x111E in Fluoride's sdp_db.
     * Hold SCAN_MODE_NONE during that brief window so a paired phone cannot page-connect and
     * cache an incomplete SDP record list missing Phone calls or Media audio.
     */
    private void gateScanModeUntilSdpReady() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || adapter.getState() != BluetoothAdapter.STATE_ON) return;
        bindProxiesIfNeeded();
        if (areHeadsetSdpRecordsReady(adapter)) {
            waitingForSdpRecords = false;
            mainHandler.removeCallbacks(sdpReadinessPoll);
            ensureConnectableScanMode(true);
            connectBrowserIfNeeded();
            schedulePostStartupHeadsetReconnect();
            return;
        }
        waitingForSdpRecords = true;
        sdpWaitDeadlineElapsedMs = SystemClock.elapsedRealtime() + SDP_READY_TIMEOUT_MS;
        if (adapter.getScanMode() != BluetoothAdapter.SCAN_MODE_NONE
                && adapter.getScanMode() != BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
            invokeSetScanMode(adapter, BluetoothAdapter.SCAN_MODE_NONE, 0);
        }
        mainHandler.removeCallbacks(sdpReadinessPoll);
        mainHandler.postDelayed(sdpReadinessPoll, SDP_READY_POLL_MS);
    }

    private void updateProxiesReadyTimestamp() {
        boolean needSink = isA2dpSinkServiceAvailable();
        boolean needHfp = isHfpClientServiceAvailable();
        boolean bound = (!needSink || sinkProxy != null) && (!needHfp || hfpProxy != null);
        if (bound) {
            if (proxiesReadySinceElapsedMs == 0L) {
                proxiesReadySinceElapsedMs = SystemClock.elapsedRealtime();
            }
        } else {
            proxiesReadySinceElapsedMs = 0L;
        }
    }

    private boolean areHeadsetSdpRecordsReady(BluetoothAdapter adapter) {
        boolean needSink = isA2dpSinkServiceAvailable();
        boolean needHfp = isHfpClientServiceAvailable();
        if (!needSink && !needHfp) return true;
        if ((needSink && sinkProxy == null) || (needHfp && hfpProxy == null)) {
            return false;
        }
        updateProxiesReadyTimestamp();
        if (proxiesReadySinceElapsedMs == 0L
                || SystemClock.elapsedRealtime() - proxiesReadySinceElapsedMs < SDP_POST_BIND_SETTLE_MS) {
            return false;
        }
        try {
            Method getUuids = BluetoothAdapter.class.getMethod("getUuids");
            ParcelUuid[] uuids = (ParcelUuid[]) getUuids.invoke(adapter);
            if (uuids == null) return false;
            boolean hasSink = !needSink;
            boolean hasHfp = !needHfp;
            for (ParcelUuid u : uuids) {
                if (UUID_AUDIO_SINK.equals(u)) hasSink = true;
                if (UUID_HFP_HF.equals(u)) hasHfp = true;
            }
            return hasSink && hasHfp;
        } catch (Throwable t) {
            return true;
        }
    }

    private void exitDiscoverableIfActive() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || adapter.getState() != BluetoothAdapter.STATE_ON) return;
        try {
            if (adapter.getScanMode() == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
                boolean ok = invokeSetScanMode(adapter, BluetoothAdapter.SCAN_MODE_CONNECTABLE, 120);
                Log.i(TAG, "Exited SCAN_MODE_CONNECTABLE_DISCOVERABLE after bond/connect -> " + ok);
            }
        } catch (Throwable ignored) {
        }
    }

    private void schedulePostStartupHeadsetReconnect() {
        cancelPostStartupHeadsetReconnect();
        mainHandler.postDelayed(reconnectHfpAfterStartup, POST_STARTUP_HFP_RECONNECT_MS);
        mainHandler.postDelayed(reconnectSinkAfterStartup, POST_STARTUP_SINK_RECONNECT_MS);
    }

    private void cancelPostStartupHeadsetReconnect() {
        mainHandler.removeCallbacks(reconnectHfpAfterStartup);
        mainHandler.removeCallbacks(reconnectSinkAfterStartup);
    }

    private void reconnectProfileOnceIfDisconnected(BluetoothProfile proxy, String label) {
        if (proxy == null) return;
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || adapter.getState() != BluetoothAdapter.STATE_ON) return;
        try {
            List<BluetoothDevice> connected = proxy.getConnectedDevices();
            if (connected != null && !connected.isEmpty()) return;
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null || bonded.isEmpty()) return;
            Method connectMethod = proxy.getClass().getMethod("connect", BluetoothDevice.class);
            for (BluetoothDevice dev : bonded) {
                if (!isCandidatePhoneOrAudioSource(dev)) continue;
                ensureProfilePriorityOn(dev, proxy, label);
                Object ok = connectMethod.invoke(proxy, dev);
                Log.i(TAG, "Post-startup one-shot " + label + " reconnect to " + dev.getAddress() + " -> " + ok);
                break;
            }
        } catch (Throwable t) {
            Log.w(TAG, "reconnectProfileOnceIfDisconnected(" + label + ") failed: " + t.getMessage());
        }
    }

    private void ensureSpeakerRouteForCall() {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null && !am.isSpeakerphoneOn()) {
                am.setSpeakerphoneOn(true);
                Log.i(TAG, "Routed HFP voice call audio to Glass temple speaker");
            }
        } catch (Throwable t) {
            Log.w(TAG, "ensureSpeakerRouteForCall failed: " + t.getMessage());
        }
    }

    private void startMinimalForegroundNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Bluetooth Headset Bridge",
                    NotificationManager.IMPORTANCE_MIN
            );
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent btSettings = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
        PendingIntent pi = PendingIntent.getActivity(this, 0, btSettings, PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Bluetooth Headset Mode Active (Calls + Media)")
                .setContentText("Tap to open Bluetooth pairing settings")
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        startForeground(NOTIFICATION_ID, n);
    }

    private boolean isA2dpSinkServiceAvailable() {
        try {
            Intent intent = new Intent("android.media.browse.MediaBrowserService");
            intent.setComponent(MBS_COMPONENT);
            return getPackageManager().resolveService(intent, 0) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean isHfpClientServiceAvailable() {
        try {
            Intent intent = new Intent("android.bluetooth.IBluetoothHeadsetClient");
            intent.setComponent(HFP_CLIENT_COMPONENT);
            return getPackageManager().resolveService(intent, 0) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private void bindProxiesIfNeeded() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) return;
        if (sinkProxy == null && !sinkBindingInFlight && isA2dpSinkServiceAvailable()) {
            try {
                sinkBindingInFlight = adapter.getProfileProxy(this, profileListener, PROFILE_A2DP_SINK);
            } catch (Throwable t) {
                sinkBindingInFlight = false;
                Log.w(TAG, "getProfileProxy(A2DP_SINK) failed: " + t.getMessage());
            }
        }
        if (hfpProxy == null && !hfpBindingInFlight && isHfpClientServiceAvailable()) {
            try {
                hfpBindingInFlight = adapter.getProfileProxy(this, profileListener, PROFILE_HEADSET_CLIENT);
            } catch (Throwable t) {
                hfpBindingInFlight = false;
                Log.w(TAG, "getProfileProxy(HEADSET_CLIENT) failed: " + t.getMessage());
            }
        }
    }

    private void releaseProxies() {
        sinkBindingInFlight = false;
        hfpBindingInFlight = false;
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        BluetoothProfile sp = sinkProxy;
        sinkProxy = null;
        if (sp != null && adapter != null) {
            try { adapter.closeProfileProxy(PROFILE_A2DP_SINK, sp); } catch (Throwable ignored) {}
        }
        BluetoothProfile hp = hfpProxy;
        hfpProxy = null;
        if (hp != null && adapter != null) {
            try { adapter.closeProfileProxy(PROFILE_HEADSET_CLIENT, hp); } catch (Throwable ignored) {}
        }
    }

    private void syncSinkFromProxy(BluetoothProfile proxy) {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null) {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null) {
                    for (BluetoothDevice dev : bonded) {
                        if (isCandidatePhoneOrAudioSource(dev)) {
                            ensureProfilePriorityOn(dev, proxy, "A2DP Sink");
                        }
                    }
                }
            }
            List<BluetoothDevice> connected = proxy.getConnectedDevices();
            if (connected != null && !connected.isEmpty()) {
                Method isPlaying = proxy.getClass().getMethod("isA2dpPlaying", BluetoothDevice.class);
                for (BluetoothDevice dev : connected) {
                    if (Boolean.TRUE.equals(isPlaying.invoke(proxy, dev))) {
                        grantSinkAudioFocus();
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "syncSinkFromProxy failed: " + t.getMessage());
        }
    }

    private void syncHfpFromProxy(BluetoothProfile proxy) {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null) {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null) {
                    for (BluetoothDevice dev : bonded) {
                        if (isCandidatePhoneOrAudioSource(dev)) {
                            ensureProfilePriorityOn(dev, proxy, "HFP Client");
                        }
                    }
                }
            }
            List<BluetoothDevice> connected = proxy.getConnectedDevices();
            if (connected != null) {
                for (BluetoothDevice dev : connected) {
                    refreshHfpCalls(dev, true);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "syncHfpFromProxy failed: " + t.getMessage());
        }
    }

    private void handleCallChanged(BluetoothDevice dev, Object callObj) {
        CallSnapshot prev = currentCall;
        if (dev != null && callObj != null) {
            int state = extractCallState(callObj);
            String number = extractCallNumber(callObj);
            Log.i(TAG, "AG_CALL_CHANGED state=" + state + " number=" + number + " dev=" + dev.getAddress());
            if (state != CALL_STATE_TERMINATED) {
                ensureSpeakerRouteForCall();
                if (state == CALL_STATE_ACTIVE && activeCallStartElapsedMs == 0L) {
                    activeCallStartElapsedMs = SystemClock.elapsedRealtime();
                } else if (state != CALL_STATE_ACTIVE && state != CALL_STATE_HELD) {
                    activeCallStartElapsedMs = 0L;
                }
                CallSnapshot snap = new CallSnapshot(dev, callObj, number, state, activeCallStartElapsedMs);
                publishCallSnapshot(snap);
                if (prev == null || (snap.isIncomingOrWaiting() && !prev.isIncomingOrWaiting())) {
                    HfpCallActivity.launch(this);
                }
                return;
            }
        }
        if (dev != null && refreshHfpCalls(dev, false)) {
            return;
        }
        activeCallStartElapsedMs = 0L;
        publishCallSnapshot(null);
    }

    private boolean refreshHfpCalls(BluetoothDevice dev, boolean launchOnNew) {
        BluetoothProfile proxy = hfpProxy;
        if (proxy == null || dev == null) return false;
        try {
            Method getCalls = proxy.getClass().getMethod("getCurrentCalls", BluetoothDevice.class);
            List<?> list = (List<?>) getCalls.invoke(proxy, dev);
            if (list != null) {
                for (Object c : list) {
                    if (c == null) continue;
                    int st = extractCallState(c);
                    if (st != CALL_STATE_TERMINATED) {
                        ensureSpeakerRouteForCall();
                        if (st == CALL_STATE_ACTIVE && activeCallStartElapsedMs == 0L) {
                            activeCallStartElapsedMs = SystemClock.elapsedRealtime();
                        }
                        CallSnapshot prev = currentCall;
                        CallSnapshot snap = new CallSnapshot(dev, c, extractCallNumber(c), st, activeCallStartElapsedMs);
                        publishCallSnapshot(snap);
                        if (launchOnNew && prev == null) {
                            HfpCallActivity.launch(this);
                        }
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "refreshHfpCalls failed: " + t.getMessage());
        }
        return false;
    }

    private boolean doAcceptCall() {
        BluetoothProfile proxy = hfpProxy;
        CallSnapshot snap = currentCall;
        if (proxy == null || snap == null) return false;
        try {
            ensureSpeakerRouteForCall();
            Method m = proxy.getClass().getMethod("acceptCall", BluetoothDevice.class, int.class);
            return Boolean.TRUE.equals(m.invoke(proxy, snap.device, CALL_ACCEPT_NONE));
        } catch (Throwable t) {
            Log.w(TAG, "acceptCall failed: " + t.getMessage());
            return false;
        }
    }

    private boolean doRejectOrTerminateCall() {
        BluetoothProfile proxy = hfpProxy;
        CallSnapshot snap = currentCall;
        if (proxy == null || snap == null) return false;
        try {
            if (snap.isIncomingOrWaiting()) {
                Method m = proxy.getClass().getMethod("rejectCall", BluetoothDevice.class);
                return Boolean.TRUE.equals(m.invoke(proxy, snap.device));
            } else {
                Class<?> callCls = Class.forName("android.bluetooth.BluetoothHeadsetClientCall");
                Method m = proxy.getClass().getMethod("terminateCall", BluetoothDevice.class, callCls);
                boolean ok = Boolean.TRUE.equals(m.invoke(proxy, snap.device, snap.callObj));
                if (!ok && snap.callObj != null) {
                    ok = Boolean.TRUE.equals(m.invoke(proxy, snap.device, new Object[]{null}));
                }
                return ok;
            }
        } catch (Throwable t) {
            Log.w(TAG, "rejectOrTerminateCall failed: " + t.getMessage());
            return false;
        }
    }

    private static int extractCallState(Object callObj) {
        try {
            Object res = callObj.getClass().getMethod("getState").invoke(callObj);
            return (res instanceof Integer) ? (Integer) res : CALL_STATE_TERMINATED;
        } catch (Throwable ignored) {
            return CALL_STATE_TERMINATED;
        }
    }

    private static String extractCallNumber(Object callObj) {
        try {
            Object res = callObj.getClass().getMethod("getNumber").invoke(callObj);
            return (res instanceof String) ? ((String) res).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static BluetoothDevice extractCallDevice(Object callObj) {
        try {
            Object res = callObj.getClass().getMethod("getDevice").invoke(callObj);
            return (res instanceof BluetoothDevice) ? (BluetoothDevice) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void ensureProfilePriorityOn(BluetoothDevice device, BluetoothProfile proxy, String label) {
        if (proxy == null || device == null) return;
        try {
            Method getPrio = proxy.getClass().getMethod("getPriority", BluetoothDevice.class);
            Object curObj = getPrio.invoke(proxy, device);
            int current = (curObj instanceof Integer) ? (Integer) curObj : -1;
            if (current != PRIORITY_ON) {
                Method setPrio = proxy.getClass().getMethod("setPriority", BluetoothDevice.class, int.class);
                Object ok = setPrio.invoke(proxy, device, PRIORITY_ON);
                Log.i(TAG, "Set " + label + " priority for " + device.getAddress() + ": " + current + " -> " + PRIORITY_ON + " (" + ok + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "ensureProfilePriorityOn(" + label + ", " + device.getAddress() + ") failed: " + t.getMessage());
        }
    }

    private boolean isCandidatePhoneOrAudioSource(BluetoothDevice dev) {
        if (dev == null || dev.getBondState() != BluetoothDevice.BOND_BONDED) return false;
        try {
            ParcelUuid[] uuids = dev.getUuids();
            if (uuids != null) {
                for (ParcelUuid u : uuids) {
                    if (UUID_AUDIO_SOURCE.equals(u) || UUID_HFP_AG.equals(u) || UUID_HSP_AG.equals(u)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            BluetoothClass btClass = dev.getBluetoothClass();
            if (btClass != null) {
                int major = btClass.getMajorDeviceClass();
                return major == BluetoothClass.Device.Major.PHONE
                        || major == BluetoothClass.Device.Major.COMPUTER;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void ensureConnectableScanMode(boolean force) {
        if (waitingForSdpRecords) return;
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) return;
        try {
            if (adapter.getState() != BluetoothAdapter.STATE_ON) return;
            int mode = adapter.getScanMode();
            if (mode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) return;
            if (!force && mode == BluetoothAdapter.SCAN_MODE_CONNECTABLE) return;
            boolean ok = invokeSetScanMode(adapter, BluetoothAdapter.SCAN_MODE_CONNECTABLE, 120);
            Log.i(TAG, "Enforced SCAN_MODE_CONNECTABLE (prev=" + mode + ", force=" + force + ") -> " + ok);
            if (!ok) {
                mainHandler.postDelayed(() -> {
                    if (waitingForSdpRecords) return;
                    BluetoothAdapter retry = BluetoothAdapter.getDefaultAdapter();
                    if (retry != null && retry.getState() == BluetoothAdapter.STATE_ON
                            && retry.getScanMode() != BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
                        invokeSetScanMode(retry, BluetoothAdapter.SCAN_MODE_CONNECTABLE, 120);
                    }
                }, 1000L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "ensureConnectableScanMode failed: " + t.getMessage());
        }
    }

    private boolean invokeSetScanMode(BluetoothAdapter adapter, int mode, int durationSeconds) {
        try {
            Method m2 = BluetoothAdapter.class.getMethod("setScanMode", int.class, int.class);
            return Boolean.TRUE.equals(m2.invoke(adapter, mode, durationSeconds));
        } catch (Throwable ignored) {
            try {
                Method m1 = BluetoothAdapter.class.getMethod("setScanMode", int.class);
                return Boolean.TRUE.equals(m1.invoke(adapter, mode));
            } catch (Throwable t2) {
                Log.w(TAG, "setScanMode(" + mode + ") reflection failed: " + t2.getMessage());
                return false;
            }
        }
    }

    private void connectBrowserIfNeeded() {
        if (!isA2dpSinkServiceAvailable()) {
            Log.d(TAG, "A2dpMediaBrowserService not enabled yet — waiting for Magisk module.");
            return;
        }
        if (mediaBrowser != null && mediaBrowser.isConnected()) {
            checkIfAlreadyStreamingAndGrantFocus();
            return;
        }
        disconnectBrowser();
        try {
            mediaBrowser = new MediaBrowser(
                    this,
                    MBS_COMPONENT,
                    new MediaBrowser.ConnectionCallback() {
                        @Override
                        public void onConnected() {
                            if (mediaBrowser == null) return;
                            try {
                                mediaController = new MediaController(
                                        HeadphoneBridgeService.this,
                                        mediaBrowser.getSessionToken()
                                );
                                Log.i(TAG, "Connected to A2dpMediaBrowserService");
                                if (pendingPlayGrant) {
                                    pendingPlayGrant = false;
                                    mediaController.getTransportControls().play();
                                } else {
                                    checkIfAlreadyStreamingAndGrantFocus();
                                }
                            } catch (Throwable t) {
                                Log.w(TAG, "MediaController creation failed: " + t.getMessage());
                            }
                        }

                        @Override
                        public void onConnectionSuspended() {
                            mediaController = null;
                        }

                        @Override
                        public void onConnectionFailed() {
                            mediaController = null;
                            mediaBrowser = null;
                        }
                    },
                    null
            );
            mediaBrowser.connect();
        } catch (Throwable t) {
            Log.w(TAG, "MediaBrowser.connect failed: " + t.getMessage());
        }
    }

    private void disconnectBrowser() {
        mediaController = null;
        if (mediaBrowser != null) {
            try {
                mediaBrowser.disconnect();
            } catch (Throwable ignored) {
            }
            mediaBrowser = null;
        }
    }

    private void grantSinkAudioFocus() {
        mainHandler.post(() -> {
            if (mediaController != null) {
                Log.i(TAG, "Dispatching SNK_PLAY to unmute A2DP Sink speaker stream");
                mediaController.getTransportControls().play();
            } else {
                pendingPlayGrant = true;
                connectBrowserIfNeeded();
            }
        });
    }

    private void checkIfAlreadyStreamingAndGrantFocus() {
        BluetoothProfile proxy = sinkProxy;
        if (proxy != null) {
            try {
                List<BluetoothDevice> devices = proxy.getConnectedDevices();
                Method isPlaying = proxy.getClass().getMethod("isA2dpPlaying", BluetoothDevice.class);
                if (devices != null) {
                    for (BluetoothDevice dev : devices) {
                        Object res = isPlaying.invoke(proxy, dev);
                        if (Boolean.TRUE.equals(res)) {
                            grantSinkAudioFocus();
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            return;
        }
        bindProxiesIfNeeded();
    }
}
