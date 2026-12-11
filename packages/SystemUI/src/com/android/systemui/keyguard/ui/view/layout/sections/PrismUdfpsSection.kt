// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.keyguard.ui.view.layout.sections

import android.content.Context
import android.util.Log
import android.view.ViewGroup
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import com.android.systemui.biometrics.UdfpsController
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.keyguard.ui.viewmodel.DeviceEntryIconViewModel
import com.android.systemui.prism.PrismSystemTheme
import com.android.systemui.prism.PrismUdfpsOverlay
import com.android.systemui.res.R
import com.android.systemui.shade.ShadeDisplayAware
import dagger.Lazy
import javax.inject.Inject

/**
 * Layers a staged Prism UDFPS affordance over the legacy lockscreen's device-entry icon.
 *
 * The A17 Scene build draws its lock icon from Compose (`LockIconElementProvider`), so both hosts
 * share [PrismUdfpsOverlay]; this section only covers the blueprint layout, which is used when
 * Scene runs in legacy mode.
 */
class PrismUdfpsSection
@Inject
constructor(
    @ShadeDisplayAware private val context: Context,
    private val deviceEntryIconViewModel: Lazy<DeviceEntryIconViewModel>,
    private val udfpsController: Lazy<UdfpsController>,
) : KeyguardSection() {

    private val deviceEntryIconViewId = R.id.device_entry_icon_view
    private var host: ViewGroup? = null

    /** The overlay only needs an existing container; nothing is added to the root layout. */
    override fun addViews(constraintLayout: ConstraintLayout) {}

    override fun bindData(constraintLayout: ConstraintLayout) {
        val container =
            constraintLayout.findViewById<ViewGroup>(deviceEntryIconViewId) ?: return
        host = container
        val supported = deviceEntryIconViewModel.get().isUdfpsSupported.value
        val attached = PrismUdfpsOverlay.attach(context, container, udfpsController.get(), supported)
        if (attached == null) {
            Log.d(
                TAG,
                "bindData udfps=$supported staged=${PrismSystemTheme.udfps() != null}",
            )
        }
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {}

    override fun removeViews(constraintLayout: ConstraintLayout) {
        host?.let { PrismUdfpsOverlay.detach(it, udfpsController.get()) }
        host = null
    }

    companion object {
        private const val TAG = "PrismUdfps"
    }
}
