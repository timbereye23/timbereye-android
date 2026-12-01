// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.LogBox
import com.timbereye.capture.NormalizedRect
import com.timbereye.json.Json
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * How a detector's output tensor is laid out. The layout travels with the model (the sidecar
 * `<model>.spec.json` the loader writes from the server's `layout`, or the defaults below) rather than
 * being assumed in code. `timbereye-log-detector` 1.0.0 (YOLOX-s, 960 px) is
 * `{"layout":"anchors_by_attributes","box_format":"center_size","objectness":true,"coordinates":"input_pixels","labels":["log"],"input":"letterbox_114","input_range":"rgb_0_1"}`.
 */
public data class DetectorOutputSpec(
    val layout: Layout = Layout.ANCHORS_BY_ATTRIBUTES,
    val boxFormat: BoxFormat = BoxFormat.CENTER_SIZE,
    /** YOLOv5-style objectness column after the box; YOLOv8/RTMDet-style exports have none. */
    val hasObjectness: Boolean = true,
    /** Box coordinates in input pixels (most exports) or already normalised to [0, 1]. */
    val coordinates: Coordinates = Coordinates.INPUT_PIXELS,
    val labels: List<String> = listOf("log"),
    /** How the frame was turned into the input tensor; boxes are mapped back accordingly. */
    val inputConvention: InputConvention = InputConvention.IOS_SCALE_FILL_DOWN_MIRRORED,
) {
    public enum class Layout {
        /** `[1, N, 4 (+1) + C]`: one row per candidate. */
        ANCHORS_BY_ATTRIBUTES,

        /** `[1, 4 (+1) + C, N]`: one column per candidate. */
        ATTRIBUTES_BY_ANCHORS,
    }

    public enum class BoxFormat { CENTER_SIZE, CORNERS }

    public enum class Coordinates { INPUT_PIXELS, NORMALIZED }

    public enum class InputConvention {
        /**
         * As the iPhone feeds Core ML (`.scaleFill`, orientation `.downMirrored`):
         * the whole detector-space buffer stretched to the input size and flipped vertically. Boxes
         * come back top-left in the flipped image and are flipped back, `y = 1 - y - h`, which is what
         * Vision's bottom-left-origin result of the flipped image amounts to in detector space.
         */
        IOS_SCALE_FILL_DOWN_MIRRORED,

        /** Detector-space buffer stretched to the input, not flipped. */
        SCALE_FILL,

        /**
         * Sidecar value `letterbox_114` (YOLOX export, the log detector release): aspect kept, the longer
         * side resized to the input (bilinear), centred on a grey (114, 114, 114) square, not flipped. Boxes
         * are mapped back to the frame through [Letterbox].
         */
        LETTERBOX_114,
    }

    /** Attributes per candidate. */
    public val stride: Int get() = 4 + (if (hasObjectness) 1 else 0) + labels.size

    public companion object {
        /**
         * The sidecar `*.tflite.spec.json` as text. Fails soft: malformed JSON gives the defaults, and an
         * unknown or mistyped value of one key falls back to that key's default (a newer sidecar must not
         * stop an older SDK from opening the model). Unknown keys (`input_range`, `note`) are ignored.
         */
        public fun parse(text: String): DetectorOutputSpec {
            val tree = try {
                Json.parse(text)
            } catch (_: Json.ParseException) {
                null
            }
            return fromTree(tree as? Map<*, *> ?: return DetectorOutputSpec())
        }

        /** The sidecar as a parsed JSON object; see [parse]. */
        public fun fromTree(m: Map<*, *>): DetectorOutputSpec {
            val d = DetectorOutputSpec()
            return DetectorOutputSpec(
                layout = enumOr(m["layout"], d.layout),
                boxFormat = enumOr(m["box_format"], d.boxFormat),
                hasObjectness = (m["objectness"] as? Boolean) ?: d.hasObjectness,
                coordinates = enumOr(m["coordinates"], d.coordinates),
                labels = (m["labels"] as? List<*>)?.map { it.toString() }?.takeIf { it.isNotEmpty() } ?: d.labels,
                inputConvention = enumOr(m["input"], d.inputConvention),
            )
        }

        private inline fun <reified E : Enum<E>> enumOr(v: Any?, default: E): E {
            val s = (v as? String)?.uppercase() ?: return default
            return enumValues<E>().firstOrNull { it.name == s } ?: default
        }
    }
}

