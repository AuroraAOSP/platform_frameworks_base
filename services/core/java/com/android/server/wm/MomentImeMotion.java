/*
 * SPDX-FileCopyrightText: The uwuAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.wm;

import com.android.internal.dynamicanimation.animation.SpringAnimation;

/** A temporary surface translation; never overwrites the user's saved window center. */
final class MomentImeMotion {
    private final Task mTask;
    private final MomentTaskSurfaceState mState;
    private final Runnable mOnFrame;
    private float mTarget;
    private int mGeneration;
    private SpringAnimation mSpring;

    MomentImeMotion(Task task, MomentTaskSurfaceState state, Runnable onFrame) {
        mTask = task;
        mState = state;
        mOnFrame = onFrame;
    }

    void animateTo(float target) {
        if (mTarget == target) return;
        mTarget = target;
        final int generation = ++mGeneration;
        mTask.mWmService.mAnimationHandler.post(() -> {
            synchronized (mTask.mWmService.mGlobalLock) {
                if (generation != mGeneration) return;
                if (mSpring != null && mSpring.isRunning()) {
                    mSpring.animateToFinalPosition(target);
                    return;
                }
                final SpringAnimation spring = MomentMotion.spring(mState.getImeOffset(), target,
                        0f, MomentMotion.DEFAULT_SPATIAL, .5f);
                mSpring = spring;
                spring.addUpdateListener((animation, value, velocity) -> {
                    synchronized (mTask.mWmService.mGlobalLock) {
                        if (mSpring != animation) return;
                        mState.setImeOffset(value);
                        mOnFrame.run();
                    }
                });
                spring.start();
            }
        });
    }

    void cancel() {
        ++mGeneration;
        final SpringAnimation spring = mSpring;
        mSpring = null;
        if (spring != null) mTask.mWmService.mAnimationHandler.post(spring::cancel);
        mTarget = mState.getImeOffset();
    }
}
