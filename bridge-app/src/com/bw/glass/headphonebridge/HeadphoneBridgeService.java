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
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelUuid;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

/**
 * Bridges Android 8.1's `A2dpSinkService` / `A2dpMediaBrowserService` on Google Glass EE2
 * so Glass behaves like standard Bluetooth stereo headphones (`A2DP Sink` + `AVRCP`).
 *
 * - Dispatches `SNK_PLAY` (`transportControls.play()`) whenever streaming starts so
 *   `A2dpSinkStreamHandler` unmutes the native Fluoride `AudioTrack`.
 * - Keeps Page Scan active (`SCAN_MODE_CONNECTABLE`) and sets `PRIORITY_ON` (`100`) on bonded
 *   audio sources so paired phones/computers can always connect when chosen by the user, while
 *   never initiating unsolicited outgoing `A2dpSink.connect()` calls that could hijack audio
 *   from another Bluetooth speaker.
 */
public final class HeadphoneBridgeService extends Service {
    private static final String TAG = "GlassHeadphoneBridge";
    private static final String CHANNEL_ID = "glass_a2dp_headphone_bridge";
    private static final int NOTIFICATION_ID = 1108;

    private static final int PROFILE_A2DP_SINK = 11;
    private static final int PRIORITY_ON = 100;
    private static final int STATE_PLAYING = 10;
    private static final int STATE_NOT_PLAYING = 11;

    private static final ParcelUuid UUID_AUDIO_SOURCE =
            ParcelUuid.fromString("0000110a-0000-1000-8000-00805f9b34fb");

    private static final String ACTION_A2DP_SINK_CONNECTION_STATE_CHANGED =
            "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED";
    private static final String ACTION_A2DP_SINK_PLAYING_STATE_CHANGED =
            "android.bluetooth.a2dp-sink.profile.action.PLAYING_STATE_CHANGED";

    private static final ComponentName MBS_COMPONENT = new ComponentName(
            "com.android.bluetooth",
            "com.android.bluetooth.a2dpsink.mbs.A2dpMediaBrowserService"
    );

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private MediaBrowser mediaBrowser;
    private MediaController mediaController;
    private BluetoothProfile sinkProxy;
    private boolean proxyBindingInFlight;
    private boolean receiverRegistered;
    private boolean pendingPlayGrant;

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
            if (profile != PROFILE_A2DP_SINK) return;
            proxyBindingInFlight = false;
            sinkProxy = proxy;
            Log.i(TAG, "Bound BluetoothA2dpSink profile proxy");
            syncStateFromProxy(proxy);
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile != PROFILE_A2DP_SINK) return;
            proxyBindingInFlight = false;
            sinkProxy = null;
            Log.w(TAG, "BluetoothA2dpSink profile proxy disconnected");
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
                        ensureSinkPriorityOn(dev, sinkProxy);
                    }
                    ensureConnectableScanMode(false);
                    connectBrowserIfNeeded();
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    ensureConnectableScanMode(true);
                    mainHandler.postDelayed(() -> ensureConnectableScanMode(true), 1200L);
                }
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
                    mainHandler.postDelayed(() -> {
                        ensureConnectableScanMode(true);
                        bindSinkProxyIfNeeded();
                        connectBrowserIfNeeded();
                    }, 600L);
                } else if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                    releaseSinkProxy();
                    disconnectBrowser();
                }
            } else if (BluetoothAdapter.ACTION_SCAN_MODE_CHANGED.equals(action)) {
                int mode = intent.getIntExtra(BluetoothAdapter.EXTRA_SCAN_MODE, BluetoothAdapter.SCAN_MODE_NONE);
                if (mode == BluetoothAdapter.SCAN_MODE_NONE) {
                    mainHandler.postDelayed(() -> ensureConnectableScanMode(true), 250L);
                }
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                int bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE);
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (bondState == BluetoothDevice.BOND_BONDED && dev != null) {
                    ensureSinkPriorityOn(dev, sinkProxy);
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
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_A2DP_SINK_CONNECTION_STATE_CHANGED);
        filter.addAction(ACTION_A2DP_SINK_PLAYING_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        registerReceiver(btReceiver, filter);
        receiverRegistered = true;
        ensureConnectableScanMode(true);
        bindSinkProxyIfNeeded();
        connectBrowserIfNeeded();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (isGlassMateInstalled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        ensureConnectableScanMode(false);
        bindSinkProxyIfNeeded();
        connectBrowserIfNeeded();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(btReceiver);
            } catch (Throwable ignored) {
            }
            receiverRegistered = false;
        }
        releaseSinkProxy();
        disconnectBrowser();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startMinimalForegroundNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Bluetooth Headphone Bridge",
                    NotificationManager.IMPORTANCE_MIN
            );
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent btSettings = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
        PendingIntent pi = PendingIntent.getActivity(this, 0, btSettings, PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Bluetooth Headphone Mode Active")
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

    private void bindSinkProxyIfNeeded() {
        if (sinkProxy != null || proxyBindingInFlight) return;
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) return;
        try {
            proxyBindingInFlight = adapter.getProfileProxy(this, profileListener, PROFILE_A2DP_SINK);
        } catch (Throwable t) {
            proxyBindingInFlight = false;
            Log.w(TAG, "getProfileProxy(A2DP_SINK) failed: " + t.getMessage());
        }
    }

    private void releaseSinkProxy() {
        proxyBindingInFlight = false;
        BluetoothProfile proxy = sinkProxy;
        sinkProxy = null;
        if (proxy != null) {
            try {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (adapter != null) {
                    adapter.closeProfileProxy(PROFILE_A2DP_SINK, proxy);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void syncStateFromProxy(BluetoothProfile proxy) {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null) {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null) {
                    for (BluetoothDevice dev : bonded) {
                        if (isCandidateAudioSource(dev)) {
                            ensureSinkPriorityOn(dev, proxy);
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
            Log.w(TAG, "syncStateFromProxy failed: " + t.getMessage());
        }
    }

    private void ensureSinkPriorityOn(BluetoothDevice device, BluetoothProfile proxy) {
        if (proxy == null || device == null) return;
        try {
            Method getPrio = proxy.getClass().getMethod("getPriority", BluetoothDevice.class);
            Object curObj = getPrio.invoke(proxy, device);
            int current = (curObj instanceof Integer) ? (Integer) curObj : -1;
            if (current != PRIORITY_ON) {
                Method setPrio = proxy.getClass().getMethod("setPriority", BluetoothDevice.class, int.class);
                Object ok = setPrio.invoke(proxy, device, PRIORITY_ON);
                Log.i(TAG, "Set A2DP Sink priority for " + device.getAddress() + ": " + current + " -> " + PRIORITY_ON + " (" + ok + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "ensureSinkPriorityOn(" + device.getAddress() + ") failed: " + t.getMessage());
        }
    }

    private boolean isCandidateAudioSource(BluetoothDevice dev) {
        if (dev == null || dev.getBondState() != BluetoothDevice.BOND_BONDED) return false;
        try {
            ParcelUuid[] uuids = dev.getUuids();
            if (uuids != null) {
                for (ParcelUuid u : uuids) {
                    if (UUID_AUDIO_SOURCE.equals(u)) return true;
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
        bindSinkProxyIfNeeded();
    }
}
