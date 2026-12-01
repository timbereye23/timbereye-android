// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.CountMarker.Ref.Added
import com.timbereye.CountMarker.Ref.Candidate
import com.timbereye.capture.NormalizedRect
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The count step's touches, one case per thing the founder hit on his phone ("you may be wanting to place a dot or
 * remove a dot, and you wind up moving the area container…"): in counting no touch ever moves the box; only a handle
 * moves it, and only while adjusting. The same cases, names and numbers as the iPhone's `CountTouchesTests`.
 */
class CountTouchesTest {
    /** A 390 × 290 photo on screen; the box from (60, 40) to (330, 250); dots in a row inside it, one faint mark outside. */
    private val photo = ScreenRect(0.0, 0.0, 390.0, 290.0)
    private val area = ScreenRect(60.0, 40.0, 270.0, 210.0)
    private val markers = listOf(
        CountMarker(Candidate(0), ScreenPoint(100.0, 120.0), true),
        CountMarker(Candidate(1), ScreenPoint(160.0, 120.0), true),
        CountMarker(Candidate(2), ScreenPoint(220.0, 120.0), true),
        CountMarker(Candidate(3), ScreenPoint(365.0, 120.0), false),
        CountMarker(Added(0), ScreenPoint(280.0, 200.0), true),
    )

    private fun p(x: Double, y: Double) = ScreenPoint(x, y)

    private fun act(mode: CountTouchMode, at: ScreenPoint, moved: Double = 0.0, fingers: Int = 1, taps: Int = 1) =
        CountTouches.action(mode, fingers, at, moved, taps, photo, markers, area)

    private val counting = CountTouchMode.Counting
    private val adjusting = CountTouchMode.AdjustingArea

    @Test
    fun tapNearADotWithTheBoxAroundItRemovesItAndNeverMovesTheBox() {
        assertEquals(CountTouchAction.Remove(Candidate(0)), act(counting, p(108.0, 128.0)))
        // Right on the box's corner, where a handle used to be: still the dot nearby, never the box.
        val onCorner = CountTouches.action(counting, 1, p(62.0, 42.0), 0.0, 1, photo, listOf(CountMarker(Candidate(9), p(70.0, 50.0), true)), area)
        assertEquals(CountTouchAction.Remove(Candidate(9)), onCorner)
        assertEquals(CountTouchAction.Pan, act(counting, p(60.0, 40.0), moved = 30.0), "a drag from the corner pans; the box takes no touches while counting")
    }

    @Test
    fun tapOnAnEmptyBoardInsideTheBoxAddsADot() {
        assertEquals(CountTouchAction.Add(p(190.0, 180.0)), act(counting, p(190.0, 180.0)))
    }

    @Test
    fun dragAfterZoomingPansAndLeavesTheBoxAlone() {
        for (start in listOf(p(190.0, 180.0), p(100.0, 120.0), p(area.x, area.y), p(area.midX, area.minY))) {
            assertEquals(CountTouchAction.Pan, act(counting, start, moved = 60.0), "$start")
        }
    }

    @Test
    fun tapNearThePhotoEdgeToScrollNeverMovesTheBox() {
        // A tap at the edge adds a dot (the operator's call) or does nothing outside the photo; it is never a box move.
        assertEquals(CountTouchAction.Add(p(5.0, 145.0)), act(counting, p(5.0, 145.0)))
        assertEquals(CountTouchAction.None, act(counting, p(395.0, 145.0)), "outside the photo")
        assertEquals(CountTouchAction.Pan, act(counting, p(5.0, 145.0), moved = 40.0), "a swipe from the edge scrolls")
    }

    @Test
    fun touchInsideTheBoxWhileAdjustingAwayFromTheHandlesPans() {
        assertEquals(CountTouchAction.Pan, act(adjusting, p(190.0, 150.0), moved = 50.0), "no drag-inside-to-move")
        assertEquals(CountTouchAction.None, act(adjusting, p(190.0, 150.0)), "taps never change the count while adjusting")
        assertEquals(CountTouchAction.None, act(adjusting, p(100.0, 120.0)), "not even on a dot")
    }

