// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import java.io.File

// What a group carries besides its logs: photos (any time, without a scan), one weighbridge ticket, and the
// geometry to draw a log's photo with its outline. Value types only; the storage and upload are GroupOutbox.kt.
// The Swift SDK's, mirrored (the front door specification).

/** What a group photo shows. The API's `GroupImageKind`; any other string is kept as it is. */
@JvmInline
public value class GroupPhotoKind(public val raw: String) {
    /** "Overview", "Weigh ticket", "Load face", ... (any other kind: its words, capitalised). */
    public val title: String
        get() {
            val words = raw.split('_').filter { it.isNotEmpty() }
            if (words.isEmpty()) return "Photo"
            return (listOf(words[0].replaceFirstChar { it.uppercaseChar() }) + words.drop(1)).joinToString(" ")
        }

    override fun toString(): String = raw

    public companion object {
        /** The whole group: the load, the stack. The default. */
        public val Overview: GroupPhotoKind = GroupPhotoKind("overview")

        /** The weighbridge ticket (beside the group's weight). */
        public val WeighTicket: GroupPhotoKind = GroupPhotoKind("weigh_ticket")
        public val Seal: GroupPhotoKind = GroupPhotoKind("seal")
        public val Label: GroupPhotoKind = GroupPhotoKind("label")
        public val Damage: GroupPhotoKind = GroupPhotoKind("damage")
        public val Other: GroupPhotoKind = GroupPhotoKind("other")

        /** Photos the scanner takes (photo count, AR frames); never shown among a group's photos. */
        public val Frame: GroupPhotoKind = GroupPhotoKind("frame")

        /** The kinds a worker picks from when adding a photo, most common first. */
        public val offered: List<GroupPhotoKind> = listOf(Overview, Seal, Label, Damage, WeighTicket, Other)
    }
}

/** Who added a photo or entered a weight, as the worker reads it. */
public enum class Contributor {
    /** This app on this phone (the same installation). */
    ThisPhone,

    /** Another phone (another installation of an app). */
    AnotherPhone,

    /** Someone in the office (the console). */
    Office,

    /** Your company's software, through the API. */
    YourSystem,

    /** Not recorded (older data). */
    Unknown,
}

/** Where a photo or a weight is: the same places as a group's logs. */
public sealed class UploadState {
    public abstract val title: String

    /** Saved on this phone; not sent yet (no signal, or the group is not on the server yet). */
    public object OnThisPhone : UploadState() {
        override val title: String = "On this phone"
    }

    /** Being sent now. */
    public object Uploading : UploadState() {
        override val title: String = "Uploading"
    }

    /** On the server. */
    public object Uploaded : UploadState() {
        override val title: String = "Uploaded"
    }

    /** The server refused it; it stays on this phone. [why] says why. */
    public data class NeedsAttention(val why: String) : UploadState() {
        override val title: String get() = why
    }
}

/** One photo of a group: taken on this phone (kept here until uploaded, then for 7 days), or added elsewhere (read from the server). */
public data class GroupPhoto(
    /** Stable on this phone: the photo's `client_id` for a photo taken here, else the server's image id. */
    val id: String,
    /** `img_…` once the server has it. */
    val serverId: String?,
    val kind: GroupPhotoKind,
    val caption: String?,
    /** Pixels of the original, upright. Decode a downsampled copy for a strip: there is no thumbnail rendition. */
    val width: Int?,
    val height: Int?,
    /** The JPEG on this phone, when it is here. */
    val file: File?,
    /** The server's link to the original, valid for 15 minutes after `refreshPhotos()`. */
    val downloadUrl: String?,
    val takenAtMillis: Long?,
    val addedBy: Contributor,
    val state: UploadState,
    /** This phone added it, so it may remove it ([LogGroup.removePhoto]). */
    val canRemove: Boolean,
)

/** The unit a weighbridge ticket is written in. [T] is the metric tonne; [ShortTon] is 2000 lb. */
public enum class WeightUnit(public val raw: String, public val symbol: String, public val kilograms: Double) {
    Kg("kg", "kg", 1.0),
    Lb("lb", "lb", 0.45359237),
    T("t", "t", 1000.0),
    ShortTon("short_ton", "short ton", 907.18474);

    public companion object {
        public fun of(raw: String?): WeightUnit? = entries.firstOrNull { it.raw == raw }
    }
}