/**
 * The letterbox of [LETTERBOX_114][DetectorOutputSpec.InputConvention.LETTERBOX_114] for a frame of
 * [frameWidth] x [frameHeight] into an input of [inputWidth] x [inputHeight] (square for YOLOX), and its
 * inverse. Pure geometry, no Android types, as the log detector release `letterbox` and
 * `to_original` compute it:
 *
 *  - `scale = min(inW / W, inH / H)` (`S / max(W, H)` for a square input);
 *  - `resized = max(1, round(W * scale))` x `max(1, round(H * scale))`, rounding half to even as Python's
 *    `round` does;
 *  - `pad = ((inW - resizedW) / 2, (inH - resizedH) / 2)`, integer division;
 *  - back to the frame: `x = (x_in - padX) / scaleX`, `y = (y_in - padY) / scaleY`, clipped to
 *    `[0, W] x [0, H]`, where `scaleX = resizedW / W` and `scaleY = resizedH / H` are the scales the image was
 *    actually resized by (equal to [scale] up to the rounding of the resized size; the reference uses these).
 */
public data class Letterbox(val frameWidth: Int, val frameHeight: Int, val inputWidth: Int, val inputHeight: Int = inputWidth) {
    init {
        require(frameWidth > 0 && frameHeight > 0 && inputWidth > 0 && inputHeight > 0) { "sizes must be positive" }
    }

    /** `min(inW / W, inH / H)`. */
    public val scale: Double = min(inputWidth.toDouble() / frameWidth, inputHeight.toDouble() / frameHeight)
    public val resizedWidth: Int = max(1, round(frameWidth * scale).toInt())
    public val resizedHeight: Int = max(1, round(frameHeight * scale).toInt())
    public val padX: Int = (inputWidth - resizedWidth) / 2
    public val padY: Int = (inputHeight - resizedHeight) / 2
    public val scaleX: Double get() = resizedWidth.toDouble() / frameWidth
    public val scaleY: Double get() = resizedHeight.toDouble() / frameHeight

    /** An input-pixel x to a frame-pixel x, clipped to `[0, W]`. */
    public fun toFrameX(xInput: Double): Double = ((xInput - padX) / scaleX).coerceIn(0.0, frameWidth.toDouble())

    /** An input-pixel y to a frame-pixel y, clipped to `[0, H]`. */
    public fun toFrameY(yInput: Double): Double = ((yInput - padY) / scaleY).coerceIn(0.0, frameHeight.toDouble())

    /** Corners `[x1, y1, x2, y2]` in input pixels to corners in frame pixels, clipped to the frame. */
    public fun toFramePixels(x1: Double, y1: Double, x2: Double, y2: Double): DoubleArray =
        doubleArrayOf(toFrameX(x1), toFrameY(y1), toFrameX(x2), toFrameY(y2))

    /**
     * A rectangle normalised to the input (what [DetectionDecoder.candidates] returns) to one normalised to
     * the frame (detector space, top-left origin), clipped to the frame. A box wholly in the grey border
     * comes back with zero width or height.
     */
    public fun toFrame(r: NormalizedRect): NormalizedRect {
        val c = toFramePixels(r.minX * inputWidth, r.minY * inputHeight, r.maxX * inputWidth, r.maxY * inputHeight)
        val w = frameWidth.toDouble()
        val h = frameHeight.toDouble()
        return NormalizedRect(c[0] / w, c[1] / h, (c[2] - c[0]) / w, (c[3] - c[1]) / h)
    }

