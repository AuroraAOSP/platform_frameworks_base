/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.wallpapers;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.WallpaperInfo;
import android.app.WallpaperManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Point;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService.Ranking;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;

import com.android.keyguard.KeyguardUpdateMonitor;
import com.android.keyguard.KeyguardUpdateMonitorCallback;
import com.android.systemui.CoreStartable;
import com.android.systemui.dagger.SysUISingleton;
import com.android.systemui.doze.DozeHost;
import com.android.systemui.doze.DozeLog;
import com.android.systemui.keyguard.domain.interactor.KeyguardClockInteractor;
import com.android.systemui.plugins.keyguard.ui.clocks.ClockController;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.shade.NotificationShadeWindowView;
import com.android.systemui.statusbar.notification.collection.NotifPipeline;
import com.android.systemui.statusbar.notification.collection.NotificationEntry;
import com.android.systemui.statusbar.notification.collection.notifcollection.NotifCollectionListener;
import com.android.systemui.statusbar.phone.DozeParameters;
import com.android.systemui.wallpapers.data.repository.WallpaperRepository;

import dagger.Lazy;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import javax.inject.Inject;

/**
 * Native AOSP SystemUI bridge for OpenAlive (org.aliveclean).
 * Replaces Xposed hooks (CleanHooks / ColorOsBridge / ColorOsAodClock / ColorOsNotificationEffects)
 * with direct SystemUI lifecycle callbacks, SceneChannel Binder messaging, AOD clock hosting,
 * and Flyme SVGA notification lights.
 */
@SysUISingleton
public final class AuroraAliveSystemBridge implements CoreStartable {
    private static final String TAG = "AuroraAliveSystemBridge";
    private static final String PACKAGE = "org.aliveclean";
    private static final String QUERY_ACTIVATION = "org.aliveclean.QUERY_MODULE_ACTIVATION";
    private static final String ACTION_SCENE = "org.aliveclean.SCENE";
    private static final Uri CLOCK_RUNTIME_URI = Uri.parse("content://org.aliveclean.clock.runtime");
    private static final Uri SCENE_URI = Uri.parse("content://org.aliveclean.scene");
    private static final Uri SCENE_CONFIG_URI = Uri.parse("content://org.aliveclean.scene/configuration");
    private static final String SETTING_ALIVE_AOD_CLOCK_ENABLED = "aurora_alive_aod_clock_enabled";
    private static final String SETTING_ALIVE_WALLPAPER_STYLE = "aurora_alive_wallpaper_style";
    private static final String[] SYSTEM_CLOCK_AUX_IDS = {
        "bc_smartspace_view",
        "date_smartspace_view",
        "weather_smartspace_view",
        "keyguard_slice_view",
        "weather_clock_bc_smartspace_bottom",
    };

    private final Context mContext;
    private final AuroraAliveScene mAliveScene;
    private final KeyguardUpdateMonitor mKeyguardUpdateMonitor;
    private final StatusBarStateController mStatusBarStateController;
    private final DozeParameters mDozeParameters;
    private final Lazy<DozeHost> mDozeHostLazy;
    private final Lazy<NotifPipeline> mNotifPipelineLazy;
    private final Lazy<KeyguardClockInteractor> mKeyguardClockInteractorLazy;
    private final WallpaperRepository mWallpaperRepository;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private Handler mWorker;
    private final IBinder mOwner = new Binder();
    private int mWallpaperUid = -1;
    private volatile boolean mSelected;
    private volatile boolean mAodClockEnabled = true;
    private volatile int mBuiltinAliveStyle;
    private volatile Messenger mChannel;
    private boolean mConnecting;
    private int mConnectAttempts;
    private boolean mObservingConfiguration;
    private int mLastMode = -1;
    private AuroraAliveScene.Mode mCurrentScene;
    private boolean mVivoWallpaper;
    private int mAodClockStyle;
    private Bundle mXiaomiClockMeta;

