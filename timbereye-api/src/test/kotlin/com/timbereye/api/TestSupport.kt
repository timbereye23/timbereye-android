// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import java.io.IOException
import java.io.OutputStream

/** Scripted transport: each request is answered by the next script step (a response or an IOException). */
class ScriptedTransport(private val steps: MutableList<() -> HttpResponse>) : HttpTransport {
    val requests = ArrayList<HttpRequest>()

    override fun execute(request: HttpRequest): HttpResponse {
        requests += request
        check(steps.isNotEmpty()) { "unexpected request $request" }
        return steps.removeAt(0)()
    }

    override fun download(request: HttpRequest, sink: OutputStream): HttpResponse {
        requests += request
        check(steps.isNotEmpty()) { "unexpected request $request" }
        val r = steps.removeAt(0)()
        if (r.isSuccess) sink.write(r.body)
        return HttpResponse(r.status, r.headers)
    }

    companion object {
        fun of(vararg s: () -> HttpResponse) = ScriptedTransport(s.toMutableList())
        fun json(status: Int, body: String, headers: Map<String, String> = emptyMap()): () -> HttpResponse = { HttpResponse(status, headers, body.toByteArray()) }
        fun drop(msg: String = "connection reset"): () -> HttpResponse = { throw IOException(msg) }
        fun error(status: Int, code: String, headers: Map<String, String> = emptyMap()) =
            json(status, """{"error":{"type":"x","code":"$code","message":"m $code","param":null,"request_id":"req_1","doc_url":null}}""", headers)
    }
}

class RecordingSleeper : Sleeper {
    val sleeps = ArrayList<Long>()
    override fun sleep(millis: Long) { sleeps += millis }
}

const val SCAN_JSON = """{"id":"scn_9a2Lk","object":"scan","client_id":"c1","method":"qr_scale","group_id":null,"status":"open","results":null}"""
