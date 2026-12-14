/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.aurora.prism.windowing

import android.os.Parcel
import android.os.Parcelable

data class PrismNavState(
    val sourcePackage: String,
    val instruction: String,
    val distanceText: String,
    val etaText: String,
    val maneuverType: Int,
    val isActive: Boolean
) : Parcelable {
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(sourcePackage); dest.writeString(instruction)
        dest.writeString(distanceText); dest.writeString(etaText)
        dest.writeInt(maneuverType); dest.writeInt(if (isActive) 1 else 0)
    }
    companion object {
        const val MANEUVER_STRAIGHT = 0
        const val MANEUVER_LEFT = 1
        const val MANEUVER_RIGHT = 2
        const val MANEUVER_UTURN = 3
        const val MANEUVER_ARRIVE = 4
        val INACTIVE = PrismNavState("", "", "", "", MANEUVER_STRAIGHT, false)
        @JvmField val CREATOR = object : Parcelable.Creator<PrismNavState> {
            override fun createFromParcel(s: Parcel) = PrismNavState(
                s.readString().orEmpty(), s.readString().orEmpty(),
                s.readString().orEmpty(), s.readString().orEmpty(),
                s.readInt(), s.readInt() != 0
            )
            override fun newArray(size: Int) = arrayOfNulls<PrismNavState>(size)
        }
    }
}
