/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.wallpapers

import com.android.systemui.Flags
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.deviceentry.domain.interactor.DeviceEntryInteractor
import com.android.systemui.keyguard.domain.interactor.BiometricUnlockInteractor
import com.android.systemui.keyguard.domain.interactor.KeyguardTransitionInteractor
import com.android.systemui.keyguard.shared.model.BiometricUnlockMode
import com.android.systemui.keyguard.shared.model.Edge
import com.android.systemui.keyguard.shared.model.KeyguardState.GONE
import com.android.systemui.power.domain.interactor.PowerInteractor
import com.android.systemui.scene.shared.flag.SceneContainerFlag
import com.android.systemui.scene.shared.model.Scenes
import java.util.function.Consumer
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch

/** Selects the Alive 3-state pose (AOD / LOCKSCREEN / HOME) from system state. */
@SysUISingleton
class AuroraAliveScene
@Inject
constructor(
    @param:Background private val scope: CoroutineScope,
    deviceEntry: DeviceEntryInteractor,
    transitions: KeyguardTransitionInteractor,
    power: PowerInteractor,
    biometricUnlock: BiometricUnlockInteractor,
) {
    enum class Mode(val wireValue: Int) {
        AOD(0),
        LOCKSCREEN(1),
        HOME(2),
    }

    private data class SceneInputs(val asleep: Boolean? = null, val home: Boolean? = null)

    private val asleepEvents =
        (if (Flags.wakefulnessEventsSharedFlow()) {
                power.detailedWakefulnessEvents
            } else {
                power.detailedWakefulness
            })
            .map { it.isAsleep() }
            .distinctUntilChanged()

    private val homeEvents =
        combine(
            if (SceneContainerFlag.isEnabled) {
                deviceEntry.isDeviceEntered
            } else {
                transitions.isCurrentlyIn(scene = Scenes.Gone, stateWithoutSceneContainer = GONE)
            },
            transitions.isInTransition(
                edge = Edge.create(to = Scenes.Gone),
                edgeWithoutSceneContainer = Edge.create(to = GONE),
            ),
            biometricUnlock.unlockState,
        ) { entered, goingToHome, _ -> entered || goingToHome }

    // Fold wakefulness edges individually; combine can coalesce a quick sleep and wake.
    private val modes =
        merge(asleepEvents.map { SceneInputs(asleep = it) }, homeEvents.map { SceneInputs(home = it) })
            .scan(SceneInputs()) { previous, next ->
                SceneInputs(next.asleep ?: previous.asleep, next.home ?: previous.home)
            }
            .map { (asleep, home) ->
                if (asleep == null || home == null) return@map null
                // Read the controller's latest decisions synchronously even if a sibling flow
                // (e.g. deviceEntry.isDeviceEntered flipping false when going to sleep from home)
                // is collected before power/biometric events arrive. Without checking
                // detailedWakefulness synchronously here, pressing Power on home briefly emits
                // Mode.LOCKSCREEN before Mode.AOD, cutting off the full Home -> AOD animation.
                val effectiveAsleep = asleep || power.detailedWakefulness.value.isAsleep()
                val wakeAndDismiss =
                    BiometricUnlockMode.isWakeAndDismiss(biometricUnlock.unlockState.value.mode)
                when {
                    effectiveAsleep -> Mode.AOD
                    home || wakeAndDismiss -> Mode.HOME
                    else -> Mode.LOCKSCREEN
                }
            }
            .filterNotNull()
            .distinctUntilChanged()
            .shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

    fun observe(onMode: Consumer<Mode>): Runnable {
        val job = scope.launch { modes.collect { onMode.accept(it) } }
        return Runnable { job.cancel() }
    }
}
