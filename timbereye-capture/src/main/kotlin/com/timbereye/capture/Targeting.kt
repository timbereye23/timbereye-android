// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture

import kotlin.math.sqrt

public enum class TargetingStatus(public val raw: String) {
    WARMING_UP("warming_up"), SEARCHING("searching"), ADJUSTING("adjusting"), SETTLING("settling"), ALIGNED("aligned"),
}

/** What the targeting overlay shows. Hints are the app's English text. */
public data class TargetingViewState(
    val status: TargetingStatus = TargetingStatus.WARMING_UP,
    val hint: String = "Move camera until one log is in the center target.",
    val score: Double = 0.0,
    val lockProgress: Double = 0.0,
    val endpointConfidenceLeft: Double = 0.0,
    val endpointConfidenceRight: Double = 0.0,
    val likelyOvershoot: Boolean = false,
    val hitQualityScore: Double = 0.0,
    val targetRect: NormalizedRect? = null,
    val detectedClassLabel: String = "...",
    val detectedClassHint: String = "Center one log to classify.",
    val detectedClassState: DetectedClassState = DetectedClassState.NEUTRAL,
)

/**
 * The targeting assist state machine (legacy `LidarTargetingSession`). Pure: the clock and the
 * camera position are inputs. The assessment is an input too; computing it needs AR raycasts,
 * which are not part of this release. A tag-only host can feed `null` assessments or skip this
 * type; it is ported because the golden suite pins it and the Android AR path will need it.
 */
