// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.capture.NormalizedRect
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

// What a touch on the count step's photo means (the iPhone's, the same rules and numbers). The
// step has two states, so a touch can only mean one thing:
//
// - counting (the default): the box is a plain outline and takes no touches. A tap adds or removes a dot; a one-finger
//   drag pans the zoomed photo; two fingers zoom; a double tap zooms in on that point or back to fit.
// - adjusting the area (entered with "Adjust area", and at the start when no bundle was found): the box shows handles
//   at its corners and edge midpoints, and only a drag that starts on a handle moves it. Any other drag pans, two
//   fingers zoom, and taps change nothing.
//
// Everything is in screen units (what the finger covers: density-independent pixels on Android, points on the iPhone),
// never photo pixels, so the same touch means the same thing at any zoom. Pure values: the view asks, this answers, and
// the tests pin each case.

/** A point on screen, in density-independent pixels of the photo's view. */
public data class ScreenPoint(val x: Double, val y: Double)

/** A rectangle on screen (`x`, `y` the top left), in density-independent pixels. */
public data class ScreenRect(val x: Double, val y: Double, val width: Double, val height: Double) {
    val minX: Double get() = x
    val minY: Double get() = y
    val maxX: Double get() = x + width
    val maxY: Double get() = y + height
    val midX: Double get() = x + width / 2
    val midY: Double get() = y + height / 2

    /** As `CGRect.contains`: minimum edges in, maximum edges out. */
    public fun contains(p: ScreenPoint): Boolean = p.x >= minX && p.x < maxX && p.y >= minY && p.y < maxY
}

/** The count step's state. */
public enum class CountTouchMode { Counting, AdjustingArea }

/** A handle of the box: four corners and four edge midpoints. */
public enum class CountAreaHandle {
    TopLeft, Top, TopRight, Right, BottomRight, Bottom, BottomLeft, Left;

    /** Where the handle sits on a rectangle (screen units). */
    public fun point(r: ScreenRect): ScreenPoint = when (this) {
        TopLeft -> ScreenPoint(r.minX, r.minY)
        Top -> ScreenPoint(r.midX, r.minY)
        TopRight -> ScreenPoint(r.maxX, r.minY)
        Right -> ScreenPoint(r.maxX, r.midY)
        BottomRight -> ScreenPoint(r.maxX, r.maxY)
        Bottom -> ScreenPoint(r.midX, r.maxY)
        BottomLeft -> ScreenPoint(r.minX, r.maxY)
        Left -> ScreenPoint(r.minX, r.midY)
    }

    public val isCorner: Boolean get() = this == TopLeft || this == TopRight || this == BottomRight || this == BottomLeft

    /**
     * The box with this handle moved by (dx, dy) in the photo's 0…1 space, kept inside the photo and at least [minSide]
     * wide and high. Corners move two edges, midpoints one.
     */
    public fun moved(s: NormalizedRect, dx: Double, dy: Double, minSide: Double = 0.05): NormalizedRect {
        var x0 = s.x
        var y0 = s.y
        var x1 = s.x + s.width
        var y1 = s.y + s.height
        if (this == TopLeft || this == Left || this == BottomLeft) x0 = min(max(0.0, x0 + dx), x1 - minSide)
        if (this == TopRight || this == Right || this == BottomRight) x1 = max(min(1.0, x1 + dx), x0 + minSide)
        if (this == TopLeft || this == Top || this == TopRight) y0 = min(max(0.0, y0 + dy), y1 - minSide)
        if (this == BottomLeft || this == Bottom || this == BottomRight) y1 = max(min(1.0, y1 + dy), y0 + minSide)
        return NormalizedRect(x0, y0, x1 - x0, y1 - y0)
    }
}

/**
 * A marker on the photo a tap can hit: a proposed board end (counted, or faint: outside the box or removed) or a dot the
 * operator added. [screen] is where it is drawn now.
 */
