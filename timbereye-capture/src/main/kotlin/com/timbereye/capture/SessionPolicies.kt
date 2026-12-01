// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture

/**
 * Duplicate and outlier policies for a scan session (legacy `LidarScanPolicySession`). Time is
 * injected as seconds on any monotonic clock. Named for its origin (AR scale); the rules are
 * independent of ARKit and run on tag scans too.
 */
public class ARScanPolicy(public val tuning: Tuning = Tuning()) {
    public data class Tuning(
        /** A capture within this time AND distance of the previous accepted one asks for confirmation. */
        val rescanTimeWindowSeconds: Double = 2.0,
        val rescanDistanceMeters: Double = 0.10,
        /** Minimum time between outlier warnings. */
        val outlierWarningCooldownSeconds: Double = 5.0,
        /** Average diameter outside [5, 19] inches is an outlier. */
        val outlierMinAverageInches: Double = 5.0,
        val outlierMaxAverageInches: Double = 19.0,
        /** A box narrower or shorter than this fraction of the frame is an outlier. */
        val outlierMinRectFraction: Double = 0.06,
    )

    public var hasPendingOutlierWarning: Boolean = false
        private set
    public var outlierWarningMessage: String = ""
        private set
    private var lastOutlierWarningShownAt = 0.0
    private var lastAcceptedWorldPoint: Float3? = null
    private var lastAcceptedTimestamp = 0.0
    private val classBuckets = ArrayList<Int>()
    public val acceptedClassBuckets: List<Int> get() = classBuckets

    public fun acknowledgeOutlierWarning() {
        hasPendingOutlierWarning = false
        outlierWarningMessage = ""
    }

    /** `shouldRequestOutlierWarning`. [rect] is the measured log box in the frame. */
    public fun isOutlier(rect: NormalizedRect, quality: CaptureQuality?): Boolean {
        if (quality == null) return false
        if (quality.isSevereUnderMeasure) return true
        val average = quality.averageDiameterInches
        if (!(average >= tuning.outlierMinAverageInches && average <= tuning.outlierMaxAverageInches)) return true
        if (rect.width < tuning.outlierMinRectFraction || rect.height < tuning.outlierMinRectFraction) return true
        return false
    }

    /**
     * `maybeShowOutlierWarning`: true when a warning is raised now (and the capture dropped).
     * Legacy quirk (D10): an outlier inside the cooldown is NOT blocked; it proceeds.
     */
    public fun raiseOutlierWarning(now: Double): Boolean {
        if (hasPendingOutlierWarning) return false
        if (now - lastOutlierWarningShownAt < tuning.outlierWarningCooldownSeconds) return false
        hasPendingOutlierWarning = true
        outlierWarningMessage = OUTLIER_WARNING_MESSAGE
        lastOutlierWarningShownAt = now
        return true
    }

    /** `shouldRequestDuplicateConfirmation`. */
    public fun isPossibleDuplicate(worldPoint: Float3?, now: Double): Boolean {
        val elapsed = now - lastAcceptedTimestamp
        if (!(elapsed <= tuning.rescanTimeWindowSeconds)) return false
        val last = lastAcceptedWorldPoint
        if (worldPoint == null || last == null) return false
        return worldPoint.distanceTo(last).toDouble() <= tuning.rescanDistanceMeters
    }

    /**
     * `recordAccepted`. A confirmed duplicate is recorded with a null point and class, as the app
     * does, which also disarms the duplicate check for the next capture (D11).
     */
    public fun recordAccepted(worldPoint: Float3?, now: Double, classBucketInches: Int?) {
        lastAcceptedWorldPoint = worldPoint
        lastAcceptedTimestamp = now
        if (classBucketInches != null) classBuckets.add(classBucketInches)
    }

    /** `dominantClassBucket`: the most frequent class; ties go to the class seen first. */
    public fun dominantClassBucket(): Int? {
        if (classBuckets.isEmpty()) return null
        val counts = HashMap<Int, Int>()
        for (c in classBuckets) counts[c] = (counts[c] ?: 0) + 1
        val maxCount = counts.values.max()
        for (seen in classBuckets) if (counts[seen] == maxCount) return seen
        return null
    }

    public companion object {
        public const val OUTLIER_WARNING_MESSAGE: String = "Hey, you may be scanning a log that doesn't belong in this group."
    }
}

/** State of the class readout in the targeting overlay. */
public enum class DetectedClassState(public val raw: String) {
    NEUTRAL("neutral"), IN_FAMILY("in_family"), ADJACENT("adjacent"), OUTLIER("outlier"),
}

/**
 * Debounces the preview class readout: a new class must be seen [stabilizationFrameCount] times
 * in a row before it replaces the shown one.
 */
public class PreviewClassPresenter(public val stabilizationFrameCount: Int = 3) {
    private var stable: Int? = null
    private var pending: Int? = null
    private var pendingHits = 0

    public fun reset() {
        stable = null
        pending = null
        pendingHits = 0
    }

    public data class Presentation(val label: String, val hint: String, val state: DetectedClassState)

    public fun classify(rawClassBucket: Int, dominantClass: Int?): Presentation {
        val committed = commit(rawClassBucket)
        val label = DiameterClass.label(committed)
        if (dominantClass == null) return Presentation(label, "Looks like $label.", DetectedClassState.NEUTRAL)
        if (committed == dominantClass) {
            return Presentation(label, "Locked on $label (matches this load).", DetectedClassState.IN_FAMILY)
        }
        if (DiameterClass.allowed(dominantClass).contains(committed)) {
            return Presentation(label, "Looks like $label (near ${DiameterClass.label(dominantClass)}).", DetectedClassState.ADJACENT)
        }
        return Presentation(label, "Looks like $label, off from ${DiameterClass.label(dominantClass)} load.", DetectedClassState.OUTLIER)
    }

    private fun commit(raw: Int): Int {
        val current = stable
        if (current != null && current == raw) {
            pending = null
            pendingHits = 0
            return current
        }
        if (current == null) {
            stable = raw
            pending = null
            pendingHits = 0
            return raw
        }
        if (pending == raw) {
            pendingHits += 1
        } else {
            pending = raw
            pendingHits = 1
        }
        if (pendingHits >= stabilizationFrameCount) {
            stable = raw
            pending = null
            pendingHits = 0
            return raw
        }
        return current
    }
}

/** Session-level QR-scale rule: a tag payload measures at most one log per session. */
public class QRScaleSession {
    private val used = ArrayList<String>()
    public val usedPayloads: List<String> get() = used

    public fun isUnused(payload: String): Boolean = !used.contains(payload)

    /** Records an accepted measurement. Returns false (and records nothing) for a reused tag. */
    public fun accept(payload: String): Boolean {
        if (!isUnused(payload)) return false
        used.add(payload)
        return true
    }
}