public class TargetingSession(
    public val tuning: Tuning = Tuning(),
    public val presenter: PreviewClassPresenter = PreviewClassPresenter(),
) {
    public data class Tuning(
        /** Minimum time between targeting passes. */
        val intervalSeconds: Double = 0.08,
        /** Lock progress from which a settling target may start a scan. */
        val minimumSettlingLockProgress: Double = 0.58,
    )

    public enum class Event { TARGET_ACQUIRED, ALIGNED }

    public var viewState: TargetingViewState = TargetingViewState()
        private set
    public var targetAcquiredAt: Double? = null
        private set
    public var alignedAt: Double? = null
        private set
    private var processing = false
    private var lastRunAt = 0.0
    private var lastRect: NormalizedRect? = null
    private var lastCameraPosition: Float3? = null

    /** `resetTargetingOverlay` (tracking not normal): resets the presenter and the view state. */
    public fun reset() {
        presenter.reset()
        viewState = viewState.copy(
            status = TargetingStatus.WARMING_UP,
            hint = "Camera warming up. Move slowly and hold steady.",
            score = 0.0, lockProgress = 0.0, endpointConfidenceLeft = 0.0, endpointConfidenceRight = 0.0,
            likelyOvershoot = false, hitQualityScore = 0.0, targetRect = null,
            detectedClassLabel = "...", detectedClassHint = "Center one log to classify.",
            detectedClassState = DetectedClassState.NEUTRAL,
        )
        lastRect = null
        targetAcquiredAt = null
        alignedAt = null
    }

    /** Throttles passes to one per interval and one at a time. */
    public fun shouldRun(now: Double): Boolean {
        if (processing) return false
        if (now - lastRunAt < tuning.intervalSeconds) return false
        lastRunAt = now
        processing = true
        return true
    }

    public fun finishRun() {
        processing = false
    }

    /**
     * One targeting pass. [detection] is the centre log in the frame (detector space), [assessment]
     * the preview assessment for it, [dominantClass] the session's dominant class.
     */
    public fun update(
        detection: NormalizedRect?,
        assessment: PreviewAssessment?,
        cameraPosition: Float3,
        now: Double,
        dominantClass: Int?,
    ): List<Event> {
        val events = ArrayList<Event>()
        val rect = detection
        if (rect == null) {
            viewState = viewState.copy(
                status = TargetingStatus.SEARCHING,
                hint = "No center log detected. Aim at one sawlog in the reticle.",
                score = 0.0,
                lockProgress = maxOf(0.0, viewState.lockProgress - 0.28),
                endpointConfidenceLeft = maxOf(0.0, viewState.endpointConfidenceLeft * 0.85),
                endpointConfidenceRight = maxOf(0.0, viewState.endpointConfidenceRight * 0.85),
                likelyOvershoot = false, hitQualityScore = 0.0, targetRect = null,
                detectedClassLabel = "...", detectedClassHint = "Center one log to classify.",
                detectedClassState = DetectedClassState.NEUTRAL,
            )
            lastRect = null
            targetAcquiredAt = null
            alignedAt = null
            presenter.reset()
            motionScore(cameraPosition)
            return events
        }
        if (targetAcquiredAt == null) {
            targetAcquiredAt = now
            events.add(Event.TARGET_ACQUIRED)
        }
        viewState = viewState.copy(targetRect = rect)

        val target = NormalizedPoint(0.5, 0.5)
        val dx = rect.midX - target.x
        val dy = rect.midY - target.y
        val centerDistance = sqrt((dx * dx) + (dy * dy))
        val centerInside = rect.insetBy(-0.03, -0.03).contains(target)
        val centerScore = maxOf(0.0, minOf(1.0, 1.0 - (centerDistance / 0.22)))
        val sizeScore = maxOf(0.0, minOf(1.0, (maxOf(rect.width, rect.height) - 0.08) / 0.16))
        val cvScore = (centerScore * 0.85) + (sizeScore * 0.15)
        val motion = motionScore(cameraPosition)
        val jitter = jitterScore(rect)

        if (centerInside && sizeScore >= 0.2) {
            val bucket = assessment?.detectedClassBucket
            if (bucket != null) {
                val p = presenter.classify(bucket, dominantClass)
                viewState = viewState.copy(detectedClassLabel = p.label, detectedClassHint = p.hint, detectedClassState = p.state)
            } else {
                viewState = viewState.copy(
                    detectedClassLabel = "...", detectedClassHint = "Classifying...",
                    detectedClassState = DetectedClassState.NEUTRAL,
                )
                presenter.reset()
            }
            val hitQuality = assessment?.hitQualityScore ?: 0.0
            viewState = viewState.copy(
                hitQualityScore = hitQuality,
                endpointConfidenceLeft = assessment?.endpointLeftConfidence ?: 0.0,
                endpointConfidenceRight = assessment?.endpointRightConfidence ?: 0.0,
                likelyOvershoot = assessment?.likelyOvershoot ?: false,
            )

            val stability = (cvScore * 0.30) + (motion * 0.22) + (jitter * 0.18) + (hitQuality * 0.30)
            viewState = viewState.copy(score = stability)

            val hasQuality = assessment != null
            val hasUsable = assessment?.estimatedShortDiameterCentimeters != null
            val isStable = stability >= 0.50 && hitQuality >= 0.45
            val isSoftStable = stability >= 0.44 && hitQuality >= 0.36 && centerScore >= 0.65 && sizeScore >= 0.25
            val reject = !hasQuality || (!isStable && !isSoftStable && !hasUsable) ||
                (viewState.likelyOvershoot && hitQuality < 0.32 && !hasUsable)

            if (reject) {
                viewState = viewState.copy(status = TargetingStatus.ADJUSTING)
                if (!hasQuality) {
                    viewState = viewState.copy(
                        lockProgress = maxOf(0.0, viewState.lockProgress - 0.18),
                        hint = "LiDAR couldn't lock this face. Re-center and hold steady.",
                    )
                    return events
                }
                val decay = if (viewState.likelyOvershoot) 0.14 else 0.05
                viewState = viewState.copy(lockProgress = maxOf(0.0, viewState.lockProgress - decay))
                viewState = if (viewState.likelyOvershoot && hitQuality < 0.38) {
                    viewState.copy(hint = "LiDAR likely hitting past the log. Re-center and hold steady.")
                } else {
                    viewState.copy(hint = "Hold steady until LiDAR lock fills, then press Play.")
                }
                return events
            }

            viewState = viewState.copy(
                lockProgress = if (isStable) minOf(1.0, viewState.lockProgress + 0.40)
                else if (hasUsable) minOf(1.0, viewState.lockProgress + 0.30)
                else minOf(1.0, viewState.lockProgress + 0.22),
            )
            if (viewState.lockProgress >= maxOf(0.92, tuning.minimumSettlingLockProgress)) {
                viewState = viewState.copy(status = TargetingStatus.ALIGNED)
                if (alignedAt == null) {
                    alignedAt = now
                    events.add(Event.ALIGNED)
                }
                viewState = if (rect.width < 0.10) {
                    viewState.copy(hint = "LiDAR locked. Move slightly closer for best precision, then press Play.")
                } else {
                    viewState.copy(hint = "LiDAR locked. Press Play to scan this log.")
                }
            } else {
                viewState = viewState.copy(status = TargetingStatus.SETTLING)
                viewState = if (isSoftStable && !isStable) {
                    viewState.copy(hint = "LiDAR is close. Hold steady briefly to complete lock.")
                } else {
                    viewState.copy(hint = "Hold steady. LiDAR lock is settling.")
                }
            }
            return events
        }

        viewState = viewState.copy(
            score = cvScore,
            lockProgress = maxOf(0.0, viewState.lockProgress - 0.12),
            endpointConfidenceLeft = maxOf(0.0, viewState.endpointConfidenceLeft * 0.88),
            endpointConfidenceRight = maxOf(0.0, viewState.endpointConfidenceRight * 0.88),
            likelyOvershoot = false, hitQualityScore = 0.0,
            detectedClassHint = "Re-center one log to classify.",
            detectedClassState = DetectedClassState.NEUTRAL,
        )
        presenter.reset()
        alignedAt = null
        viewState = viewState.copy(
            status = TargetingStatus.ADJUSTING,
            hint = if (rect.width < 0.10) "Move closer until the log fills more of the target."
            else "Keep the center target on the middle of one log.",
        )
        return events
    }

    private fun motionScore(position: Float3): Double {
        val previous = lastCameraPosition
        if (previous == null) {
            lastCameraPosition = position
            return 0.5
        }
        val dx = (position.x - previous.x).toDouble()
        val dy = (position.y - previous.y).toDouble()
        val dz = (position.z - previous.z).toDouble()
        val delta = sqrt((dx * dx) + (dy * dy) + (dz * dz))
        lastCameraPosition = position
        return maxOf(0.0, minOf(1.0, 1.0 - (delta / 0.022)))
    }

    private fun jitterScore(rect: NormalizedRect): Double {
        val previous = lastRect
        lastRect = rect
        if (previous == null) return 0.5
        val cdx = rect.midX - previous.midX
        val cdy = rect.midY - previous.midY
        val centerDistance = sqrt((cdx * cdx) + (cdy * cdy))
        val sizeDelta = Math.abs(rect.width - previous.width) + Math.abs(rect.height - previous.height)
        val jitter = (centerDistance * 1.6) + (sizeDelta * 0.9)
        return maxOf(0.0, minOf(1.0, 1.0 - (jitter / 0.16)))
    }
}

