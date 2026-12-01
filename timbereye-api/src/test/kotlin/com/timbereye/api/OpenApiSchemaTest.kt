// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import com.timbereye.capture.CaptureQuality
import com.timbereye.capture.DetectedLog
import com.timbereye.capture.ItemAttributes
import com.timbereye.capture.LocationFix
import com.timbereye.capture.LogEstimate
import com.timbereye.capture.ModelDescriptor
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.PixelSize
import com.timbereye.capture.QRScaleEstimator
import com.timbereye.capture.TagRead
import com.timbereye.json.Json
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Encoded request bodies against the request schemas cut from the OpenAPI document, and the staleness guard. */
class OpenApiSchemaTest {
    private val copy: Map<String, Any?> = run {
        val text = OpenApiSchemaTest::class.java.getResourceAsStream("/openapi-request-schemas.json")!!.readBytes().toString(Charsets.UTF_8)
        @Suppress("UNCHECKED_CAST")
        Json.parse(text) as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private val validator = SchemaValidator(copy["schemas"] as Map<String, Any?>)

    /** Encodes to the exact bytes the client sends, then parses them back, so the test sees what the server sees. */
    private fun wire(tree: Map<String, Any?>): Any? = Json.parse(Json.writeCompact(tree))

    private fun assertValid(schema: String, tree: Map<String, Any?>) {
        val errors = validator.validate(schema, wire(tree))
        assertTrue(errors.isEmpty(), "$schema: $errors\n${Json.writeCompact(tree)}")
    }

    private fun estimate(payload: String = "TE-4F7K2Q1"): LogEstimate {
        val tag = TagRead(payload, topLeft = NormalizedPoint(0.45, 0.55), topRight = NormalizedPoint(0.55, 0.55), bottomRight = NormalizedPoint(0.55, 0.45), bottomLeft = NormalizedPoint(0.45, 0.45))
        return QRScaleEstimator.estimate(DetectedLog(NormalizedRect(0.1, 0.1, 0.8, 0.78), PixelSize(900.0, 900.0)), tag)
    }

    private val detector = ModelDescriptor("log-detector", "2.1.0", "a".repeat(64), "Apache-2.0", 640, 640)
    private val fix = LocationFix(-0.8037, 11.6094, 5.0, 1_795_000_000_123L)


    @Test
    fun theValidatorIsNotVacuous() {
        assertTrue(validator.validate("ScanCreate", wire(mapOf("intent" to "add"))).any { "missing required 'method'" in it })
        assertTrue(validator.validate("ScanCreate", wire(mapOf("method" to "lidar"))).isNotEmpty())
        assertTrue(validator.validate("ScanItemsRequest", wire(mapOf("items" to emptyList<Any>()))).isNotEmpty())
        assertTrue(validator.validate("CreateImageRequest", wire(mapOf("subject" to "item", "kind" to "log_end", "sha256" to "x", "content_length" to 1L, "item_id" to "itm_1"))).isNotEmpty())
        val tooMany = ScanItemBodyFixture.items(101)
        assertTrue(validator.validate("ScanItemsRequest", wire(mapOf("items" to tooMany.map { it.toTree() }))).any { "more than 100" in it })
    }

    @Test
    fun groupPhotoWithoutScanAndCaptionValidates() {
        val sha = "b".repeat(64)
        assertValid(
            "CreateImageRequest",
            CreateImageRequest("group", "overview", "img-c3", null, "grp_7QxV3m", null, sha, 900_000, "image/jpeg", 4000, 3000, null, 1_795_000_000_000L, null, null, caption = "Seal intact").toTree(),
        )
    }

    @Test
    fun groupWeightRequestsValidate() {
        assertValid("GroupWeightInput", GroupWeightRequest("lb", gross = 52480.0, tare = 14120.0, ticketRef = "WT-88213", weighedAtMillis = 1_795_000_000_000L, ticketImageId = "img_Wd7Z").toTree())
        assertValid("GroupWeightInput", GroupWeightRequest("kg", net = 17400.0).toTree())
        assertTrue(validator.validate("GroupWeightInput", wire(mapOf("unit" to "ton", "net" to 1L))).isNotEmpty())
    }

    @Test
    fun scanCreateValidates() {
        assertValid(
            "ScanCreate",
            ScanCreateRequest(
                "3f1c0d5e-7a5b-4c1e-9b1c-0f6e7d2a9b11", "qr_count", "verify", "grp_7QxV3m", "android", "Tecno Spark 10", "Android 13",
                "timbereye-kotlin", "0.1.0", ModelRef(detector), LocationBody(fix), 1_795_000_000_000L, mapOf("yard_row" to "4"), "1.4.2",
            ).toTree(),
        )
        assertValid("ScanCreate", ScanCreateRequest("c1", "qr_scale", null, null, null, null, null, null, null, null, null, null).toTree())
    }

    @Test
    fun scanItemsValidateFromTheEngineTypes() {
        val e = estimate()
        val item = ScanItemBody.from("c6f1e2a4-3d58-4a8e-9b1c-0f6e7d2a9b11", e.tag, e.scale.tagSideMm, ItemAttributes("PINE_TAEDA", 11.8, "B"), 11.8, e)
        assertEquals("group_default", item.lengthSource)
        val typed = ScanItemBody.from("c2", e.tag, 62.0, ItemAttributes(lengthMeters = 12.4), 11.8, e)
        assertEquals("operator", typed.lengthSource)
        assertValid("ScanItemsRequest", ScanItemsRequest(listOf(item, typed, ScanItemBody.from("c3", e.tag, 62.0, ItemAttributes(), null, e))).toTree())
        assertValid("ScanItemsRequest", ScanItemsRequest(ScanItemBodyFixture.items(100)).toTree())
    }

    @Test
    fun measurementsCarryTheEvidenceAndNoProvenance() {
        val e = estimate()
        val tree = MeasurementBody.from(e).toTree()
        assertTrue("provenance" !in tree, "provenance is not sent: the server fills it from the scan and refuses an actor")
        assertEquals(4, (tree["tag_corners"] as List<*>).size)
        assertEquals(2, (tree["diameter_lines"] as List<*>).size)
        assertEquals(mapOf("x" to 0.1, "y" to 0.1, "width" to 0.8, "height" to 0.78), tree["measured_rect"])
        assertValid("ScanItemsRequest", mapOf("items" to listOf(mapOf("client_id" to "c", "measurement" to tree))))
        // The server refuses an actor: the schema must too (the old fixture carried one).
        val bad = mapOf("items" to listOf(mapOf("client_id" to "c", "measurement" to tree + ("provenance" to mapOf("actor" to mapOf("type" to "key"))))))
        assertTrue(validator.validate("ScanItemsRequest", wire(bad)).isNotEmpty())
    }

    @Test
    fun detectionConfidenceRidesInQualityAndIsOmittedWhenNull() {
        val e = estimate()
        assertNull(MeasurementBody.from(e).toTree()["quality"], "no quality and no detection confidence: no quality")
        val withScore = MeasurementBody.from(e.copy(detectionConfidence = 0.73)).toTree()
        assertEquals(mapOf("detection_confidence" to 0.73), withScore["quality"])
        assertValid("ScanItemsRequest", mapOf("items" to listOf(mapOf("client_id" to "c", "measurement" to withScore))))
        val q = CaptureQuality(0.9, 0.8, 0.1, 12, 10.0, 11.0, 10.5, 14, false)
        val both = MeasurementBody.from(e.copy(quality = q, detectionConfidence = 0.5)).toTree()["quality"] as Map<*, *>
        assertEquals(0.5, both["detection_confidence"])
        assertEquals(0.9, both["confidence"])
        assertTrue(both["rejection_gates"] != null)
        assertTrue("detection_confidence" !in (MeasurementBody.from(e.copy(quality = q)).toTree()["quality"] as Map<*, *>))
        val bad = mapOf("items" to listOf(mapOf("client_id" to "c", "measurement" to MeasurementBody.from(e.copy(detectionConfidence = 1.5)).toTree())))
        assertTrue(validator.validate("ScanItemsRequest", wire(bad)).isNotEmpty(), "the schema bounds the score to 0..1")
    }

    @Test
    fun theMappingRoundsAndFillsScaleLikeTheEngine() {
        val e = estimate()
        val m = MeasurementBody.from(e)
        assertEquals(e.apiDiameterShortMeters, m.diameterShortM)
        assertEquals(e.apiDiameterLongMeters, m.diameterLongM)
        assertEquals(e.scale.apiMetersPerUnitX, m.mPerUnitX)
        assertEquals(e.scale.apiMetersPerUnitY, m.mPerUnitY)
        // The primitive form the journal maps through gives the same answer as the live engine type.
        fun pts(p: List<NormalizedPoint>) = p.map { listOf(it.x, it.y) }
        val viaPrimitives = MeasurementBody.of(
            e.method.raw, e.diameterOneMeters, e.diameterTwoMeters, e.scale.source.raw, e.scale.tagSideMm, e.scale.metersPerUnit,
            e.scale.metersPerUnitHorizontal, e.scale.metersPerUnitVertical, null,
            pts(e.tagCorners), pts(e.diameterLines.one), pts(e.diameterLines.two), e.measuredRect.toArray().toList(),
        )
        assertEquals(m, viaPrimitives)
        // Half away from zero, 3 dp.
        assertEquals(0.235, MeasurementBody.roundMeters(0.2345))
        assertEquals(0.231, MeasurementBody.roundMeters(0.23104))
    }

    @Test
    fun lengthSourceFollowsTheProtocolRule() {
        assertEquals(null, ScanItemBody.lengthSource(null, 11.8))
        assertEquals("group_default", ScanItemBody.lengthSource(11.8, 11.8))
        assertEquals("operator", ScanItemBody.lengthSource(11.8, 12.0))
        assertEquals("operator", ScanItemBody.lengthSource(11.8, null))
    }

    @Test
    fun observationsValidate() {
        assertValid("ObservationsRequest", ObservationsRequest(listOf(ObservationBody("TE-1", 1_795_000_000_000L, 3), ObservationBody("TE-2", null, null, LocationBody(fix)))).toTree())
    }

    @Test
    fun imageSessionRequestsValidate() {
        val sha = "b".repeat(64)
        assertValid(
            "CreateImageRequest",
            CreateImageRequest("group", "frame", "img-c1", "scn_9a2Lk", "grp_7QxV3m", null, sha, 2_400_000, "image/jpeg", 4000, 3000, LocationBody(fix), 1_795_000_000_000L, null, null, listOf(DetectionBody(listOf(0.1, 0.2, 0.3, 0.4), 0.9), DetectionBody(listOf(0.5, 0.5, 0.1, 0.1), null))).toTree(),
        )
        assertValid(
            "CreateImageRequest",
            CreateImageRequest("item", "log_end", "img-c2", "scn_9a2Lk", null, "itm_K3s9", sha, 180_000, "image/jpeg", 600, 600, null, null, "img_Wd7Z", listOf(0.1, 0.2, 0.3, 0.4)).toTree(),
        )
    }

    @Test
    fun multipartFieldsValidate() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)
        val sha = "c".repeat(64)
        val reqs = listOf(
            ScanImageUploadRequest("group", "frame", null, "img-1", 1_795_000_000_000L, sha, 4000, 3000, LocationBody(fix), null, null, listOf(DetectionBody(listOf(0.1, 0.2, 0.3, 0.4), 0.9)), jpeg),
            ScanImageUploadRequest("item", "log_end", "itm_K3s9", "img-2", null, sha, 600, 600, LocationBody(fix), listOf(0.1, 0.2, 0.3, 0.4), "img_Wd7Z", null, jpeg),
            ScanImageUploadRequest("item", "tag", "itm_K3s9", "img-3", null, sha, null, null, null, null, null, null, jpeg),
        )
        for (req in reqs) {
            // The form carries text; the schema types width and height as integers and the structures as JSON text.
            val typed = req.parts().associate { (k, v) -> k to (if (k == "width" || k == "height") v.toLong() else v) } + mapOf("file" to "<jpeg>")
            assertValid("ScanImageUpload", typed)
            for (k in listOf("location", "region", "detections")) req.parts().toMap()[k]?.let { Json.parse(it) }
        }
        val body = reqs[1].toBody()
        val text = String(body.bytes, Charsets.ISO_8859_1)
        assertTrue(text.contains("name=\"item_id\"\r\n\r\nitm_K3s9"))
        assertTrue(text.contains("name=\"source_image_id\"\r\n\r\nimg_Wd7Z"))
        assertTrue(text.contains("name=\"region\"\r\n\r\n{\"height\":0.4,\"width\":0.3,\"x\":0.1,\"y\":0.2}"))
        assertTrue(text.contains("filename=\"img-2.jpg\""))
        assertEquals(body.bytes.toList(), reqs[1].toBody().bytes.toList(), "retries are byte-identical")
        // A group image never sends item-only parts, and an item image never sends detections.
        val groupNames = reqs[0].parts().map { it.first }
        assertTrue("item_id" !in groupNames && "region" !in groupNames && "source_image_id" !in groupNames)
        assertTrue("detections" in groupNames)
    }

    @Test
    fun theCommittedCopyHoldsOnlyRequestSchemas() {
        @Suppress("UNCHECKED_CAST")
        val names = (copy["schemas"] as Map<String, Any?>).keys
        for (response in listOf("Scan", "Image", "Group", "UploadSession", "ItemList", "DetectorModel", "ScanResults")) {
            assertTrue(response !in names, "$response is a response schema and must not be copied")
        }
    }
}

object ScanItemBodyFixture {
    fun items(n: Int): List<ScanItemBody> = List(n) { i ->
        ScanItemBody("item-$i", TagBody("TE-$i", "qr", 62.0), null, null, null, null, MeasurementBody("qr_scale", 0.231, 0.247, "qr_tag", 62.0, 0.512, 0.509, null, emptyMap()))
    }
}