    @Test
    fun draggingAHandleWhileAdjustingResizesTheBox() {
        assertEquals(CountTouchAction.MoveHandle(CountAreaHandle.TopLeft), act(adjusting, p(64.0, 44.0), moved = 40.0))
        assertEquals(CountTouchAction.MoveHandle(CountAreaHandle.Right), act(adjusting, p(330.0, 160.0), moved = 40.0))
        assertEquals(CountTouchAction.MoveHandle(CountAreaHandle.BottomRight), act(adjusting, p(352.0, 268.0), moved = 40.0), "within the 44-unit target")
        val r = CountAreaHandle.TopLeft.moved(NormalizedRect(0.2, 0.2, 0.6, 0.6), -0.1, 0.05)
        assertTrue(abs(r.x - 0.1) < 1e-12)
        assertTrue(abs(r.y - 0.25) < 1e-12)
        assertTrue(abs(r.x + r.width - 0.8) < 1e-12, "the opposite edge stays")
        val edge = CountAreaHandle.Bottom.moved(NormalizedRect(0.2, 0.2, 0.6, 0.6), 0.3, 0.5)
        assertTrue(abs(edge.x - 0.2) < 1e-12, "an edge handle moves one edge only")
        assertTrue(abs(edge.y + edge.height - 1) < 1e-12, "kept inside the photo")
        val tiny = CountAreaHandle.Right.moved(NormalizedRect(0.2, 0.2, 0.6, 0.6), -0.9, 0.0)
        assertTrue(abs(tiny.width - 0.05) < 1e-12, "never smaller than 5 %")
    }

    @Test
    fun aSmallJitterUnderTheTapThresholdIsStillATap() {
        assertEquals(CountTouchAction.Remove(Candidate(1)), act(counting, p(160.0, 121.0), moved = 9.0))
        assertEquals(CountTouchAction.Remove(Candidate(1)), act(counting, p(160.0, 121.0), moved = 10.0))
        assertEquals(CountTouchAction.Pan, act(counting, p(160.0, 121.0), moved = 11.0), "past the threshold it is a drag")
    }

    @Test
    fun twoFingersZoomAndADoubleTapTogglesZoomInEveryState() {
        assertEquals(CountTouchAction.Zoom, act(counting, p(100.0, 120.0), fingers = 2))
        assertEquals(CountTouchAction.Zoom, act(adjusting, p(64.0, 44.0), moved = 30.0, fingers = 2), "two fingers on a handle still zoom")
        assertEquals(CountTouchAction.ToggleZoom(p(100.0, 120.0)), act(counting, p(100.0, 120.0), taps = 2))
        assertEquals(CountTouchAction.ToggleZoom(p(190.0, 150.0)), act(adjusting, p(190.0, 150.0), taps = 2))
    }

    @Test
    fun aFaintMarkIsCountedAgainAndAnAddedDotRemoved() {
        assertEquals(CountTouchAction.Restore(Candidate(3)), act(counting, p(360.0, 125.0)))
        assertEquals(CountTouchAction.Remove(Added(0)), act(counting, p(282.0, 198.0)))
        // Equally near a counted dot and a faint mark: the counted dot is removed.
        val tie = CountTouches.action(
            counting, 1, p(50.0, 50.0), 0.0, 1, photo,
            listOf(CountMarker(Candidate(5), p(40.0, 50.0), false), CountMarker(Candidate(6), p(60.0, 50.0), true)), area,
        )
        assertEquals(CountTouchAction.Remove(Candidate(6)), tie)
    }

    @Test
    fun theHitRadiusIsInScreenUnitsWhateverTheZoom() {
        // Zoomed 4×, dots are 4× further apart on screen but a fingertip is the same size: 23 units away misses.
        val zoomed = listOf(CountMarker(Candidate(0), p(100.0, 100.0), true))
        assertEquals(CountTouchAction.Remove(Candidate(0)), CountTouches.action(counting, 1, p(122.0, 100.0), 0.0, 1, photo, zoomed, area))
        assertEquals(CountTouchAction.Add(p(123.0, 100.0)), CountTouches.action(counting, 1, p(123.0, 100.0), 0.0, 1, photo, zoomed, area))
    }
}
