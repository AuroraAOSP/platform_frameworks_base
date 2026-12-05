/*
 * SPDX-FileCopyrightText: The uwuAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.wm;

import static android.view.WindowManager.LayoutParams.TYPE_NAVIGATION_BAR_PANEL;

import android.app.ActivityThread;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Handler;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.WindowManager;

import com.android.internal.dynamicanimation.animation.SpringAnimation;
import com.android.server.UiThread;

/** A non-interactive backing and a separate, small input handle for an edge collection. */
final class MomentCompactGroupWindow {
    interface PullGesture {
        boolean start(float x, float y);
        void move(float x, float y);
        void finish(boolean cancelled);
    }
    interface HandlePosition {
        void move(float centerY);
    }
    private final Context mContext;
    private final WindowManager mWindowManager;
    private final Handler mHandler = UiThread.getHandler();
    private final WindowManager.LayoutParams mParams = new WindowManager.LayoutParams();
    private final WindowManager.LayoutParams mHandleParams = new WindowManager.LayoutParams();
    private final float mDensity;
    private GroupView mView;
    private HandleView mHandleView;
    private boolean mAdded;
    private boolean mHandleAdded;
    private volatile boolean mDestroyed;
    private SurfaceControl mAnchor;
    private boolean mCollapsed;
    private boolean mBlocked;
    private int mGeneration;
    private int mSide;
    private final Rect mBounds = new Rect();
    private final Rect mDisplayBounds = new Rect();
    private Runnable mPull;
    private Runnable mTap;
    private PullGesture mDrag;
    private HandlePosition mPosition;
    private boolean mPullingSingle;
    private final Runnable mLayerRetry = this::updateLayer;
    private SpringAnimation mReveal;

    MomentCompactGroupWindow(Task task) {
        final Context system = ActivityThread.currentActivityThread().getSystemUiContext();
        mContext = system.createDisplayContext(task.getDisplayContent().getDisplay())
                .createWindowContext(TYPE_NAVIGATION_BAR_PANEL, null);
        mWindowManager = mContext.getSystemService(WindowManager.class);
        mDensity = mContext.getResources().getDisplayMetrics().density;
        mParams.type = TYPE_NAVIGATION_BAR_PANEL;
        mParams.format = PixelFormat.TRANSLUCENT;
        mParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        mParams.privateFlags = WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY
                | WindowManager.LayoutParams.PRIVATE_FLAG_NO_MOVE_ANIMATION;
        mParams.gravity = Gravity.TOP | Gravity.LEFT;
        mParams.setFitInsetsTypes(0);
        mParams.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        mParams.setTitle("Moment Compact collection");
        mHandleParams.copyFrom(mParams);
        mHandleParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        mHandleParams.setTitle("Moment Compact collection handle");
    }

    void show(Rect displayBounds, Rect bounds, boolean collapsed, boolean blocked,
            boolean pullingSingle, int side, int generation, SurfaceControl anchor, Runnable pull,
            Runnable tap, PullGesture drag, HandlePosition position) {
        final Rect copy = new Rect(bounds);
        final Rect display = new Rect(displayBounds);
        mHandler.post(() -> {
            if (mDestroyed) return;
            if (mAdded && mCollapsed == collapsed && mBlocked == blocked
                    && mPullingSingle == pullingSingle && mSide == side && mGeneration == generation
                    && mBounds.equals(copy) && mDisplayBounds.equals(display) && mAnchor == anchor) {
                updateLayer();
                return;
            }
            final boolean changedMode = mCollapsed != collapsed;
            final boolean changedDisplay = !mDisplayBounds.equals(display);
            final boolean changedAnchor = mAnchor != anchor;
            final boolean changedTouchBounds = collapsed && !mBounds.equals(copy);
            mCollapsed = collapsed;
            mBlocked = blocked;
            mPullingSingle = pullingSingle;
            mSide = side;
            mGeneration = generation;
            mBounds.set(copy);
            mDisplayBounds.set(display);
            mAnchor = anchor;
            mPull = blocked ? null : pull;
            mTap = blocked ? null : tap;
            mDrag = blocked ? null : drag;
            mPosition = blocked ? null : position;
            if (mView == null) mView = new GroupView(mContext);
            if (mHandleView == null) mHandleView = new HandleView(mContext);
            if (changedMode) mHandleView.cancelGesture();
            // The full-display backing is permanently non-touchable. A separate,
            // physically small input window owns the handle, even before setInsets arrives.
            mParams.x = display.left;
            mParams.y = display.top;
            mParams.width = Math.max(1, display.width());
            mParams.height = Math.max(1, display.height());
            final boolean reveal = !mHandleAdded && collapsed;
            if (!mAdded) {
                mWindowManager.addView(mView, mParams);
                mAdded = true;
            } else if (changedDisplay) {
                mWindowManager.updateViewLayout(mView, mParams);
            }
            mView.invalidate();
            if (collapsed) {
                mHandleParams.x = copy.left;
                mHandleParams.y = copy.top;
                mHandleParams.width = Math.max(1, copy.width());
                mHandleParams.height = Math.max(1, copy.height());
                mHandleView.setSystemGestureExclusionRects(java.util.Collections.singletonList(
                        new Rect(0, 0, mHandleParams.width, mHandleParams.height)));
                if (!mHandleAdded) {
                    mWindowManager.addView(mHandleView, mHandleParams);
                    mHandleAdded = true;
                } else if (changedDisplay || changedTouchBounds) {
                    mWindowManager.updateViewLayout(mHandleView, mHandleParams);
                }
                mHandleView.invalidate();
            } else {
                removeHandleView();
            }
            if (reveal) {
                if (mReveal != null) mReveal.cancel();
                mHandleView.setAlpha(0f);
                mReveal = MomentMotion.spring(0f, 1f, 0f, MomentMotion.DEFAULT_EFFECTS, .001f);
                mReveal.addUpdateListener((animation, value, velocity) ->
                        mHandleView.setAlpha(MomentMotion.clamp(value)));
                mReveal.start();
            }
            if (changedMode || changedAnchor || changedDisplay || reveal) updateLayer();
        });
    }

