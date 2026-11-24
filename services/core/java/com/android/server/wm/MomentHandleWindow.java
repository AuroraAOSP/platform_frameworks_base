/*
 * Copyright (C) 2026 The uwuAOSP Project
 * Copyright (C) 2023-2024 The Nameless-AOSP Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.wm;

import static android.app.WindowConfiguration.WINDOWING_MODE_MOMENT;
import static android.graphics.PixelFormat.TRANSLUCENT;
import static android.view.ViewTreeObserver.InternalInsetsInfo.TOUCHABLE_INSETS_REGION;
import static android.view.WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY;
import static android.view.WindowManager.LayoutParams.TYPE_NAVIGATION_BAR_PANEL;


import android.app.ActivityThread;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.Handler;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import android.widget.FrameLayout;

import com.android.internal.dynamicanimation.animation.SpringForce;
import com.android.server.UiThread;


final class MomentHandleWindow {

    private static final int HANDLE_TOUCH_HEIGHT_DP = 32;
    private static final int CORNER_TOUCH_SIZE_DP = 40;
    private static final long LONG_PRESS_TIMEOUT_MS = 320;
    private static final long DOUBLE_TAP_TIMEOUT_MS = ViewConfiguration.getDoubleTapTimeout();
    private static final float COMPACT_MAGNET_MAX_X_VELOCITY = 2000f;
    private static final float COMPACT_FLING_UNSTUCK_MIN_VELOCITY = 4000f;
    private static final float COMPACT_STASH_VELOCITY_THRESHOLD = 18000f;
    private static final int STASH_TOUCH_WIDTH_DP = 24;
    private static final int STASH_TOUCH_HEIGHT_DP = 80;
    // SunOS-Evo sun-sdk MiniWindowEdgeBarHelper and mini_window_bar_* dimensions.
    // Original implementation: e11b103, cjh1249131356 <cjh1249131356@gmail.com>.
    // Rotate the bar at a side edge; keep Moment's independent, larger touch target.
    private static final int STASH_BAR_COLOR = 0xFFF0F2F2;
    private static final float STASH_BAR_LENGTH_DP = 114f;
    private static final float STASH_BAR_THICKNESS_DP = 4.8f;
    private static final float STASH_BAR_RADIUS_DP = 2.4f;
    private static final float STASH_BAR_MARGIN_DP = 16f;
    private static final float STASH_BAR_MIN_THICKNESS_DP = 3f;
    private static final float STASH_BAR_MIN_LENGTH_DP = 48f;
    private static final float COMPACT_MAGNET_STIFFNESS = MomentMotion.DEFAULT_SPATIAL.stiffness;
    private static final float COMPACT_CATCH_UP_STIFFNESS = 5000f;
    private static final float COMPACT_NO_BOUNCE = SpringForce.DAMPING_RATIO_NO_BOUNCY;

    private static final int RESIZE_EDGE_NONE = 0;
    private static final int RESIZE_EDGE_LEFT = 1;
    private static final int RESIZE_EDGE_TOP = 1 << 1;
    private static final int RESIZE_EDGE_RIGHT = 1 << 2;
    private static final int RESIZE_EDGE_BOTTOM = 1 << 3;

    private final MomentController mController;
    private final Task mTask;
    private final MomentHandleSurfaces mHandleSurfaces;
    private final Context mContext;
    private final int mDisplayId;
    private final Handler mHandler = new Handler(UiThread.getHandler().getLooper());
    private final LayoutParams mLayoutParams = new LayoutParams();

    private WindowManager mWindowManager;
    private HandleView mView;
    private MomentCompactDismissWindow mCompactDismissWindow;
    private boolean mAdded;
    private boolean mSurfaceLayerUpdateScheduled;
    private volatile boolean mDestroyed;
    private int mTaskOffsetX;
    private final Rect mLastWindowBounds = new Rect();
    private long mExternalDownTime;
    private float mExternalX;
    private float mExternalY;

    MomentHandleWindow(WindowManagerService service, Task task,
            MomentHandleSurfaces handleSurfaces) {
        mController = service.mMomentController;
        mTask = task;
        mHandleSurfaces = handleSurfaces;
        final Context systemUiContext =
                ActivityThread.currentActivityThread().getSystemUiContext();
        final DisplayContent displayContent = task.getDisplayContent();
        mContext = displayContent != null && displayContent.getDisplay() != null
                ? systemUiContext.createDisplayContext(displayContent.getDisplay())
                : systemUiContext;
        mDisplayId = mContext.getDisplayId();
    }

    boolean isOnDisplay(int displayId) {
        return mDisplayId == displayId;
    }

    /** Called on UiThread by the shared handle, which retains ownership of the pointer stream. */
    void startExternalCompactDrag(Rect bounds, float x, float y) {
        if (mView == null) {
            mView = new HandleView(mContext.createWindowContext(TYPE_NAVIGATION_BAR_PANEL, null));
        }
        mView.setMomentBounds(bounds, true /* compact */, false /* interactionBlocked */);
        mExternalDownTime = android.os.SystemClock.uptimeMillis();
        mExternalX = x;
        mExternalY = y;
        mView.mDownRawX = Math.round(x);
        mView.mDownRawY = Math.round(y);
        mView.mStartCenterX = bounds.centerX();
        mView.mStartCenterY = bounds.centerY();
        mView.mStartMomentBounds.set(bounds);
        mView.mActivePointerId = 0;
        mView.mDragging = true;
        mView.mCompactMagnetized = false;
        mView.cancelCompactMotion();
        mView.mCompactMotion.setValues(bounds.exactCenterX(), bounds.exactCenterY(), 0f,
                false /* dispatch */);
        mView.obtainCompactVelocityTracker();
        final MotionEvent down = externalCompactEvent(MotionEvent.ACTION_DOWN);
        mView.addCompactVelocityMovement(down);
        down.recycle();
        getCompactDismissWindow().show(mTask.mSurfaceControl);
    }

    void moveExternalCompactDrag(float x, float y) {
        if (mDestroyed || mView == null) return;
        mExternalX = x;
        mExternalY = y;
        final MotionEvent move = externalCompactEvent(MotionEvent.ACTION_MOVE);
        mView.addCompactVelocityMovement(move);
        mView.updateCompactDrag(move);
        move.recycle();
    }

    void finishExternalCompactDrag(boolean cancelled) {
        if (mDestroyed || mView == null) return;
        final MotionEvent end = externalCompactEvent(
                cancelled ? MotionEvent.ACTION_CANCEL : MotionEvent.ACTION_UP);
        mView.addCompactVelocityMovement(end);
        if (cancelled) {
            mView.cancelCompactGesture();
        } else {
            mView.finishCompactGesture();
        }
        end.recycle();
    }

    private MotionEvent externalCompactEvent(int action) {
        return MotionEvent.obtain(mExternalDownTime, android.os.SystemClock.uptimeMillis(),
                action, mExternalX, mExternalY, 0);
    }

    void showOrUpdate(Rect momentBounds, boolean compact, boolean interactionBlocked) {
        if (mDestroyed) {
            return;
        }
        final Rect bounds = new Rect(momentBounds);
        mHandler.post(() -> {
            if (mDestroyed) {
                return;
            }
            if (mView == null) {
                mView = new HandleView(mContext.createWindowContext(TYPE_NAVIGATION_BAR_PANEL, null));
            }
            mView.setMomentBounds(bounds, compact, interactionBlocked);
            if (!mAdded) {
                addWindow();
            } else {
                updateWindowLayout(bounds);
                getWindowManager().updateViewLayout(mView, mLayoutParams);
                updateSurfaceLayer();
                mView.invalidate();
            }
        });
    }

    Rect getLastWindowBounds() {
        synchronized (mLastWindowBounds) {
            return new Rect(mLastWindowBounds);
        }
    }

    void destroy() {
        if (mDestroyed) {
            return;
        }
        mDestroyed = true;
        mHandler.postAtFrontOfQueue(() -> {
            if (mView != null && !mAdded) {
                mView.mDragging = false;
                mView.abortCompactInteraction();
            }
            if (mAdded && mView != null && getWindowManager() != null) {
                getWindowManager().removeViewImmediate(mView);
            }
            mAdded = false;
            mSurfaceLayerUpdateScheduled = false;
            mView = null;
            if (mCompactDismissWindow != null) {
                mCompactDismissWindow.destroy();
                mCompactDismissWindow = null;
            }
        });
    }

    private void addWindow() {
        if (getWindowManager() == null || mView == null) {
            return;
        }
        mLayoutParams.type = TYPE_NAVIGATION_BAR_PANEL;
        mLayoutParams.format = TRANSLUCENT;
        mLayoutParams.flags = LayoutParams.FLAG_NOT_FOCUSABLE
                | LayoutParams.FLAG_NOT_TOUCH_MODAL
                | LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                | LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        mLayoutParams.privateFlags = PRIVATE_FLAG_TRUSTED_OVERLAY
                | LayoutParams.PRIVATE_FLAG_NO_MOVE_ANIMATION;
        mLayoutParams.setFitInsetsTypes(0);
        mLayoutParams.gravity = Gravity.LEFT | Gravity.TOP;
        updateWindowLayout(mView.getMomentBounds());
        mLayoutParams.setTitle("MomentHandle#" + mTask.mTaskId);
        getWindowManager().addView(mView, mLayoutParams);
        mAdded = true;
        scheduleSurfaceLayerUpdate();
    }

    private void scheduleSurfaceLayerUpdate() {
        if (mView == null || mSurfaceLayerUpdateScheduled) {
            return;
        }
        mSurfaceLayerUpdateScheduled = true;
        final ViewTreeObserver observer = mView.getViewTreeObserver();
        observer.addOnPreDrawListener(
                new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        if (observer.isAlive()) {
                            observer.removeOnPreDrawListener(this);
                        }
                        mSurfaceLayerUpdateScheduled = false;
                        updateSurfaceLayer();
                        return true;
                    }
                });
    }

    private void updateSurfaceLayer() {
        if (!mAdded || mView == null || mView.getViewRootImpl() == null) {
            scheduleSurfaceLayerUpdate();
            return;
        }
        final SurfaceControl windowSurface = mView.getViewRootImpl().getSurfaceControl();
        final SurfaceControl taskSurface = mTask.mSurfaceControl;
        if (windowSurface == null || !windowSurface.isValid()
                || taskSurface == null || !taskSurface.isValid()) {
            scheduleSurfaceLayerUpdate();
            return;
        }
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            t.setRelativeLayer(windowSurface, taskSurface, 3).apply();
        }
    }

    private void updateWindowLayout(Rect momentBounds) {
        final Rect stash = getStashHandleBounds(momentBounds);
        if (!stash.isEmpty()) {
            mLayoutParams.x = stash.left;
            mLayoutParams.y = stash.top;
            mLayoutParams.width = stash.width();
            mLayoutParams.height = stash.height();
            if (mView != null) mView.setTaskOffsetX(0);
            synchronized (mLastWindowBounds) {
                mLastWindowBounds.set(stash);
            }
            return;
        }
        final int touchHeight = dpToPx(HANDLE_TOUCH_HEIGHT_DP);
        final int cornerInset = dpToPx(CORNER_TOUCH_SIZE_DP) / 2;
        final int topInset = cornerInset;
        final int windowWidth = momentBounds.width() + cornerInset * 2;
        mLayoutParams.x = momentBounds.centerX() - windowWidth / 2;
        mLayoutParams.y = momentBounds.top - topInset;
        mLayoutParams.width = Math.max(1, windowWidth);
        mLayoutParams.height = Math.max(1,
                momentBounds.height() + topInset + cornerInset + touchHeight);
        final int taskOffsetX = momentBounds.left - mLayoutParams.x;
        if (mView != null) {
            mView.setTaskOffsetX(taskOffsetX);
        } else {
            mTaskOffsetX = taskOffsetX;
        }
        synchronized (mLastWindowBounds) {
            mLastWindowBounds.set(mLayoutParams.x, mLayoutParams.y,
                    mLayoutParams.x + mLayoutParams.width,
                    mLayoutParams.y + mLayoutParams.height);
        }
    }

    private Rect getStashHandleBounds(Rect bounds) {
        if (!mController.isMomentCompact(mTask)) return new Rect();
        final Rect display = mController.getMomentDisplayBounds(mTask);
        // Derive presentation from actual geometry, not an animation-end callback. This also
        // remains correct when the interaction window is recreated.
        final boolean left = bounds.right <= display.left;
        final boolean right = bounds.left >= display.right;
        if (!left && !right) return new Rect();
        final int touchWidth = dpToPx(STASH_TOUCH_WIDTH_DP);
        final int height = dpToPx(STASH_TOUCH_HEIGHT_DP);
        final Rect movement = mController.getMomentCompactMovementBounds(mTask);
        final int cy = Math.max(movement.top, Math.min(movement.bottom, bounds.centerY()));
        final int x = left ? display.left : display.right - touchWidth;
        return new Rect(x, cy - height / 2, x + touchWidth, cy + height / 2);
    }

    private WindowManager getWindowManager() {
        if (mWindowManager == null) {
            mWindowManager = mContext.getSystemService(WindowManager.class);
        }
        return mWindowManager;
    }

    private int dpToPx(int dp) {
        return (int) (dp * mContext.getResources().getDisplayMetrics().density + 0.5f);
    }

    private final class HandleView extends FrameLayout
            implements ViewTreeObserver.OnComputeInternalInsetsListener {

        private final Rect mMomentBounds = new Rect();
        private final Region mHitTestRegion = new Region();
        private final Paint mStashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private com.android.internal.dynamicanimation.animation.SpringAnimation mStashAnimator;
        private boolean mStashVisible;
        private float mStashAlpha;
        private final int mTouchSlop;
        private final int mDoubleTapSlopSquared;
        private final int mMaximumFlingVelocity;
        private final Vibrator mVibrator;
        private final VibrationAttributes mVibrationAttributes =
                VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH);

        private boolean mCloseTriggered;
        private boolean mDragging;
        private boolean mResizing;
        private boolean mResizeUsingHorizontalAxis;
        private boolean mCompact;
        private boolean mInteractionBlocked;
        private boolean mCompactMagnetized;
        private boolean mCompactSpringingToTouch;
        private boolean mCompactDismissing;
        private int mCompactStashedSide;
        private float mCompactDragCenterX;
        private float mCompactDragCenterY;
        private final MomentCompactMotionRunner mCompactMotion;
        private final MomentDragMotion mDragMotion;
        private VelocityTracker mCompactVelocityTracker;
        private float mCompactVelocityX;
        private float mCompactVelocityY;
        private boolean mExceededTouchSlop;
        private int mResizeEdges = RESIZE_EDGE_NONE;
        private int mActivePointerId = MotionEvent.INVALID_POINTER_ID;
        private int mDownRawX;
        private int mDownRawY;
        private int mStartCenterX;
        private int mStartCenterY;
        private int mResizeFixedX;
        private int mResizeFixedY;
        private float mResizeStartVectorX;
        private float mResizeStartVectorY;
        private float mResizeStartScale;
        private long mLastTapUpTime;
        private int mLastTapRawX;
        private int mLastTapRawY;
        private final Rect mStartMomentBounds = new Rect();

        private final Runnable mSingleTapRunnable = () -> {
            mLastTapUpTime = 0;
            mController.performMomentBack(mTask);
        };
        private final Runnable mLongPressRunnable = () -> {
            if (mCompact || mInteractionBlocked || mDragging || mResizing
                    || mExceededTouchSlop || mCloseTriggered) {
                return;
            }
            mCloseTriggered = true;
            removeCallbacks(mSingleTapRunnable);
            mLastTapUpTime = 0;
            mController.closeMomentTask(mTask.mTaskId);
        };

        HandleView(Context context) {
            super(context);
            setClipChildren(false);
            final ViewConfiguration configuration = ViewConfiguration.get(context);
            mTouchSlop = configuration.getScaledTouchSlop();
            final int doubleTapSlop = configuration.getScaledDoubleTapSlop();
            mDoubleTapSlopSquared = doubleTapSlop * doubleTapSlop;
            mMaximumFlingVelocity = configuration.getScaledMaximumFlingVelocity();
            mVibrator = context.getSystemService(Vibrator.class);
            mCompactMotion = new MomentCompactMotionRunner(this::applyCompactMotion);
            mDragMotion = new MomentDragMotion(getResources().getDisplayMetrics().density,
                    (x, y) -> {
                        if (mDestroyed || mCompact || mInteractionBlocked) return;
                        applyInteractiveMomentBounds(mController.moveMomentTask(
                                mTask, Math.round(x), Math.round(y)));
                    });
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            getViewTreeObserver().addOnComputeInternalInsetsListener(this);
        }

        @Override
        protected void onDetachedFromWindow() {
            removeCallbacks(mSingleTapRunnable);
            cancelNonCompactGesture();
            abortCompactInteraction();
            if (mStashAnimator != null) mStashAnimator.cancel();
            getViewTreeObserver().removeOnComputeInternalInsetsListener(this);
            super.onDetachedFromWindow();
        }

        void setMomentBounds(Rect bounds, boolean compact, boolean interactionBlocked) {
            if ((!mInteractionBlocked && interactionBlocked) || (!mCompact && compact)) {
                cancelNonCompactGesture();
            }
            if ((mCompact && !compact) || (!mInteractionBlocked && interactionBlocked)) {
                abortCompactInteraction();
            }
            if (mCompact && !compact && mCompactDismissWindow != null) {
                mCompactDismissWindow.destroy();
                mCompactDismissWindow = null;
            }
            if (!mCompact && compact) {
                mCompactMotion.setValues(bounds.exactCenterX(), bounds.exactCenterY(), 0f,
                        false /* dispatch */);
                mCompactDismissing = false;
                mCompactStashedSide =
                        mController.getMomentCompactStashedSide(mTask);
            } else if (compact && !mDragging && !mCompactDismissing
                    && !mCompactMotion.isRunning()) {
                mCompactMotion.setValues(bounds.exactCenterX(), bounds.exactCenterY(),
                        mCompactMotion.getMagnetProgress(), false /* dispatch */);
            }
            mMomentBounds.set(bounds);
            mCompact = compact;
            mInteractionBlocked = interactionBlocked;
            mCompactStashedSide = mController.getMomentCompactStashedSide(mTask);
            final boolean stashVisible = !getStashHandleBounds(bounds).isEmpty();
            if (stashVisible != mStashVisible) {
                mStashVisible = stashVisible;
                if (mStashAnimator != null) mStashAnimator.cancel();
                mStashAnimator = MomentMotion.spring(mStashAlpha, stashVisible ? 1 : 0, 0,
                        MomentMotion.DEFAULT_EFFECTS, .001f);
                mStashAnimator.addUpdateListener((animation, value, velocity) -> {
                    mStashAlpha = MomentMotion.clamp(value);
                    invalidate();
                });
                mStashAnimator.start();
            }
            requestLayout();
            invalidate();
        }

        void setMomentBounds(Rect bounds) {
            setMomentBounds(bounds, mCompact, mInteractionBlocked);
        }

        boolean isCompact() {
            return mCompact;
        }

        boolean isInteractionBlocked() {
            return mInteractionBlocked;
        }

        Rect getMomentBounds() {
            return new Rect(mMomentBounds);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    updateTouchableRegion(mHitTestRegion);
                    if (!mHitTestRegion.contains((int) event.getX(), (int) event.getY())) {
                        return false;
                    }
                    if (mInteractionBlocked || mCompactDismissing) {
                        return true;
                    }
                    mDownRawX = (int) event.getRawX();
                    mDownRawY = (int) event.getRawY();
                    mActivePointerId = event.getPointerId(0);
                    mStartCenterX = mMomentBounds.centerX();
                    mStartCenterY = mMomentBounds.centerY();
                    mStartMomentBounds.set(mMomentBounds);
                    mDragMotion.begin(mMomentBounds.exactCenterX(), mMomentBounds.exactCenterY());
                    mCloseTriggered = false;
                    mDragging = false;
                    mResizing = false;
                    mCompactMagnetized = false;
                    mExceededTouchSlop = false;
                    final long timeSinceLastTap = event.getEventTime() - mLastTapUpTime;
                    if (mLastTapUpTime != 0 && timeSinceLastTap <= DOUBLE_TAP_TIMEOUT_MS) {
                        removeCallbacks(mSingleTapRunnable);
                    }
                    if (mCompact) {
                        obtainCompactVelocityTracker();
                        addCompactVelocityMovement(event);
                        mLastTapUpTime = 0;
                        return true;
                    }
                    mResizeEdges = getResizeEdges(event.getX(), event.getY());
                    if (mResizeEdges != RESIZE_EDGE_NONE) {
                        prepareResizeGesture();
                        mLastTapUpTime = 0;
                        return true;
                    }
                    if (timeSinceLastTap > DOUBLE_TAP_TIMEOUT_MS) {
                        mLastTapUpTime = 0;
                    }
                    mHandleSurfaces.animateBottomPress(true);
                    obtainCompactVelocityTracker();
                    addCompactVelocityMovement(event);
                    postDelayed(mLongPressRunnable, LONG_PRESS_TIMEOUT_MS);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (mInteractionBlocked) {
                        return true;
                    }
                    if (mCloseTriggered) {
                        return true;
                    }
                    if (mCompact) {
                        addCompactVelocityMovement(event);
                        updateCompactDrag(event);
                        return true;
                    }
                    if (mResizeEdges != RESIZE_EDGE_NONE) {
                        updateResizeGesture(event);
                        return true;
                    }
                    final int pointerIndex = getActivePointerIndex(event);
                    addCompactVelocityMovement(event);
                    final int dx = (int) event.getRawX(pointerIndex) - mDownRawX;
                    final int dy = (int) event.getRawY(pointerIndex) - mDownRawY;
                    mExceededTouchSlop |= Math.hypot(dx, dy) > mTouchSlop;
                    if (!mDragging && mExceededTouchSlop) {
                        mController.beginInteraction(mTask);
                        mDragging = true;
                        removeCallbacks(mLongPressRunnable);
                        removeCallbacks(mSingleTapRunnable);
                    }
                    if (mDragging) {
                        mDragMotion.track(mStartCenterX + dx, mStartCenterY + dy);
                    }
                    return true;
                case MotionEvent.ACTION_POINTER_UP:
                    if (mCompact) {
                        addCompactVelocityMovement(event);
                        final int actionIndex = event.getActionIndex();
                        if (event.getPointerId(actionIndex) == mActivePointerId) {
                            final int newIndex = actionIndex == 0 ? 1 : 0;
                            mActivePointerId = event.getPointerId(newIndex);
                            mStartCenterX = Math.round(mDragging
                                    ? mCompactDragCenterX : mMomentBounds.exactCenterX());
                            mStartCenterY = Math.round(mDragging
                                    ? mCompactDragCenterY : mMomentBounds.exactCenterY());
                            mDownRawX = Math.round(event.getRawX(newIndex));
                            mDownRawY = Math.round(event.getRawY(newIndex));
                        }
                        return true;
                    }
                    final int actionIndex = event.getActionIndex();
                    if (event.getPointerId(actionIndex) == mActivePointerId) {
                        final int newIndex = actionIndex == 0 ? 1 : 0;
                        mActivePointerId = event.getPointerId(newIndex);
                        mStartCenterX = mMomentBounds.centerX();
                        mStartCenterY = mMomentBounds.centerY();
                        mDownRawX = Math.round(event.getRawX(newIndex));
                        mDownRawY = Math.round(event.getRawY(newIndex));
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (mInteractionBlocked) {
                        return true;
                    }
                    if (mCloseTriggered) {
                        return true;
                    }
                    removeCallbacks(mLongPressRunnable);
                    if (mCompact) {
                        addCompactVelocityMovement(event);
                        finishCompactGesture();
                        return true;
                    }
                    if (mResizeEdges != RESIZE_EDGE_NONE) {
                        mController.finishMomentResize(mTask, mResizeStartScale);
                        resetResizeGesture();
                        return true;
                    }
                    addCompactVelocityMovement(event);
                    computeCompactVelocity();
                    if (mDragging) mDragMotion.release(mCompactVelocityX, mCompactVelocityY);
                    recycleCompactVelocityTracker();
                    if (!mDragging && !mExceededTouchSlop && isDoubleTap(event)) {
                        removeCallbacks(mSingleTapRunnable);
                        mLastTapUpTime = 0;
                        mController.expandMomentTaskAnimated(mTask.mTaskId);
                    } else {
                        if (!mDragging && !mExceededTouchSlop) {
                            mLastTapUpTime = event.getEventTime();
                            mLastTapRawX = (int) event.getRawX();
                            mLastTapRawY = (int) event.getRawY();
                            removeCallbacks(mSingleTapRunnable);
                            postDelayed(mSingleTapRunnable, DOUBLE_TAP_TIMEOUT_MS);
                        } else {
                            mLastTapUpTime = 0;
                        }
                        mHandleSurfaces.animateBottomPress(false);
                    }
                    mDragging = false;
                    mExceededTouchSlop = false;
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (mInteractionBlocked) {
                        return true;
                    }
                    if (mCloseTriggered) {
                        return true;
                    }
                    removeCallbacks(mLongPressRunnable);
                    if (mCompact) {
                        addCompactVelocityMovement(event);
                        cancelCompactGesture();
                        return true;
                    }
                    if (mResizeEdges != RESIZE_EDGE_NONE) {
                        resetResizeGesture();
                        return true;
                    }
                    mLastTapUpTime = 0;
                    mHandleSurfaces.animateBottomPress(false);
                    mDragMotion.cancel();
                    recycleCompactVelocityTracker();
                    mDragging = false;
                    mExceededTouchSlop = false;
                    return true;
                case MotionEvent.ACTION_OUTSIDE:
                    return false;
                default:
                    return false;
            }
        }

        @Override
        public void onComputeInternalInsets(ViewTreeObserver.InternalInsetsInfo info) {
            updateTouchableRegion(info.touchableRegion);
            info.setTouchableInsets(TOUCHABLE_INSETS_REGION);
        }

        private void updateTouchableRegion(Region region) {
            if (mMomentBounds.isEmpty()) {
                region.setEmpty();
                return;
            }
            final int touchHeight = dpToPx(HANDLE_TOUCH_HEIGHT_DP);
            final int cornerSize = dpToPx(CORNER_TOUCH_SIZE_DP);
            final int cornerInset = cornerSize / 2;
            final int taskLeft = getTaskLeft();
            final int taskTop = getTaskTop();
            final int taskRight = taskLeft + mMomentBounds.width();
            final int taskBottom = taskTop + mMomentBounds.height();
            if (mCompact || mInteractionBlocked) {
                if (!getStashHandleBounds(mMomentBounds).isEmpty()) {
                    region.set(0, 0, getWidth(), getHeight());
                    return;
                }
                region.set(taskLeft, taskTop, taskRight, taskBottom);
                return;
            }
            region.set(taskLeft, taskBottom, taskRight, taskBottom + touchHeight);
            region.op(taskLeft - cornerInset, taskTop - cornerInset,
                    taskLeft - cornerInset + cornerSize, taskTop - cornerInset + cornerSize,
                    Region.Op.UNION);
            region.op(taskRight - cornerInset, taskTop - cornerInset,
                    taskRight - cornerInset + cornerSize, taskTop - cornerInset + cornerSize,
                    Region.Op.UNION);
            region.op(taskLeft - cornerInset, taskBottom - cornerInset,
                    taskLeft - cornerInset + cornerSize, taskBottom - cornerInset + cornerSize,
                    Region.Op.UNION);
            region.op(taskRight - cornerInset, taskBottom - cornerInset,
                    taskRight - cornerInset + cornerSize, taskBottom - cornerInset + cornerSize,
                    Region.Op.UNION);
        }

        private int getTaskTop() {
            return dpToPx(CORNER_TOUCH_SIZE_DP) / 2;
        }

        private int getTaskLeft() {
            return mTaskOffsetX;
        }

        void setTaskOffsetX(int taskOffsetX) {
            if (mTaskOffsetX == taskOffsetX) {
                return;
            }
            mTaskOffsetX = taskOffsetX;
            requestLayout();
            invalidate();
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            if (!getStashHandleBounds(mMomentBounds).isEmpty()) {
                // Preserve SunOS-Evo's unoutlined capsule, but keep its physical size legible
                // when Compact is much smaller than the reference Mini window.
                final float density = getResources().getDisplayMetrics().density;
                final float scale = mController.getMomentTaskScale(mTask);
                final float halfWidth = Math.max(STASH_BAR_MIN_THICKNESS_DP,
                        STASH_BAR_THICKNESS_DP * scale) * density / 2f;
                final float halfHeight = Math.max(STASH_BAR_MIN_LENGTH_DP,
                        STASH_BAR_LENGTH_DP * scale) * density / 2f;
                final float margin = STASH_BAR_MARGIN_DP * density * scale;
                final Rect display = mController.getMomentDisplayBounds(mTask);
                final boolean left = mMomentBounds.right <= display.left;
                final float cx = left ? margin + halfWidth : getWidth() - margin - halfWidth;
                final float cy = getHeight() / 2f;
                final float radius = Math.max(STASH_BAR_MIN_THICKNESS_DP / 2f,
                        STASH_BAR_RADIUS_DP * scale) * density;
                mStashPaint.setColor(STASH_BAR_COLOR);
                mStashPaint.setAlpha(Math.round(255 * mStashAlpha));
                canvas.drawRoundRect(cx - halfWidth, cy - halfHeight,
                        cx + halfWidth, cy + halfHeight, radius, radius, mStashPaint);
            }
            super.dispatchDraw(canvas);
        }

        private int getResizeEdges(float x, float y) {
            final int cornerSize = dpToPx(CORNER_TOUCH_SIZE_DP);
            final int cornerInset = cornerSize / 2;
            final int taskLeft = getTaskLeft();
            final int taskTop = getTaskTop();
            final int taskRight = taskLeft + mMomentBounds.width();
            final int taskBottom = taskTop + mMomentBounds.height();
            final boolean left = x >= taskLeft - cornerInset
                    && x < taskLeft - cornerInset + cornerSize;
            final boolean right = x > taskRight - cornerInset
                    && x <= taskRight - cornerInset + cornerSize;
            final boolean top = y >= taskTop - cornerInset
                    && y < taskTop - cornerInset + cornerSize;
            final boolean bottom = y > taskBottom - cornerInset
                    && y <= taskBottom - cornerInset + cornerSize;
            if (!(left || right) || !(top || bottom)) {
                return RESIZE_EDGE_NONE;
            }
            return (left ? RESIZE_EDGE_LEFT : RESIZE_EDGE_RIGHT)
                    | (top ? RESIZE_EDGE_TOP : RESIZE_EDGE_BOTTOM);
        }

        private void prepareResizeGesture() {
            final boolean resizeFromLeft = (mResizeEdges & RESIZE_EDGE_LEFT) != 0;
            final boolean resizeFromTop = (mResizeEdges & RESIZE_EDGE_TOP) != 0;
            mResizeFixedX = resizeFromLeft ? mStartMomentBounds.right : mStartMomentBounds.left;
            mResizeFixedY = resizeFromTop ? mStartMomentBounds.bottom : mStartMomentBounds.top;
            final int movingX = resizeFromLeft
                    ? mStartMomentBounds.left : mStartMomentBounds.right;
            final int movingY = resizeFromTop
                    ? mStartMomentBounds.top : mStartMomentBounds.bottom;
            mResizeStartVectorX = movingX - mResizeFixedX;
            mResizeStartVectorY = movingY - mResizeFixedY;
            mResizeStartScale = mController.getMomentTaskScale(mTask);
        }

        private void updateResizeGesture(MotionEvent event) {
            final int pointerIndex = getActivePointerIndex(event);
            final int dx = (int) event.getRawX(pointerIndex) - mDownRawX;
            final int dy = (int) event.getRawY(pointerIndex) - mDownRawY;
            if (!mResizing && Math.hypot(dx, dy) <= mTouchSlop) {
                return;
            }
            if (!mResizing) {
                mController.beginInteraction(mTask);
                final float relativeDx = Math.abs(dx / mResizeStartVectorX);
                final float relativeDy = Math.abs(dy / mResizeStartVectorY);
                mResizeUsingHorizontalAxis = relativeDx >= relativeDy;
                mResizing = true;
                mController.setMomentResizing(mTask, true);
            }
            final float pointerVectorX = event.getRawX(pointerIndex) - mResizeFixedX;
            final float pointerVectorY = event.getRawY(pointerIndex) - mResizeFixedY;
            final float scaleFactor = mResizeUsingHorizontalAxis
                    ? pointerVectorX / mResizeStartVectorX
                    : pointerVectorY / mResizeStartVectorY;
            final boolean resizeFromLeft = (mResizeEdges & RESIZE_EDGE_LEFT) != 0;
            final boolean resizeFromTop = (mResizeEdges & RESIZE_EDGE_TOP) != 0;
            final Rect resizedBounds = mController.resizeMomentTask(mTask,
                    mResizeStartScale * scaleFactor, mResizeFixedX, mResizeFixedY,
                    resizeFromLeft, resizeFromTop);
            applyInteractiveMomentBounds(resizedBounds);
        }

        private void applyInteractiveMomentBounds(Rect bounds) {
            if (bounds.isEmpty()) {
                return;
            }
            setMomentBounds(bounds);
            updateWindowLayout(bounds);
            final WindowManager windowManager = getWindowManager();
            if (mAdded && windowManager != null) {
                windowManager.updateViewLayout(this, MomentHandleWindow.this.mLayoutParams);
            }
        }

        private void resetResizeGesture() {
            if (mResizing) mController.setMomentResizing(mTask, false);
            mResizeEdges = RESIZE_EDGE_NONE;
            mResizing = false;
            mLastTapUpTime = 0;
        }

        private void cancelNonCompactGesture() {
            mDragMotion.cancel();
            removeCallbacks(mLongPressRunnable);
            mHandleSurfaces.animateBottomPress(false);
            mDragging = false;
            mExceededTouchSlop = false;
            mActivePointerId = MotionEvent.INVALID_POINTER_ID;
            resetResizeGesture();
        }

        private void updateCompactDrag(MotionEvent event) {
            final int pointerIndex = getActivePointerIndex(event);
            final float rawX = event.getRawX(pointerIndex);
            final float rawY = event.getRawY(pointerIndex);
            final int dx = (int) rawX - mDownRawX;
            final int dy = (int) rawY - mDownRawY;
            if (!mDragging && Math.hypot(dx, dy) <= mTouchSlop) {
                return;
            }
            if (!mDragging) {
                mController.beginInteraction(mTask);
                mDragging = true;
                cancelCompactMotion();
                getCompactDismissWindow().show(mTask.mSurfaceControl);
            }
            final MomentCompactDismissWindow dismissWindow = getCompactDismissWindow();
            mCompactDragCenterX = mStartCenterX + dx;
            mCompactDragCenterY = mStartCenterY + dy;
            final boolean inMagneticTarget = dismissWindow.isInMagneticTarget(
                    rawX, rawY);
            computeCompactVelocity();
            if (!mCompactMagnetized && inMagneticTarget
                    && Math.abs(mCompactVelocityX) <= COMPACT_MAGNET_MAX_X_VELOCITY) {
                mCompactMagnetized = true;
                mCompactSpringingToTouch = false;
                vibrate(VibrationEffect.EFFECT_HEAVY_CLICK);
                mCompactMotion.springTo(dismissWindow.getTargetCenterX(),
                        dismissWindow.getTargetCenterY(), 1f, mCompactVelocityX,
                        mCompactVelocityY,
                        COMPACT_MAGNET_STIFFNESS, MomentMotion.DEFAULT_SPATIAL.damping, null);
            } else if (mCompactMagnetized && !inMagneticTarget) {
                mCompactMagnetized = false;
                vibrate(VibrationEffect.EFFECT_TICK);
                mCompactMotion.springTo(mCompactDragCenterX, mCompactDragCenterY, 0f,
                        mCompactVelocityX, mCompactVelocityY, COMPACT_CATCH_UP_STIFFNESS,
                        COMPACT_NO_BOUNCE, () -> mCompactSpringingToTouch = false);
                mCompactSpringingToTouch = true;
            } else if (!mCompactMagnetized) {
                if (mCompactSpringingToTouch
                        && mCompactMotion.retargetSpring(mCompactDragCenterX,
                                mCompactDragCenterY, 0f)) {
                    // The catch-up spring now follows the current touch point.
                } else {
                    mCompactMotion.setValues(mCompactDragCenterX, mCompactDragCenterY, 0f,
                            true /* dispatch */);
                }
            }
        }

        private void finishCompactGesture() {
            if (mDragging) {
                computeCompactVelocity();
                recycleCompactVelocityTracker();
                if (mCompactMagnetized) {
                    cancelCompactMotion();
                    if (mCompactVelocityY < -COMPACT_FLING_UNSTUCK_MIN_VELOCITY) {
                        mCompactMagnetized = false;
                        getCompactDismissWindow().hide();
                        startCompactSnap(mCompactVelocityX, mCompactVelocityY,
                                true /* allowStash */);
                    } else {
                        vibrate(VibrationEffect.EFFECT_HEAVY_CLICK);
                        mHandler.post(this::startCompactDismiss);
                    }
                } else {
                    startCompactSnap(mCompactVelocityX, mCompactVelocityY,
                            true /* allowStash */);
                }
            } else {
                recycleCompactVelocityTracker();
                cancelCompactMotion();
                if (mCompactStashedSide != 0) {
                    startCompactSnap(0f, 0f, false /* allowStash */);
                } else {
                    mController.restoreMomentCompact(mTask);
                }
            }
            mDragging = false;
        }

        private void cancelCompactGesture() {
            recycleCompactVelocityTracker();
            cancelCompactMotion();
            if (mDragging) {
                mCompactStashedSide = 0;
                mController.setMomentCompactStashedSide(mTask, 0);
                mController.finishMomentCompactDrag(mTask);
                getCompactDismissWindow().hide();
            }
            mDragging = false;
            mCompactMagnetized = false;
            mCompactMotion.setValues(mCompactMotion.getCenterX(), mCompactMotion.getCenterY(), 0f,
                    false /* dispatch */);
        }

        private void startCompactSnap(float velocityX, float velocityY, boolean allowStash) {
            mController.beginInteraction(mTask);
            final Rect movementBounds =
                    mController.getMomentCompactMovementBounds(mTask);
            if (movementBounds.isEmpty()) {
                mController.finishMomentCompactDrag(mTask);
                return;
            }
            if (mCompactMotion.getCenterX() == 0f && mCompactMotion.getCenterY() == 0f) {
                mCompactMotion.setValues(mMomentBounds.exactCenterX(),
                        mMomentBounds.exactCenterY(), mCompactMotion.getMagnetProgress(),
                        false /* dispatch */);
            }
            final int compactWidth = mStartMomentBounds.width() > 0
                    ? mStartMomentBounds.width() : mMomentBounds.width();
            final boolean wasStashed = mCompactStashedSide != 0;
            boolean stashLeft = allowStash && mCompactStashedSide != 1
                    && mController.canStashMomentCompact(mTask, -1)
                    && (velocityX < -COMPACT_STASH_VELOCITY_THRESHOLD
                            || mCompactMotion.getCenterX()
                                    < movementBounds.left - compactWidth / 2f);
            boolean stashRight = allowStash && mCompactStashedSide != -1
                    && mController.canStashMomentCompact(mTask, 1)
                    && (velocityX > COMPACT_STASH_VELOCITY_THRESHOLD
                            || mCompactMotion.getCenterX()
                                     > movementBounds.right + compactWidth / 2f);
            if (stashLeft || stashRight) {
                // The collection owns the animation and all members' stashed state.
                // Clear the old view's drag before its input window is detached.
                cancelCompactMotion();
                mDragging = false;
                mCompactMagnetized = false;
                getCompactDismissWindow().hide();
                if (mController.stashMomentCompactCollection(mTask, stashLeft ? -1 : 1)) return;
                // Admission may have changed since hit testing; fall back to on-screen snap.
                stashRight = false;
                stashLeft = false;
            }
            if (velocityX == 0f) {
                velocityX = mCompactMotion.getCenterX() < movementBounds.exactCenterX()
                        ? -0.001f : 0.001f;
            }
            final Rect display = mController.getMomentDisplayBounds(mTask);
            final float leftStashX = display.left - compactWidth / 2f - dpToPx(5);
            final float rightStashX = display.right
                    + compactWidth / 2f + dpToPx(5);
            final int targetStashedSide;
            if (stashLeft) {
                targetStashedSide = -1;
                velocityX = Math.min(velocityX, -0.001f);
            } else if (stashRight) {
                targetStashedSide = 1;
                velocityX = Math.max(velocityX, 0.001f);
            } else {
                targetStashedSide = 0;
            }
            if ((stashLeft || stashRight) && !wasStashed) {
                velocityY = 0f;
            }
            mCompactMagnetized = false;
            mCompactSpringingToTouch = false;
            getCompactDismissWindow().hide();
            final float flingMinX = stashLeft || stashRight
                    ? leftStashX : movementBounds.left;
            final float flingMaxX = stashLeft || stashRight
                    ? rightStashX : movementBounds.right;
            mCompactMotion.flingThenSpring(flingMinX, flingMaxX, velocityX,
                    movementBounds.top, movementBounds.bottom, velocityY,
                    () -> {
                        mCompactStashedSide = targetStashedSide;
                        mController.setMomentCompactStashedSide(
                                mTask, targetStashedSide);
                        if (targetStashedSide == 0) {
                            mController.finishMomentCompactDrag(mTask);
                        }
                    });
        }

        private void startCompactDismiss() {
            if (!mCompact || !mCompactMagnetized) {
                return;
            }
            mCompactDismissing = true;
            getCompactDismissWindow().hide();
            final float targetY = mController.getMomentDisplayBottom(mTask)
                    + mStartMomentBounds.height() + mMomentBounds.height() / 2f;
            mCompactMotion.dismissTo(targetY,
                    () -> mController.dismissMomentCompactTask(mTask));
        }

        private void obtainCompactVelocityTracker() {
            recycleCompactVelocityTracker();
            mCompactVelocityTracker = VelocityTracker.obtain();
        }

        private void addCompactVelocityMovement(MotionEvent event) {
            if (mCompactVelocityTracker == null) {
                return;
            }
            final MotionEvent rawEvent = MotionEvent.obtain(event);
            rawEvent.offsetLocation(event.getRawX() - event.getX(),
                    event.getRawY() - event.getY());
            mCompactVelocityTracker.addMovement(rawEvent);
            rawEvent.recycle();
        }

        private void recycleCompactVelocityTracker() {
            if (mCompactVelocityTracker != null) {
                mCompactVelocityTracker.recycle();
                mCompactVelocityTracker = null;
            }
        }

        private void computeCompactVelocity() {
            if (mCompactVelocityTracker == null) {
                mCompactVelocityX = 0f;
                mCompactVelocityY = 0f;
                return;
            }
            mCompactVelocityTracker.computeCurrentVelocity(1000, mMaximumFlingVelocity);
            mCompactVelocityX = mCompactVelocityTracker.getXVelocity(mActivePointerId);
            mCompactVelocityY = mCompactVelocityTracker.getYVelocity(mActivePointerId);
        }

        private int getActivePointerIndex(MotionEvent event) {
            final int index = event.findPointerIndex(mActivePointerId);
            return index >= 0 ? index : 0;
        }

        private void applyCompactMotion(float centerX, float centerY, float magnetProgress) {
            if (mDestroyed || !mCompact) {
                return;
            }
            if (mCompactDismissWindow != null) {
                mCompactDismissWindow.setMagnetProgress(magnetProgress);
            }
            mController.moveMomentCompactTask(mTask, centerX, centerY,
                    magnetProgress, false /* constrainToMovementBounds */);
        }

        private void abortCompactInteraction() {
            cancelCompactMotion();
            recycleCompactVelocityTracker();
            if (mCompactDismissWindow != null) {
                mCompactDismissWindow.hide();
            }
            if (mCompact && mDragging && !mCompactDismissing
                    && mTask.getWindowingMode() == WINDOWING_MODE_MOMENT) {
                mCompactStashedSide = 0;
                mController.setMomentCompactStashedSide(mTask, 0);
                mController.finishMomentCompactDrag(mTask);
            }
            mDragging = false;
            mCompactMagnetized = false;
            mCompactDismissing = false;
            mCompactMotion.setValues(mCompactMotion.getCenterX(), mCompactMotion.getCenterY(), 0f,
                    false /* dispatch */);
            mActivePointerId = MotionEvent.INVALID_POINTER_ID;
        }

        private void cancelCompactMotion() {
            mCompactMotion.cancel();
            mCompactSpringingToTouch = false;
        }

        private void vibrate(int effectId) {
            if (mVibrator != null && mVibrator.hasVibrator()) {
                mVibrator.vibrate(VibrationEffect.get(effectId), mVibrationAttributes);
            }
        }

        private boolean isDoubleTap(MotionEvent event) {
            if (mLastTapUpTime == 0
                    || event.getEventTime() - mLastTapUpTime > DOUBLE_TAP_TIMEOUT_MS) {
                return false;
            }
            final int dx = (int) event.getRawX() - mLastTapRawX;
            final int dy = (int) event.getRawY() - mLastTapRawY;
            return dx * dx + dy * dy <= mDoubleTapSlopSquared;
        }
    }

    private MomentCompactDismissWindow getCompactDismissWindow() {
        if (mCompactDismissWindow == null) {
            mCompactDismissWindow = new MomentCompactDismissWindow(mContext, mTask);
        }
        return mCompactDismissWindow;
    }

}
