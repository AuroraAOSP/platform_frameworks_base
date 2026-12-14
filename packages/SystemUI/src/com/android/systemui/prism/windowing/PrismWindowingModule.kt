/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.android.systemui.prism.windowing

import com.android.systemui.CoreStartable
import dagger.Binds
import dagger.Module
import dagger.multibindings.ClassKey
import dagger.multibindings.IntoMap

@Module
abstract class PrismWindowingModule {
    @Binds
    @IntoMap
    @ClassKey(PrismWindowingController::class)
    abstract fun bindPrismWindowingController(controller: PrismWindowingController): CoreStartable
}