    void hide() {
        mHandler.post(this::removeView);
    }

    void destroy() {
        mDestroyed = true;
        mHandler.post(this::removeView);
    }

    private void removeHandleView() {
        if (mReveal != null) {
            mReveal.cancel();
            mReveal = null;
        }
        if (mHandleView != null) mHandleView.cancelGesture();
        if (mHandleAdded) mWindowManager.removeViewImmediate(mHandleView);
        mHandleAdded = false;
    }

    private void removeView() {
        mHandler.removeCallbacks(mLayerRetry);
        removeHandleView();
        if (mAdded) mWindowManager.removeViewImmediate(mView);
        mAdded = false;
        mPull = null;
        mTap = null;
        mDrag = null;
        mPosition = null;
    }

    private void updateLayer() {
        mHandler.removeCallbacks(mLayerRetry);
        if (mDestroyed || !mAdded || mView == null) return;
        final SurfaceControl surface = mView.getViewRootImpl() != null
                ? mView.getViewRootImpl().getSurfaceControl() : null;
        final SurfaceControl handleSurface = mHandleAdded && mHandleView.getViewRootImpl() != null
                ? mHandleView.getViewRootImpl().getSurfaceControl() : null;
        if (surface == null || !surface.isValid() || mAnchor == null || !mAnchor.isValid()) {
            mHandler.postDelayed(mLayerRetry, 32);
            return;
        }
        if (mHandleAdded && (handleSurface == null || !handleSurface.isValid())) {
            mHandler.postDelayed(mLayerRetry, 32);
            return;
        }
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            // The backing is below every member, never over app content or card input.
            t.setRelativeLayer(surface, mAnchor, -1);
            if (mHandleAdded) t.setRelativeLayer(handleSurface, mAnchor, 3);
            t.apply();
        }
    }

    private final class GroupView extends View {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        GroupView(Context context) {
            super(context);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (mCollapsed || mBounds.isEmpty()) return;
            canvas.save();
            canvas.translate(mBounds.left - mDisplayBounds.left,
                    mBounds.top - mDisplayBounds.top);
            if (mSide < 0) {
                canvas.translate(mBounds.width(), 0);
                canvas.scale(-1, 1);
            }
            mPaint.setColor(0x3D25364B);
            final float radius = 20 * mDensity;
            // Extend the outer corners off-screen, leaving only the inside edge rounded.
            canvas.drawRoundRect(0, 0, mBounds.width() + radius, mBounds.height(),
                    radius, radius, mPaint);
            canvas.restore();
        }
    }

    private final class HandleView extends View
            implements ViewTreeObserver.OnComputeInternalInsetsListener {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float mSlop;
        private float mDownX;
        private float mDownY;
        private Runnable mGesturePull;
        private Runnable mGestureTap;
        private boolean mDragged;
        private PullGesture mGestureDrag;
        private PullGesture mActiveDrag;
        private HandlePosition mGesturePosition;
        private boolean mMovingHandle;
        private float mDownCenterY;

        HandleView(Context context) {
            super(context);
            mSlop = ViewConfiguration.get(context).getScaledTouchSlop();
            setContentDescription("Moment Compact collection");
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            getViewTreeObserver().addOnComputeInternalInsetsListener(this);
        }

        @Override
        protected void onDetachedFromWindow() {
            getViewTreeObserver().removeOnComputeInternalInsetsListener(this);
            cancelGesture();
            super.onDetachedFromWindow();
        }

        @Override
        public void onComputeInternalInsets(ViewTreeObserver.InternalInsetsInfo info) {
            info.setTouchableInsets(ViewTreeObserver.InternalInsetsInfo.TOUCHABLE_INSETS_REGION);
            info.touchableRegion.set(0, 0, getWidth(), getHeight());
        }

        void cancelGesture() {
            final PullGesture active = mActiveDrag;
            mActiveDrag = null;
            mGestureDrag = null;
            mGesturePosition = null;
            mGesturePull = null;
            mGestureTap = null;
            if (active != null) active.finish(true);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (mPullingSingle || mBounds.isEmpty()) return;
            canvas.save();
            final int width = getWidth();
            final int boundsHeight = getHeight();
            if (mSide < 0) {
                // Mirror the capsule to the left edge.
                canvas.translate(width, 0);
                canvas.scale(-1, 1);
            }
            if (mCollapsed) {
                final float height = 64 * mDensity;
                final float top = (boundsHeight - height) / 2f;
                mPaint.setColor(0xCC20242A);
                canvas.drawRoundRect(width - 16 * mDensity, top,
                        width + 8 * mDensity, top + height,
                        8 * mDensity, 8 * mDensity, mPaint);
                mPaint.setColor(0xFFF0F2F2);
                final float cx = width - 8 * mDensity;
                canvas.drawRoundRect(cx - 1.5f * mDensity, top + 8 * mDensity,
                        cx + 1.5f * mDensity, top + 56 * mDensity,
                        1.5f * mDensity, 1.5f * mDensity, mPaint);
            }
            canvas.restore();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (!mCollapsed) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (mBlocked || !mBounds.contains((int) event.getRawX(),
                            (int) event.getRawY())) return false;
                    mDownX = event.getRawX();
                    mDownY = event.getRawY();
                    mGesturePull = mPull;
                    mGestureTap = mTap;
                    mGestureDrag = mDrag;
                    mGesturePosition = mPosition;
                    mDownCenterY = mBounds.exactCenterY();
                    mMovingHandle = false;
                    mDragged = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (mMovingHandle) {
                        if (mGesturePosition != null) {
                            mGesturePosition.move(mDownCenterY + event.getRawY() - mDownY);
                        }
                        return true;
                    }
                    if (mActiveDrag != null) {
                        mActiveDrag.move(event.getRawX(), event.getRawY());
                        return true;
                    }
                    if (!mDragged && Math.hypot(event.getRawX() - mDownX,
                            event.getRawY() - mDownY) > mSlop) {
                        mDragged = true;
                        if (Math.abs(event.getRawY() - mDownY)
                                > Math.abs(event.getRawX() - mDownX)) {
                            mMovingHandle = true;
                            if (mGesturePosition != null) {
                                mGesturePosition.move(mDownCenterY + event.getRawY() - mDownY);
                            }
                        } else if (-mSide * (event.getRawX() - mDownX) > mSlop) {
                            if (mGestureDrag != null && mGestureDrag.start(mDownX, mDownY)) {
                                mActiveDrag = mGestureDrag;
                                mActiveDrag.move(event.getRawX(), event.getRawY());
                            } else if (mGesturePull != null) {
                                final Runnable pull = mGesturePull;
                                mGesturePull = null;
                                pull.run();
                            }
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (mMovingHandle) {
                        if (mGesturePosition != null) {
                            mGesturePosition.move(mDownCenterY + event.getRawY() - mDownY);
                        }
                        cancelGesture();
                        return true;
                    }
                    if (mActiveDrag != null) {
                        final PullGesture drag = mActiveDrag;
                        mActiveDrag = null;
                        drag.move(event.getRawX(), event.getRawY());
                        cancelGesture();
                        drag.finish(false);
                        return true;
                    }
                    final Runnable action = !mDragged ? mGestureTap : null;
                    cancelGesture();
                    if (action != null) action.run();
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_CANCEL:
                    cancelGesture();
                    return true;
                default:
                    return true;
            }
        }
    }
}
