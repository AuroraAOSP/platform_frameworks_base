// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.aurora.lockscreen

import com.android.systemui.CoreStartable
import dagger.Binds
import dagger.Module
import dagger.multibindings.ClassKey
import dagger.multibindings.IntoMap

@Module
abstract class AuroraLockscreenModule {
    @Binds
    @IntoMap
    @ClassKey(AuroraLockscreenController::class)
    abstract fun bindAuroraLockscreenController(controller: AuroraLockscreenController): CoreStartable
}