    public companion object {
        /** The grey of the border, per channel. */
        public const val PAD_VALUE: Int = 114
    }
}

/** One candidate before suppression, in normalised model-input space (top-left origin). */
public data class Candidate(val rect: NormalizedRect, val score: Float, val classIndex: Int)

/**
 * Decoding and non-maximum suppression in app code, with the iPhone pipeline's thresholds (the Core ML
 * YOLOv5 export's NMS: confidence 0.25, IoU 0.45; the same for the YOLOX export, the log detector release).
 * The engine applies its own centre-log gate and centre window afterwards (`CenterLogSelector`); these
 * thresholds only decide which boxes exist.
 */
public object DetectionDecoder {
    public const val IOS_CONFIDENCE_THRESHOLD: Float = 0.25f
    public const val IOS_IOU_THRESHOLD: Float = 0.45f

    /**
     * Most boxes NMS keeps. 1,000: pulpwood piles reach about 500 log ends in one photo (median about 150),
     * so this is twice the largest pile; the iPhone's NMS has no cap and the log detector release calls
     * 1,000 safe (the reference NMS in the original code caps at 3,000, which no photo reaches). The cost
     * is bounded by the tensor, not by this cap: greedy NMS compares each of the k candidates at or above
     * 0.25 with the boxes kept so far, O(k x kept) <= O(k x 1,000), and k <= the anchor count (18,900 at
     * 960 px, 8,400 at 640 px); in practice each log end yields a few dozen candidates, so k is a few
     * thousand on the largest piles (a few million IoU tests, milliseconds). Nothing downstream sizes an
     * array by it: the result is a list; the QR-scale path selects one box from it, and the photo-count
     * path records the list as `images[].detections` (no `maxItems` in the API).
     */
    public const val MAX_DETECTIONS: Int = 1000

    /** Candidates above [confidence] from a raw float tensor of [shape] (batch 1). */
    public fun candidates(output: FloatArray, shape: IntArray, spec: DetectorOutputSpec, inputWidth: Int, inputHeight: Int, confidence: Float = IOS_CONFIDENCE_THRESHOLD): List<Candidate> {
        val dims = shape.dropWhile { it == 1 }.let { if (it.size == 1) listOf(1) + it else it }
        require(dims.size == 2) { "expected a [1, a, b] tensor, got ${shape.toList()}" }
        val stride = spec.stride
        val n: Int
        val at: (Int, Int) -> Float
        when (spec.layout) {
            DetectorOutputSpec.Layout.ANCHORS_BY_ATTRIBUTES -> {
                require(dims[1] == stride) { "expected $stride attributes per row, got ${dims[1]}" }
                n = dims[0]
                at = { i, k -> output[i * stride + k] }
            }
            DetectorOutputSpec.Layout.ATTRIBUTES_BY_ANCHORS -> {
                require(dims[0] == stride) { "expected $stride attribute rows, got ${dims[0]}" }
                n = dims[1]
                at = { i, k -> output[k * n + i] }
            }
        }
        require(output.size >= n * stride) { "tensor too small" }
        val sx = if (spec.coordinates == DetectorOutputSpec.Coordinates.INPUT_PIXELS) 1.0 / inputWidth else 1.0
        val sy = if (spec.coordinates == DetectorOutputSpec.Coordinates.INPUT_PIXELS) 1.0 / inputHeight else 1.0
        val first = 4 + if (spec.hasObjectness) 1 else 0
        val out = ArrayList<Candidate>()
        for (i in 0 until n) {
            val obj = if (spec.hasObjectness) at(i, 4) else 1f
            var best = -1
            var bestScore = 0f
            for (c in spec.labels.indices) {
                val s = obj * at(i, first + c)
                if (best < 0 || s > bestScore) { best = c; bestScore = s }
            }
            if (!(bestScore >= confidence)) continue
            val v0 = at(i, 0).toDouble()
            val v1 = at(i, 1).toDouble()
            val v2 = at(i, 2).toDouble()
            val v3 = at(i, 3).toDouble()
            val rect = when (spec.boxFormat) {
                DetectorOutputSpec.BoxFormat.CENTER_SIZE -> NormalizedRect((v0 - v2 / 2) * sx, (v1 - v3 / 2) * sy, v2 * sx, v3 * sy)
                DetectorOutputSpec.BoxFormat.CORNERS -> NormalizedRect(v0 * sx, v1 * sy, (v2 - v0) * sx, (v3 - v1) * sy)
            }
            if (!(rect.width > 0 && rect.height > 0)) continue
            // Not clipped: Vision hands the box over as the model produced it, and the engine's crop
            // geometry decides what a box leaving the buffer means (D6).
            out.add(Candidate(rect, bestScore, best))
        }
        return out
    }

