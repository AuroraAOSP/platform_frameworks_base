/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.aurora.prism.windowing

import android.graphics.Rect
import android.os.Parcel
import android.os.Parcelable

data class PrismTaskSlotInfo(
    val slotId: String,
    val role: Int,
    val taskId: Int,
    val packageName: String,
    val className: String,
    val label: String,
    val boundsPx: Rect,
    val zOrder: Int,
    val visible: Boolean,
    val cornerRadiusPx: Float,
    val alpha: Float,
    val isFocused: Boolean
) : Parcelable {
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(slotId); dest.writeInt(role); dest.writeInt(taskId)
        dest.writeString(packageName); dest.writeString(className); dest.writeString(label)
        dest.writeParcelable(boundsPx, flags); dest.writeInt(zOrder)
        dest.writeInt(if (visible) 1 else 0); dest.writeFloat(cornerRadiusPx)
        dest.writeFloat(alpha); dest.writeInt(if (isFocused) 1 else 0)
    }
    companion object {
        const val ROLE_MAIN = 0
        const val ROLE_SIDE = 1
        const val ROLE_FLOATING = 2
        const val ROLE_HOME = 3
        @JvmField val CREATOR = object : Parcelable.Creator<PrismTaskSlotInfo> {
            override fun createFromParcel(s: Parcel) = PrismTaskSlotInfo(
                s.readString().orEmpty(), s.readInt(), s.readInt(),
                s.readString().orEmpty(), s.readString().orEmpty(), s.readString().orEmpty(),
                s.readParcelable(Rect::class.java.classLoader, Rect::class.java) ?: Rect(),
                s.readInt(), s.readInt() != 0, s.readFloat(), s.readFloat(), s.readInt() != 0
            )
            override fun newArray(size: Int) = arrayOfNulls<PrismTaskSlotInfo>(size)
        }
    }
}