    // AOD Clock hosting
    private Context mOpenAliveContext;
    private View mAodClockFace;
    private Method mClockActiveMethod;
    private Method mClockTickMethod;
    private Method mClockRefreshMethod;
    private String mCurrentClockFamily;
    private long mWakeSerial = SystemClock.uptimeMillis();
    private long mWakeToken;
    private ViewGroup mClockSuppressionRoot;
    private final Set<View> mSuppressedClockViews =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private final ViewTreeObserver.OnPreDrawListener mClockSuppressionPreDraw = () -> {
        if (mAodClockFace != null && mClockSuppressionRoot != null) {
            applySystemClockSuppression(mClockSuppressionRoot);
        }
        return true;
    };

    // Notification effects
    private int mNotifMode;
    private int mNotifSeconds = 10;
    private int mNotifRingColor = 0xff1f7ffb;
    private View mFlymeLightView;
    private Method mFlymeLightStopMethod;
    private int mLightGeneration;
    private long mDozeStartTime;
    private final LinkedHashMap<String, Long> mSeenNotifs = new LinkedHashMap<String, Long>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > 128;
        }
    };
    private AlarmManager mAlarmManager;
    private PowerManager mPowerManager;
    private final AlarmManager.OnAlarmListener mLightTimeout = () -> mMain.post(this::clearFlymeLight);

    private final Messenger mClockFeedback = new Messenger(new Handler(Looper.getMainLooper(), msg -> {
        if (msg.sendingUid == mWallpaperUid && mWallpaperUid >= 0 && msg.what == 1 && mSelected) {
            Bundle b = msg.getData();
            onFrameReady(b.getLong("token", 0), b.getBoolean("submitted", false));
        }
        return true;
    }));

    @Inject
    public AuroraAliveSystemBridge(
            Context context,
            AuroraAliveScene aliveScene,
            KeyguardUpdateMonitor keyguardUpdateMonitor,
            StatusBarStateController statusBarStateController,
            DozeParameters dozeParameters,
            Lazy<DozeHost> dozeHostLazy,
            Lazy<NotifPipeline> notifPipelineLazy,
            Lazy<KeyguardClockInteractor> keyguardClockInteractorLazy,
            WallpaperRepository wallpaperRepository) {
        mContext = context;
        mAliveScene = aliveScene;
        mKeyguardUpdateMonitor = keyguardUpdateMonitor;
        mStatusBarStateController = statusBarStateController;
        mDozeParameters = dozeParameters;
        mDozeHostLazy = dozeHostLazy;
        mNotifPipelineLazy = notifPipelineLazy;
        mKeyguardClockInteractorLazy = keyguardClockInteractorLazy;
        mWallpaperRepository = wallpaperRepository;
    }

    @Override
    public void start() {
        mAlarmManager = mContext.getSystemService(AlarmManager.class);
        mPowerManager = mContext.getSystemService(PowerManager.class);
        HandlerThread thread = new HandlerThread("AuroraAliveSystemBridge");
        thread.start();
        mWorker = new Handler(thread.getLooper());

        resolveWallpaperUid();
        refreshUserSettings();

        ContentObserver settingsObserver = new ContentObserver(mMain) {
            @Override
            public void onChange(boolean selfChange) {
                refreshUserSettings();
                reconcileAodClock();
            }
        };
        for (String key : new String[]{
                SETTING_ALIVE_AOD_CLOCK_ENABLED,
                SETTING_ALIVE_WALLPAPER_STYLE,
                Settings.Secure.DOZE_ALWAYS_ON}) {
            mContext.getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(key), false, settingsObserver, UserHandle.USER_ALL);
        }

        IntentFilter queryFilter = new IntentFilter(QUERY_ACTIVATION);
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                announceActivation();
            }
        }, queryFilter, Context.RECEIVER_EXPORTED);

        IntentFilter wpFilter = new IntentFilter(Intent.ACTION_WALLPAPER_CHANGED);
        wpFilter.addAction(Intent.ACTION_USER_SWITCHED);
        wpFilter.addAction(Intent.ACTION_USER_UNLOCKED);
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (Intent.ACTION_USER_UNLOCKED.equals(intent.getAction())) {
                    announceActivation();
                }
                refreshUserSettings();
                refreshSelection();
            }
        }, wpFilter, Context.RECEIVER_NOT_EXPORTED);

        IntentFilter tickFilter = new IntentFilter(Intent.ACTION_TIME_TICK);
        tickFilter.addAction(Intent.ACTION_TIME_CHANGED);
        tickFilter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                tickAodClock();
            }
        }, tickFilter, Context.RECEIVER_NOT_EXPORTED);

        mAliveScene.observe(scene -> mMain.post(() -> onSceneChanged(scene)));

        mStatusBarStateController.addCallback(new StatusBarStateController.StateListener() {
            @Override
            public void onDozingChanged(boolean isDozing) {
                mMain.post(() -> reconcileAodClock());
            }
        });

        mKeyguardUpdateMonitor.registerCallback(new KeyguardUpdateMonitorCallback() {
            @Override
            public void onTimeChanged() {
                tickAodClock();
            }
        });

        try {
            mNotifPipelineLazy.get().addCollectionListener(new NotifCollectionListener() {
                @Override
                public void onEntryAdded(@NonNull NotificationEntry entry) {
                    onNotificationPosted(entry);
                }

                @Override
                public void onEntryUpdated(@NonNull NotificationEntry entry) {
                    onNotificationPosted(entry);
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "Unable to attach NotifPipeline listener", e);
        }

        announceActivation();
        refreshSelection();
    }

    private void refreshUserSettings() {
        mAodClockEnabled = Settings.Secure.getIntForUser(
                mContext.getContentResolver(),
                SETTING_ALIVE_AOD_CLOCK_ENABLED,
                1,
                UserHandle.USER_CURRENT) == 1;
        mBuiltinAliveStyle = Settings.Secure.getIntForUser(
                mContext.getContentResolver(),
                SETTING_ALIVE_WALLPAPER_STYLE,
                0,
                UserHandle.USER_CURRENT);
    }

    private void resolveWallpaperUid() {
        try {
            mWallpaperUid = mContext.getPackageManager().getApplicationInfo(PACKAGE, 0).uid;
        } catch (PackageManager.NameNotFoundException ignored) {
            mWallpaperUid = -1;
        }
    }

    private void announceActivation() {
        mWorker.post(() -> {
            try {
                if (mWallpaperUid < 0) resolveWallpaperUid();
                Bundle data = new Bundle();
                data.putBinder("owner", mOwner);
                mContext.getContentResolver().call(CLOCK_RUNTIME_URI, "hookAnnounce", null, data);
            } catch (Exception ignored) {
                // Provider may not be started yet during early boot.
            }
        });
    }

    private void refreshSelection() {
        mWorker.post(() -> {
            try {
                if (!mObservingConfiguration) {
                    try {
                        mContext.getContentResolver().registerContentObserver(
                                SCENE_CONFIG_URI, false, new ContentObserver(mWorker) {
                                    @Override
                                    public void onChange(boolean selfChange) {
                                        readConfiguration();
                                    }
                                });
                        mObservingConfiguration = true;
                    } catch (Exception ignored) {
                    }
                }
                WallpaperManager wm = WallpaperManager.getInstance(mContext);
                WallpaperInfo info = wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK);
                if (info == null && wm.getWallpaperId(WallpaperManager.FLAG_LOCK) < 0) {
                    info = wm.getWallpaperInfo();
                }
                boolean nextSelected = info != null && PACKAGE.equals(info.getPackageName());
                if (nextSelected && mWallpaperUid < 0) resolveWallpaperUid();
                mMain.post(() -> updateSelection(nextSelected));
            } catch (Exception e) {
                Log.w(TAG, "Wallpaper selection check failed", e);
            }
        });
    }

    private void updateSelection(boolean selected) {
        final boolean changed = mSelected != selected;
        mSelected = selected;
        if (selected) {
            announceActivation();
            connectChannel();
            mWorker.post(this::readConfiguration);
            if (changed && mCurrentScene != null) {
                dispatchScene(mCurrentScene, false);
            }
        } else {
            mVivoWallpaper = false;
            mAodClockStyle = 0;
            mXiaomiClockMeta = null;
            mNotifMode = 0;
            mWakeToken = 0;
            clearFlymeLight();
            synchronized (this) {
                mConnectAttempts = 0;
            }
            if (mBuiltinAliveStyle > 0) {
                reconcileAodClock();
            } else {
                mLastMode = -1;
                hideAodClock(false);
            }
        }
    }

    private synchronized void connectChannel() {
        if (mConnecting || mChannel != null || mWorker == null || !mSelected) return;
        mConnecting = true;
        mWorker.post(() -> {
            try {
                Bundle request = new Bundle();
                request.putBinder("owner", mOwner);
                request.putBinder("clock_feedback", mClockFeedback.getBinder());
                request.putInt("clock_api", 4);
                request.putString("clock_error", "");
                Bundle reply = mContext.getContentResolver().call(SCENE_URI, "connect", null, request);
                if (reply == null || reply.getBinder("channel") == null) {
                    throw new IllegalStateException("Missing scene channel");
                }
                IBinder binder = reply.getBinder("channel");
                binder.linkToDeath(() -> {
                    mChannel = null;
                    if (mSelected) {
                        mWorker.postDelayed(this::connectChannel, 500);
                    }
                }, 0);
                mChannel = new Messenger(binder);
                synchronized (AuroraAliveSystemBridge.this) {
                    mConnectAttempts = 0;
                }
                applyConfiguration(reply);
                mMain.post(() -> {
                    if (mSelected && mCurrentScene != null) {
                        dispatchScene(mCurrentScene, false);
                    }
                });
            } catch (Exception e) {
                if (mSelected) {
                    int attempt;
                    synchronized (AuroraAliveSystemBridge.this) {
                        attempt = ++mConnectAttempts;
                    }
                    if (attempt <= 8) {
                        mWorker.postDelayed(this::connectChannel,
                                Math.min(4000L, 250L << Math.min(attempt - 1, 4)));
                    }
                }
            } finally {
                synchronized (AuroraAliveSystemBridge.this) {
                    mConnecting = false;
                }
            }
        });
    }

    private void readConfiguration() {
        try {
            Bundle reply = mContext.getContentResolver().call(SCENE_CONFIG_URI, "configuration", null, null);
            if (reply != null) {
                applyConfiguration(reply);
            }
        } catch (Exception e) {
            Log.w(TAG, "Scene configuration read failed", e);
        }
    }

    private void applyConfiguration(Bundle reply) {
        final int notifMode = reply.getInt("notification_mode", 0);
        final int notifSeconds = reply.getInt("notification_seconds", 10);
        final int notifRingColor = reply.getInt("notification_ring_color", 0xff1f7ffb);
        final int aodStyle = reply.getInt("aod", 0);
        final boolean vivo = reply.getBoolean("vivo_wallpaper", false);
        final Bundle xiaomiClock = reply.getBundle("xiaomi_clock");
        mMain.post(() -> {
            if (!mSelected) return;
            mNotifMode = notifMode;
            mNotifSeconds = notifSeconds;
            mNotifRingColor = notifRingColor | 0xff000000;
            mVivoWallpaper = vivo;
            String prevFamily = mXiaomiClockMeta == null ? null : mXiaomiClockMeta.getString("family");
            String nextFamily = xiaomiClock == null ? null : xiaomiClock.getString("family");
            if (mAodClockStyle != aodStyle || !Objects.equals(prevFamily, nextFamily)) {
                hideAodClock(false);
            }
            mAodClockStyle = aodStyle;
            mXiaomiClockMeta = xiaomiClock == null ? null : new Bundle(xiaomiClock);
            reconcileAodClock();
        });
    }

    private void onSceneChanged(AuroraAliveScene.Mode scene) {
        mCurrentScene = scene;
        if (scene == AuroraAliveScene.Mode.AOD) {
            mDozeStartTime = System.currentTimeMillis();
            mSeenNotifs.clear();
        }
        if (scene != AuroraAliveScene.Mode.AOD) {
            clearFlymeLight();
        }
        if (!mSelected) {
            mLastMode = scene.getWireValue();
            mWakeToken = 0;
            reconcileAodClock();
            return;
        }
        dispatchScene(scene, mLastMode != -1);
    }

    private void dispatchScene(AuroraAliveScene.Mode scene, boolean animate) {
        final int mode = scene.getWireValue();
        if (mLastMode == 0 && mode == 1 && animate && mAodClockFace != null
                && mAodClockEnabled && mAodClockStyle == 1) {
            mWakeToken = ++mWakeSerial;
        } else if (mode != 1) {
            mWakeToken = 0;
        }
        mLastMode = mode;
        Bundle data = new Bundle();
        data.putInt("mode", mode);
        data.putBoolean("animate", animate);
        data.putLong("time", SystemClock.uptimeMillis());
        // HOME can be an in-progress transition. An authenticated phase would make
        // OpenAlive reject a return to the lockscreen if the transition is canceled.
        data.putInt("phase", scene == AuroraAliveScene.Mode.AOD ? 1 : 2);
        data.putLong("clock_wake", mWakeToken);
        sendToChannel(1, data);
        reconcileAodClock();
    }

    private void sendToChannel(int what, Bundle data) {
        if (what == 1 && mVivoWallpaper) {
            boolean night = (mContext.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            data.putFloat("vivo_night_level", night ? 0.76f : 1f);
            data.putFloat("vivo_aod_mask", 0f);
        }
        Messenger target = mChannel;
        if (target != null) {
            try {
                Message message = Message.obtain();
                message.what = what;
                message.setData(data);
                target.send(message);
                return;
            } catch (RemoteException e) {
                mChannel = null;
            }
        }
        Intent event = new Intent(ACTION_SCENE)
                .setPackage(PACKAGE)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtras(data);
        mContext.sendBroadcastAsUser(event, UserHandle.CURRENT);
        connectChannel();
    }

    private void onFrameReady(long token, boolean submitted) {
        if (mLastMode == 1 && token != 0 && token == mWakeToken) {
            mWakeToken = 0;
            hideAodClock(true);
        }
    }

    private ViewGroup findShadeWindowRoot() {
        View root = mWallpaperRepository.getRootView();
        if (root instanceof ViewGroup) {
            return (ViewGroup) root;
        }
        if (root != null && root.getRootView() instanceof ViewGroup) {
            return (ViewGroup) root.getRootView();
        }
        return null;
    }

    private Context ensureOpenAliveContext() throws Exception {
        if (mOpenAliveContext == null) {
            Context resources = mContext.createPackageContext(
                    PACKAGE, Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY)
                    .createDeviceProtectedStorageContext();
            Context storage = mContext.createDeviceProtectedStorageContext();
            // The clock runs in SystemUI. Use OpenAlive resources and classes, but keep its
            // extracted runtime in the private code cache of the UID doing the extraction.
            mOpenAliveContext = new ContextWrapper(resources) {
                @Override public File getCodeCacheDir() {
                    return storage.getCodeCacheDir();
                }
            };
        }
        return mOpenAliveContext;
    }

    private void reconcileAodClock() {
        final boolean aliveActive = mSelected || mBuiltinAliveStyle > 0;
        final boolean inAod = (mCurrentScene == AuroraAliveScene.Mode.AOD || mLastMode == 0)
                && (mDozeParameters.getAlwaysOn() || mStatusBarStateController.isDozing());
        final boolean shouldShow = mAodClockEnabled && aliveActive && inAod;
        if (!shouldShow) {
            if (!mAodClockEnabled || !mSelected) {
                mWakeToken = 0;
            }
            if (mWakeToken == 0) {
                hideAodClock(mAodClockEnabled);
            }
            return;
        }
        ViewGroup parent = findShadeWindowRoot();
        if (parent == null || !parent.isAttachedToWindow()) return;

        final boolean useXiaomi = mSelected && mAodClockStyle == 101 && mXiaomiClockMeta != null;
        String desiredFamily = useXiaomi
                ? "xiaomi:" + mXiaomiClockMeta.getString("family", "")
                : "flyme:liuguang";
        if (mAodClockFace != null && desiredFamily.equals(mCurrentClockFamily)
                && mAodClockFace.getParent() == parent) {
            setKeyguardClockSuppressed(parent, true);
            tickAodClock();
            return;
        }

        hideAodClock(false);
        try {
            Context pkgCtx = ensureOpenAliveContext();
            ClassLoader cl = pkgCtx.getClassLoader();
            View face;
            if (useXiaomi) {
                Class<?> cls = Class.forName("org.aliveclean.XiaomiAodClockView", true, cl);
                Constructor<?> ctor = cls.getDeclaredConstructor(Context.class, Bundle.class);
                ctor.setAccessible(true);
                face = (View) ctor.newInstance(pkgCtx, mXiaomiClockMeta);
            } else {
                Class<?> cls = Class.forName("org.aliveclean.AodClockView", true, cl);
                Constructor<?> ctor = cls.getDeclaredConstructor(Context.class, boolean.class);
                ctor.setAccessible(true);
                face = (View) ctor.newInstance(pkgCtx, false);
            }
            Class<?> baseCls = Class.forName("org.aliveclean.AodClockFace", true, cl);
            mClockActiveMethod = baseCls.getDeclaredMethod("active", boolean.class);
            mClockActiveMethod.setAccessible(true);
            mClockTickMethod = baseCls.getDeclaredMethod("tick", long.class);
            mClockTickMethod.setAccessible(true);
            mClockRefreshMethod = baseCls.getDeclaredMethod("refresh", long.class);
            mClockRefreshMethod.setAccessible(true);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            int insertIndex = findClockInsertIndex(parent);
            if (insertIndex >= 0 && insertIndex <= parent.getChildCount()) {
                parent.addView(face, insertIndex, lp);
            } else {
                parent.addView(face, lp);
            }
            mClockActiveMethod.invoke(face, true);
            mClockRefreshMethod.invoke(face, System.currentTimeMillis());
            face.setAlpha(0f);
            face.animate().alpha(1f).setDuration(useXiaomi ? 800L : 250L).start();

            mAodClockFace = face;
            mCurrentClockFamily = desiredFamily;
            setKeyguardClockSuppressed(parent, true);
        } catch (Exception e) {
            Log.w(TAG, "Unable to attach OpenAlive AOD clock", e);
            hideAodClock(false);
        }
    }

    private int findClockInsertIndex(ViewGroup parent) {
        int id = parent.getResources().getIdentifier("keyguard_root_view", "id", mContext.getPackageName());
        if (id != 0) {
            View kgRoot = parent.findViewById(id);
            if (kgRoot != null && kgRoot.getParent() == parent) {
                return parent.indexOfChild(kgRoot) + 1;
            }
        }
        return -1;
    }

    private void tickAodClock() {
        if (mAodClockFace != null && mClockTickMethod != null) {
            try {
                mClockTickMethod.invoke(mAodClockFace, System.currentTimeMillis());
            } catch (Exception ignored) {
            }
        }
    }

    private void hideAodClock(boolean animate) {
        ViewGroup parent = findShadeWindowRoot();
        setKeyguardClockSuppressed(parent, false);
        if (mAodClockFace == null) return;
        final View oldFace = mAodClockFace;
        final Method activeMethod = mClockActiveMethod;
        mAodClockFace = null;
        mCurrentClockFamily = null;
        mClockActiveMethod = null;
        mClockTickMethod = null;
        mClockRefreshMethod = null;

        Runnable removeAction = () -> {
            try {
                if (activeMethod != null) activeMethod.invoke(oldFace, false);
            } catch (Exception ignored) {
            }
            if (oldFace.getParent() instanceof ViewGroup) {
                ((ViewGroup) oldFace.getParent()).removeView(oldFace);
            }
        };
        if (animate && oldFace.isAttachedToWindow() && oldFace.getAlpha() > 0f) {
            oldFace.animate().alpha(0f).setDuration(180L).withEndAction(removeAction).start();
        } else {
            removeAction.run();
        }
    }

    private void setKeyguardClockSuppressed(ViewGroup root, boolean suppressed) {
        if (!suppressed) {
            if (mClockSuppressionRoot != null) {
                ViewTreeObserver observer = mClockSuppressionRoot.getViewTreeObserver();
                if (observer.isAlive()) {
                    observer.removeOnPreDrawListener(mClockSuppressionPreDraw);
                }
                mClockSuppressionRoot = null;
            }
            for (View view : mSuppressedClockViews) {
                view.setTransitionAlpha(1f);
            }
            mSuppressedClockViews.clear();
            return;
        }
        if (root == null) return;
        if (mClockSuppressionRoot != root) {
            if (mClockSuppressionRoot != null) {
                ViewTreeObserver prevObserver = mClockSuppressionRoot.getViewTreeObserver();
                if (prevObserver.isAlive()) {
                    prevObserver.removeOnPreDrawListener(mClockSuppressionPreDraw);
                }
            }
            mClockSuppressionRoot = root;
            ViewTreeObserver observer = root.getViewTreeObserver();
            if (observer.isAlive()) {
                observer.addOnPreDrawListener(mClockSuppressionPreDraw);
            }
        }
        applySystemClockSuppression(root);
    }

    private void applySystemClockSuppression(ViewGroup root) {
        ClockController currentClock = null;
        try {
            KeyguardClockInteractor interactor = mKeyguardClockInteractorLazy.get();
            if (interactor != null) {
                currentClock = interactor.getCurrentClock().getValue();
            }
        } catch (Exception ignored) {
        }
        if (currentClock != null) {
            for (View v : currentClock.getSmallClock().getLayout().getViews()) {
                suppressClockView(v);
            }
            for (View v : currentClock.getLargeClock().getLayout().getViews()) {
                suppressClockView(v);
            }
        }
        int kgRootId = root.getResources().getIdentifier(
                "keyguard_root_view", "id", mContext.getPackageName());
        View searchRoot = kgRootId != 0 ? root.findViewById(kgRootId) : root;
        if (searchRoot == null) searchRoot = root;
        for (String name : SYSTEM_CLOCK_AUX_IDS) {
            int id = searchRoot.getResources().getIdentifier(name, "id", mContext.getPackageName());
            if (id != 0) {
                View aux = searchRoot.findViewById(id);
                if (aux != null) {
                    suppressClockView(aux);
                }
            }
        }
    }

    private void suppressClockView(View view) {
        if (view == null || view == mAodClockFace) return;
        mSuppressedClockViews.add(view);
        if (view.getTransitionAlpha() != 0f) {
            view.setTransitionAlpha(0f);
        }
    }

    private void onNotificationPosted(NotificationEntry entry) {
        if (!mSelected || mNotifMode == 0 || !mStatusBarStateController.isDozing()) return;
        if (mPowerManager != null && mPowerManager.isInteractive()) return;
        StatusBarNotification sbn = entry.getSbn();
        if (sbn == null || sbn.getPostTime() < mDozeStartTime) return;
        Long prev = mSeenNotifs.put(sbn.getKey(), sbn.getPostTime());
        if (prev != null && prev >= sbn.getPostTime()) return;

        Notification n = sbn.getNotification();
        if (sbn.isOngoing() || (n.flags & (Notification.FLAG_FOREGROUND_SERVICE | Notification.FLAG_GROUP_SUMMARY)) != 0) {
            return;
        }
        if (Settings.Global.getInt(mContext.getContentResolver(), "zen_mode", 0) != 0) return;
        Ranking rank = entry.getRanking();
        if (rank != null && (rank.getImportance() < NotificationManager.IMPORTANCE_DEFAULT
                || rank.isSuspended() || !rank.matchesInterruptionFilter())) {
            return;
        }

        if (mNotifMode == 1) {
            triggerDozePulse();
        } else if (mNotifMode == 2 || mNotifMode == 3 || mNotifMode == 4) {
            showFlymeNotificationLight(mNotifMode == 3);
        }
    }

    private void triggerDozePulse() {
        try {
            DozeHost host = mDozeHostLazy.get();
            if (host != null && !host.isPulsePending()) {
                host.pulseWhileDozing(new DozeHost.PulseCallback() {
                    @Override
                    public void onPulseStarted() {
                    }

                    @Override
                    public void onPulseFinished() {
                    }
                }, DozeLog.PULSE_REASON_NOTIFICATION);
            }
        } catch (Exception e) {
            Log.w(TAG, "Unable to trigger notification pulse", e);
        }
    }

    private void showFlymeNotificationLight(boolean ring) {
        ViewGroup parent = findShadeWindowRoot();
        if (parent == null || !parent.isAttachedToWindow() || mFlymeLightView != null) return;
        final int generation = ++mLightGeneration;
        mWorker.post(() -> {
            try {
                Context pkgCtx = ensureOpenAliveContext();
                ClassLoader cl = pkgCtx.getClassLoader();
                Class<?> lightCls = Class.forName("org.aliveclean.FlymeNotificationLight", true, cl);
                Method loadMethod = lightCls.getDeclaredMethod("load", Context.class, boolean.class);
                loadMethod.setAccessible(true);
                Object model = loadMethod.invoke(null, pkgCtx, ring);
                Method durationMethod = model.getClass().getDeclaredMethod("duration");
                durationMethod.setAccessible(true);
                long duration = (Long) durationMethod.invoke(model) + 500L;

                mMain.post(() -> {
                    if (generation != mLightGeneration || !mSelected || !mStatusBarStateController.isDozing()) {
                        return;
                    }
                    try {
                        Constructor<?> ctor = lightCls.getDeclaredConstructor(
                                Context.class, model.getClass(), boolean.class);
                        ctor.setAccessible(true);
                        View light = (View) ctor.newInstance(pkgCtx, model, ring);
                        Method setRingColor = lightCls.getDeclaredMethod("setRingColor", int.class);
                        setRingColor.setAccessible(true);
                        setRingColor.invoke(light, mNotifRingColor);

                        Point size = new Point();
                        Display display = mContext.getDisplay();
                        if (display != null) display.getRealSize(size);
                        int[] xy = new int[2];
                        parent.getLocationOnScreen(xy);
                        Method layoutForDisplay = lightCls.getDeclaredMethod(
                                "layoutForDisplay", int.class, int.class,
                                android.view.DisplayCutout.class, int.class, int.class);
                        layoutForDisplay.setAccessible(true);
                        layoutForDisplay.invoke(light, size.x, size.y,
                                display != null ? display.getCutout() : null, xy[0], xy[1]);

                        mFlymeLightStopMethod = lightCls.getDeclaredMethod("stop");
                        mFlymeLightStopMethod.setAccessible(true);
                        Method playMethod = lightCls.getDeclaredMethod("play", Runnable.class);
                        playMethod.setAccessible(true);

                        parent.addView(light, new FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT));
                        mFlymeLightView = light;
                        if (mAlarmManager != null) {
                            mAlarmManager.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                                    SystemClock.elapsedRealtime() + duration,
                                    "AuroraOpenAliveNotificationLight", mLightTimeout, mMain);
                        }
                        Runnable onComplete = () -> mMain.post(this::clearFlymeLight);
                        playMethod.invoke(light, onComplete);
                    } catch (Exception e) {
                        Log.w(TAG, "Unable to play Flyme notification light", e);
                        clearFlymeLight();
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "Unable to load Flyme notification light model", e);
            }
        });
    }

    private void clearFlymeLight() {
        mLightGeneration++;
        if (mAlarmManager != null) {
            mAlarmManager.cancel(mLightTimeout);
        }
        View old = mFlymeLightView;
        Method stopMethod = mFlymeLightStopMethod;
        mFlymeLightView = null;
        mFlymeLightStopMethod = null;
        if (old == null) return;
        try {
            if (stopMethod != null) stopMethod.invoke(old);
        } catch (Exception ignored) {
        }
        if (old.getParent() instanceof ViewGroup) {
            ((ViewGroup) old.getParent()).removeView(old);
        }
    }
}