/** What the worker types from a weighbridge ticket: gross and tare in one unit (net = gross − tare), the ticket number, and optionally its photo. */
public class WeightEntry(
    public val gross: Double,
    public val tare: Double,
    public val unit: WeightUnit,
    ticketRef: String? = null,
    public val weighedAtMillis: Long? = null,
    /** [GroupPhoto.id] of the ticket's photo (a [GroupPhotoKind.WeighTicket] photo added first); linked on the server once it uploaded. */
    public val ticketPhotoId: String? = null,
) {
    public val ticketRef: String? = ticketRef?.trim()?.ifEmpty { null }
    public val net: Double get() = gross - tare
}

/** Why [LogGroup.setWeight] refused an entry before saving anything. */
public sealed class WeightProblem(override val message: String) : Exception(message) {
    /** Gross or tare is negative, or not a number. */
    public object NotAWeight : WeightProblem("Type the gross and the tare as numbers.")

    /** The tare is more than the gross. */
    public object TareAboveGross : WeightProblem("The tare is more than the gross. Check the ticket.")
}

/** A group's weighbridge ticket as the phone shows it: the latest entry made on this phone until the server has it, else the server's. */
public data class GroupWeight(
    /** As written on the ticket, in [unit]. */
    val gross: Double?,
    val tare: Double?,
    val net: Double?,
    val unit: WeightUnit,
    val netKg: Double?,
    val ticketRef: String?,
    val weighedAtMillis: Long?,
    /** [GroupPhoto.id] of the ticket's photo, when there is one. */
    val ticketPhotoId: String?,
    val enteredBy: Contributor,
    val enteredAtMillis: Long?,
    val state: UploadState,
)

/** A point normalised to a photo (0 to 1, origin top left), or in a view's coordinates once mapped. */
public data class OutlinePoint(val x: Double, val y: Double)

/** A rectangle in the same space as [OutlinePoint]. */
public data class OutlineBox(val x: Double, val y: Double, val width: Double, val height: Double)

/**
 * The geometry to draw over a log's photo, normalised to that photo (0 to 1, origin top left): the server's outline
 * once the log is final, else the box the phone measured in; the two diameter lines; the tag's corners. Display only:
 * nothing is computed from it.
 */
public data class LogOutline(
    /** The log's outline (the server's segmentation), when known. */
    val outline: List<OutlinePoint>?,
    /** The box the phone measured the log in (its device estimate), when there is no outline. */
    val box: OutlineBox?,
    /** The two diameter segments, each two points. */
    val diameterLines: List<List<OutlinePoint>>,
    /** The QR tag's four corners, when the log was scaled by its tag. */
    val tagCorners: List<OutlinePoint>,
    /** The outline and lines are the server's (the log is final), not the phone's. */
    val isFromServer: Boolean,
) {
    /** The same geometry in the coordinates of a view showing the photo in [rect] (see [fittedRect]). */
    public fun mapped(rect: OutlineBox): LogOutline = LogOutline(
        outline = outline?.map { point(it, rect) },
        box = box?.let { val o = point(OutlinePoint(it.x, it.y), rect); OutlineBox(o.x, o.y, it.width * rect.width, it.height * rect.height) },
        diameterLines = diameterLines.map { l -> l.map { point(it, rect) } },
        tagCorners = tagCorners.map { point(it, rect) },
        isFromServer = isFromServer,
    )

    public companion object {
        /** Where a photo of [imageWidth] × [imageHeight] pixels is drawn when fitted inside a view (aspect fit, centred). */
        public fun fittedRect(imageWidth: Double, imageHeight: Double, viewWidth: Double, viewHeight: Double): OutlineBox {
            if (imageWidth <= 0 || imageHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) return OutlineBox(0.0, 0.0, 0.0, 0.0)
            val scale = minOf(viewWidth / imageWidth, viewHeight / imageHeight)
            val w = imageWidth * scale
            val h = imageHeight * scale
            return OutlineBox((viewWidth - w) / 2, (viewHeight - h) / 2, w, h)
        }

        /** A normalised point of the photo, in the coordinates of a view that shows the photo in [rect]. */
        public fun point(p: OutlinePoint, rect: OutlineBox): OutlinePoint = OutlinePoint(rect.x + p.x * rect.width, rect.y + p.y * rect.height)
    }
}
