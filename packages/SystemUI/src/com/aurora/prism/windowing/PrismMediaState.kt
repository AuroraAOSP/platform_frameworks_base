/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.aurora.prism.windowing

import android.os.Parcel
import android.os.Parcelable

data class PrismMediaState(
    val title: String,
    val artist: String,
    val packageName: String,
    val isPlaying: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val hasActiveSession: Boolean
) : Parcelable {
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(title); dest.writeString(artist); dest.writeString(packageName)
        dest.writeInt(if (isPlaying) 1 else 0); dest.writeLong(positionMs)
        dest.writeLong(durationMs); dest.writeInt(if (hasActiveSession) 1 else 0)
    }
    companion object {
        val EMPTY = PrismMediaState("", "", "", false, 0L, 0L, false)
        @JvmField val CREATOR = object : Parcelable.Creator<PrismMediaState> {
            override fun createFromParcel(s: Parcel) = PrismMediaState(
                s.readString().orEmpty(), s.readString().orEmpty(), s.readString().orEmpty(),
                s.readInt() != 0, s.readLong(), s.readLong(), s.readInt() != 0
            )
            override fun newArray(size: Int) = arrayOfNulls<PrismMediaState>(size)
        }
    }
}