    /** Per-class greedy NMS: highest score first; a box is dropped when its IoU with a kept box of its class exceeds [iou]. */
    public fun nonMaxSuppression(candidates: List<Candidate>, iou: Float = IOS_IOU_THRESHOLD, max: Int = MAX_DETECTIONS): List<Candidate> {
        val sorted = candidates.sortedWith(compareByDescending<Candidate> { it.score })
        val kept = ArrayList<Candidate>()
        for (c in sorted) {
            if (kept.size >= max) break
            if (kept.any { it.classIndex == c.classIndex && iou(it.rect, c.rect) > iou }) continue
            kept.add(c)
        }
        return kept
    }

    /**
     * Model-input space to the engine's detector space, then [LogBox]es. [letterbox] is required under
     * [DetectorOutputSpec.InputConvention.LETTERBOX_114] (the frame's letterbox) and ignored otherwise; a
     * letterboxed box that lies wholly in the grey border is dropped.
     */
    public fun toLogBoxes(kept: List<Candidate>, spec: DetectorOutputSpec, letterbox: Letterbox? = null): List<LogBox> = kept.mapNotNull { c ->
        val r = c.rect
        val rect = when (spec.inputConvention) {
            DetectorOutputSpec.InputConvention.IOS_SCALE_FILL_DOWN_MIRRORED -> NormalizedRect(r.x, 1 - r.y - r.height, r.width, r.height)
            DetectorOutputSpec.InputConvention.SCALE_FILL -> r
            DetectorOutputSpec.InputConvention.LETTERBOX_114 ->
                requireNotNull(letterbox) { "letterbox_114 needs the frame's Letterbox" }.toFrame(r).takeIf { it.width > 0 && it.height > 0 }
        } ?: return@mapNotNull null
        LogBox(rect, c.score, spec.labels.getOrElse(c.classIndex) { "class_${c.classIndex}" })
    }

    /** The whole step: tensor to boxes in detector space ([letterbox]: see [toLogBoxes]). */
    public fun decode(
        output: FloatArray, shape: IntArray, spec: DetectorOutputSpec, inputWidth: Int, inputHeight: Int,
        confidence: Float = IOS_CONFIDENCE_THRESHOLD, iou: Float = IOS_IOU_THRESHOLD, letterbox: Letterbox? = null,
    ): List<LogBox> =
        toLogBoxes(nonMaxSuppression(candidates(output, shape, spec, inputWidth, inputHeight, confidence), iou), spec, letterbox)

    public fun iou(a: NormalizedRect, b: NormalizedRect): Float {
        val ix = maxOf(0.0, minOf(a.maxX, b.maxX) - maxOf(a.minX, b.minX))
        val iy = maxOf(0.0, minOf(a.maxY, b.maxY) - maxOf(a.minY, b.minY))
        val inter = ix * iy
        val union = a.width * a.height + b.width * b.height - inter
        return if (union <= 0) 0f else (inter / union).toFloat()
    }
}