public data class CountMarker(val ref: Ref, val screen: ScreenPoint, val counted: Boolean) {
    public sealed class Ref {
        public data class Candidate(val index: Int) : Ref()
        public data class Added(val index: Int) : Ref()
        public data class Tapped(val index: Int) : Ref()
    }
}

/** What a touch does. */
public sealed class CountTouchAction {
    /** Add a dot at this screen point (a board end nothing marks yet). */
    public data class Add(val at: ScreenPoint) : CountTouchAction()

    /** Remove this counted dot. */
    public data class Remove(val ref: CountMarker.Ref) : CountTouchAction()

    /** Count this faint mark again (a proposed board end outside the box, or one removed). */
    public data class Restore(val ref: CountMarker.Ref) : CountTouchAction()

    /** Move the zoomed photo. */
    public object Pan : CountTouchAction()

    /** Zoom (two fingers). */
    public object Zoom : CountTouchAction()

    /** Zoom in on this point, or back to fit when zoomed (double tap). */
    public data class ToggleZoom(val at: ScreenPoint) : CountTouchAction()

    /** Move one handle of the box. */
    public data class MoveHandle(val handle: CountAreaHandle) : CountTouchAction()

    /** Nothing. */
    public object None : CountTouchAction()
}

/** The arbiter: one touch (its fingers, where it started, how far it moved, how many taps) → one action. */
public object CountTouches {
    /** A touch that moves more than this is a drag, not a tap (the iPhone's 10-point tap allowance). */
    public const val TAP_SLOP: Double = 10.0

    /** How close a tap must be to a dot to hit it: generous, a fingertip, whatever the zoom. */
    public const val DOT_HIT_RADIUS: Double = 22.0

    /** How close a drag must start to a handle to take it: a 44-unit target and some. */
    public const val HANDLE_HIT_RADIUS: Double = 30.0

    /**
     * @param fingers the most fingers down during the touch.
     * @param start where the touch began (screen units).
     * @param movement how far it moved from there.
     * @param taps 2 for a double tap, else 1.
     * @param photo the photo's rectangle on screen now (a tap outside it does nothing).
     * @param markers the dots and faint marks as drawn now.
     * @param area the box on screen now (its handles are used only while adjusting).
     */
    public fun action(
        mode: CountTouchMode, fingers: Int, start: ScreenPoint, movement: Double, taps: Int = 1, photo: ScreenRect,
        markers: List<CountMarker>, area: ScreenRect?,
    ): CountTouchAction {
        if (fingers >= 2) return CountTouchAction.Zoom
        val isTap = movement <= TAP_SLOP
        if (isTap) {
            if (taps >= 2) return if (photo.contains(start)) CountTouchAction.ToggleZoom(start) else CountTouchAction.None
            // Adjusting: taps never change the count (the hint says so).
            if (mode != CountTouchMode.Counting || !photo.contains(start)) return CountTouchAction.None
            val near = markers.map { it to hypot(it.screen.x - start.x, it.screen.y - start.y) }
                .filter { it.second <= DOT_HIT_RADIUS }
                // The nearest counted dot wins over a faint mark at the same distance: removing is what a tap on a dot means.
                .minWithOrNull(compareBy<Pair<CountMarker, Double>> { it.second }.thenBy { if (it.first.counted) 0 else 1 })
            if (near != null) return if (near.first.counted) CountTouchAction.Remove(near.first.ref) else CountTouchAction.Restore(near.first.ref)
            return CountTouchAction.Add(start)
        }
        // A drag. Only while adjusting, and only from a handle, does it move the box; anything else pans.
        if (mode == CountTouchMode.AdjustingArea && area != null) handle(start, area)?.let { return CountTouchAction.MoveHandle(it) }
        return CountTouchAction.Pan
    }

    /** The handle under a point (the nearest within reach), or null. */
    public fun handle(p: ScreenPoint, area: ScreenRect): CountAreaHandle? =
        CountAreaHandle.values().map { h -> h to h.point(area).let { q -> hypot(q.x - p.x, q.y - p.y) } }
            .filter { it.second <= HANDLE_HIT_RADIUS }
            .minByOrNull { it.second }?.first
}
