/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.aurora.prism.windowing

import android.os.Parcel
import android.os.Parcelable

data class PrismDropPayload(
    val mimeType: String,
    val text: String,
    val uriString: String,
    val sourceSlotId: String
) : Parcelable {
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(mimeType); dest.writeString(text)
        dest.writeString(uriString); dest.writeString(sourceSlotId)
    }
    companion object {
        @JvmField val CREATOR = object : Parcelable.Creator<PrismDropPayload> {
            override fun createFromParcel(s: Parcel) = PrismDropPayload(
                s.readString().orEmpty(), s.readString().orEmpty(),
                s.readString().orEmpty(), s.readString().orEmpty()
            )
            override fun newArray(size: Int) = arrayOfNulls<PrismDropPayload>(size)
        }
    }
}