/** Whether Play may start a capture (legacy `canStartLidarScan` / `didTapPlayButton`). */
public object ScanStartGate {
    public enum class Decision(public val raw: String) {
        START("start"),
        BLOCKED_DUPLICATE_PENDING("blocked_duplicate_pending"),
        BLOCKED_OUTLIER_PENDING("blocked_outlier_pending"),
        BLOCKED_OVERSHOOT("blocked_overshoot"),
        BLOCKED_NOT_ALIGNED("blocked_not_aligned"),
    }

    public const val OVERSHOOT_HIT_QUALITY_THRESHOLD: Double = 0.45

    public fun decide(
        mode: ScalingMode,
        view: TargetingViewState,
        duplicatePending: Boolean,
        outlierPending: Boolean,
        minimumSettlingLockProgress: Double = 0.58,
    ): Decision {
        if (duplicatePending) return Decision.BLOCKED_DUPLICATE_PENDING
        if (outlierPending) return Decision.BLOCKED_OUTLIER_PENDING
        if (mode != ScalingMode.AR_SCALE) return Decision.START
        val overshoot = view.likelyOvershoot && view.hitQualityScore < OVERSHOOT_HIT_QUALITY_THRESHOLD
        val canStart = view.status == TargetingStatus.ALIGNED ||
            (view.status == TargetingStatus.SETTLING && view.lockProgress >= minimumSettlingLockProgress && !overshoot)
        if (canStart) return Decision.START
        return if (overshoot) Decision.BLOCKED_OVERSHOOT else Decision.BLOCKED_NOT_ALIGNED
    }
}
