/*
 * Copyright (C) 2026 The AuroraAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.util;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Lightweight bridge used by the cutout music ring. Keeps the latest metadata/playback state
 * from the first active media session and fans changes out to registered listeners.
 */
public final class MediaSessionManagerHelper {
    public interface MediaMetadataListener {
        void onMediaMetadataChanged();
        void onPlaybackStateChanged();
    }

    private static MediaSessionManagerHelper sInstance;

    public static synchronized MediaSessionManagerHelper getInstance(Context context) {
        if (sInstance == null) sInstance = new MediaSessionManagerHelper(context);
        return sInstance;
    }

    private final MediaSessionManager mManager;
    private final List<MediaMetadataListener> mListeners = new CopyOnWriteArrayList<>();
    private MediaController mController;
    private MediaController.Callback mCallback;

    private MediaSessionManagerHelper(Context context) {
        mManager = (MediaSessionManager) context.getSystemService(Context.MEDIA_SESSION_SERVICE);
    }

    private void ensureController() {
        if (mController != null || mManager == null) return;
        try {
            List<MediaController> controllers = mManager.getActiveSessions(null);
            for (MediaController c : controllers) {
                PlaybackState state = c.getPlaybackState();
                if (state != null && state.getState() == PlaybackState.STATE_PLAYING) {
                    mController = c;
                    break;
                }
            }
            if (mController == null && !controllers.isEmpty()) mController = controllers.get(0);
            if (mController != null) {
                mCallback = new MediaController.Callback() {
                    @Override public void onMetadataChanged(MediaMetadata metadata) {
                        for (MediaMetadataListener l : mListeners) l.onMediaMetadataChanged();
                    }
                    @Override public void onPlaybackStateChanged(PlaybackState state) {
                        for (MediaMetadataListener l : mListeners) l.onPlaybackStateChanged();
                    }
                };
                mController.registerCallback(mCallback);
            }
        } catch (SecurityException ignored) {
            // Media session access is optional; the ring simply stays idle without it.
        }
    }

    public void addMediaMetadataListener(MediaMetadataListener listener) {
        if (listener == null || mListeners.contains(listener)) return;
        ensureController();
        mListeners.add(listener);
    }

    public void removeMediaMetadataListener(MediaMetadataListener listener) {
        mListeners.remove(listener);
    }

    public MediaMetadata getCurrentMediaMetadata() {
        ensureController();
        return mController != null ? mController.getMetadata() : null;
    }

    public PlaybackState getMediaControllerPlaybackState() {
        ensureController();
        return mController != null ? mController.getPlaybackState() : null;
    }

    public boolean isMediaPlaying() {
        PlaybackState state = getMediaControllerPlaybackState();
        return state != null && state.getState() == PlaybackState.STATE_PLAYING;
    }

    public Bitmap getMediaBitmap() {
        MediaMetadata metadata = getCurrentMediaMetadata();
        return metadata != null ? metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) : null;
    }
}
