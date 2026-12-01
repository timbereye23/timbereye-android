// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
@file:OptIn(InternalTimbereyeApi::class)

package com.timbereye

import com.timbereye.api.ApiOptions
import com.timbereye.api.DeviceSignInClient
import com.timbereye.api.DeviceSignInObject
import com.timbereye.api.DeviceSignInVerifyResult
import com.timbereye.api.HttpTransport
import com.timbereye.api.RetryPolicy
import com.timbereye.api.TimbereyeApi
import com.timbereye.api.TimbereyeApiException
import com.timbereye.api.TokenProvider
import com.timbereye.json.Json
import com.timbereye.sync.ScanMethod
import com.timbereye.sync.ScanState
import java.io.File
import java.util.UUID

// The engine's part of worker sign-in, the groups list, where the logs are, what the credential may do, and
// the final values (the Swift SDK, "Worker sign-in" and "Results"). Blocking: the Android shell calls
// these on Dispatchers.IO. Nothing here measures, and nothing writes into the journal.

/** How to sign a worker in and where the platform connects the result. */
@InternalTimbereyeApi
public class WorkerSignInSetup(
    public val baseUrl: String,
    public val transport: HttpTransport,
    /** Where `installation-id` is kept (no-backup storage). */
    public val installationDirectory: File,
    public val appId: String?,
    /** What the office sees on the Team page: "Example Phone · Android 15". */
    public val deviceLabel: String,
    public val secretStore: SecretStore,
    public val options: ApiOptions = ApiOptions(),
    /** Connect the platform's sync with this credential. */
    public val connected: (Wiring) -> Unit,
    /** Stop uploading (signed out). */
    public val disconnected: () -> Unit,
)

/** The server's final values for one log of this phone's scan: shown instead of the device estimate. */
internal data class LogFinal(
    val diameterShortM: Double,
    val diameterLongM: Double,
    val refined: Boolean,
    /** The server's outline and diameter lines, normalised to the log's photo; absent from an older server and from an older `finals.json`. */
    val perimeter: List<List<Double>>? = null,
    val diameterLines: List<List<List<Double>>>? = null,
    /** The server reports the log removed (display only). */
    val removed: Boolean? = null,
) {
    companion object {
        fun load(f: File): Map<String, Map<String, LogFinal>> = runCatching {
            (Json.parse(f.readText()) as Map<*, *>).entries.associate { (scan, items) ->
                scan as String to (items as Map<*, *>).entries.associate { (item, v) ->
                    val m = v as Map<*, *>
                    item as String to LogFinal(
                        (m["diameter_short_m"] as Number).toDouble(), (m["diameter_long_m"] as Number).toDouble(), m["refined"] as? Boolean ?: false,
                        points(m["perimeter"]), (m["diameter_lines"] as? List<*>)?.map { points(it) ?: return@runCatching emptyMap() },
                        m["removed"] as? Boolean,
                    )
                }
            }
        }.getOrDefault(emptyMap())

        fun tree(all: Map<String, Map<String, LogFinal>>): Map<String, Any?> = all.mapValues { (_, items) ->
            items.mapValues { (_, f) ->
                // Optional keys only when the server sent them, so a file written without geometry is unchanged.
                mapOf("diameter_short_m" to f.diameterShortM, "diameter_long_m" to f.diameterLongM, "refined" to f.refined, "perimeter" to f.perimeter, "diameter_lines" to f.diameterLines, "removed" to f.removed).filterValues { it != null }
            }
        }

        private fun points(v: Any?): List<List<Double>>? = (v as? List<*>)?.map { p -> (p as List<*>).map { (it as Number).toDouble() } }
    }
}

/** When to ask again for a scan's final values. */
internal data class FinalsCheck(val nextAtMillis: Long? = null, val delayMillis: Long? = null) {
    internal companion object {
        /**
         * For this long after a scan's upload the phone asks every 30 s: the server's dispatcher takes refinement jobs
         * every minute, so the final values and the outline normally arrive within a few minutes, and a backoff that
         * doubles from the first check would show them up to 3.5 minutes after they exist.
         */
        const val STEADY_WINDOW_MILLIS: Long = 600_000L

        /** The wait before the next check: 30 s within [STEADY_WINDOW_MILLIS] of the upload, then doubling to 30 min. */
        fun nextDelayMillis(previousMillis: Long?, submittedAtMillis: Long?, nowMillis: Long): Long {
            if (submittedAtMillis != null && nowMillis - submittedAtMillis < STEADY_WINDOW_MILLIS) return 30_000L
            return minOf((previousMillis ?: 15_000L) * 2, 1_800_000L)
        }
    }
}

// ---- configure ----

/** Keeps the setup; connects with the device sign-in kept on this phone and returns it, or null (show sign-in). */
@InternalTimbereyeApi
public fun FrontEngine.configureForWorkerSignIn(setup: WorkerSignInSetup): DeviceSignIn? {
    signInSetup = setup
    val saved = savedDeviceSignIn() ?: return null
    connectSignIn(saved)
    return saved
}

/** The device sign-in kept on this phone, if any. */
internal fun FrontEngine.savedDeviceSignIn(): DeviceSignIn? {
    val bytes = runCatching { signInSetup?.secretStore?.load() }.getOrNull() ?: return null
    return DeviceSignIn.fromJson(String(bytes, Charsets.UTF_8))
}

private fun FrontEngine.setup(): WorkerSignInSetup = signInSetup ?: throw SignInProblem.Other("Call Timbereye.configureForWorkerSignIn first")

/** Connects with a device sign-in an app keeps itself (or the one just signed in). */
@InternalTimbereyeApi
public fun FrontEngine.connectSignIn(s: DeviceSignIn) {
    val setup = setup()
    setup.connected(configure(s, setup.transport, setup.installationDirectory, setup.appId, setup.options))
}

// ---- sign in ----

private fun normalise(email: String): String = email.trim().lowercase()

private fun FrontEngine.client(): DeviceSignInClient = DeviceSignInClient(setup().transport, setup().baseUrl)

/** The server's host, as the worker's lines name it. */
internal fun hostOf(baseUrl: String): String = runCatching { java.net.URI(baseUrl).host }.getOrNull() ?: baseUrl

/** The phone's network as far as the platform knows (connectivity manager on Android). */
private fun FrontEngine.phoneOnline(): Boolean? = runCatching { (environment.hasNetwork ?: environment.isOnline)() }.getOrNull()

private fun FrontEngine.signInProblem(x: Throwable): SignInProblem = SignInProblem.from(x, hostOf(setup().baseUrl), phoneOnline())

private fun FrontEngine.installationId(): String = InstallationId.load(setup().installationDirectory)

/** The organisation to ask for: the one whose logs are still on the phone, else the one chosen last. */
private fun FrontEngine.preferredOrganisationId(): String? = if (refreshUploads().scansOnPhone > 0) owner?.organisationId else lastOrganisationId

/** Step 1: emails a 6-digit code. The answer is the same whether or not anyone added the address. */
@InternalTimbereyeApi
public fun FrontEngine.requestSignInCode(email: String) {
    val e = normalise(email)
    if (!e.contains('@') || e.length < 3) throw SignInProblem.NotAnEmail
    try {
        client().requestCode(e)
    } catch (x: TimbereyeApiException) {
        throw signInProblem(x)
    }
}

/**
 * Step 2: the code from the email. Signs in (and keeps it), or asks which organisation; the one chosen last time is asked for
 * again without asking. [offerNewOrganisation]: an email that belongs to no organisation answers [SignInStep.NoOrganisation]
 * (the invitations waiting for it, or the way to start one) instead of [SignInProblem.NotOnATeam].
 */
@InternalTimbereyeApi
public fun FrontEngine.verifySignInCode(email: String, code: String, offerNewOrganisation: Boolean = false): SignInStep {
    val digits = code.filter { !it.isWhitespace() }
    if (digits.isEmpty()) throw SignInProblem.WrongCode
    val e = normalise(email)
    val preferred = preferredOrganisationId()
    val result = try {
        client().verify(e, digits, installationId(), setup().deviceLabel, preferred, offerNewOrganisation)
    } catch (x: TimbereyeApiException) {
        throw signInProblem(x)
    }
    return step(result)
}

/**
 * Step 3, for an email with no organisation: starts one in test mode with this person as its owner (what signing up on the
 * website does) and signs the phone in to it. Names need not be unique. If the email was added to an organisation meanwhile,
 * signs in there instead (or asks which). An expired offer (30 minutes) is [SignInProblem.WrongCode].
 */
@InternalTimbereyeApi
public fun FrontEngine.startOrganisation(yourName: String, organisationName: String, offer: NewOrganisationOffer): SignInStep {
    val name = yourName.trim()
    val organisation = organisationName.trim()
    val token = offer.token ?: throw SignInProblem.InvitationWaiting
    if (name.isEmpty() || organisation.length < 2) throw SignInProblem.NamesNeeded
    val result = try {
        client().createOrganisation(token, name, organisation, installationId(), setup().deviceLabel)
    } catch (x: TimbereyeApiException) {
        if (x is TimbereyeApiException.Api && x.status == 400) throw SignInProblem.NamesNeeded
        throw signInProblem(x)
    }
    return step(result)
}

/**
 * The worker tapped the link in the sign-in email on this phone (`timbereye-capture://signed-in#access_token=…`).
 * Signs in exactly as with the code (`POST /device_sign_in/link`), chooser included. The tokens are handed to the
 * server once and never kept or logged. A link that was used, expired or asks for a second factor: [SignInProblem.LinkDidNotWork].
 */
@InternalTimbereyeApi
public fun FrontEngine.signInFromEmailLink(link: String, offerNewOrganisation: Boolean = false): SignInStep {
    val f = EmailLink.fields(link)
    val access = f["access_token"]
    if (f["error"] != null || f["mfa_challenge"] != null || access.isNullOrEmpty()) throw SignInProblem.LinkDidNotWork
    val preferred = preferredOrganisationId()
    val result = try {
        client().link(access, f["refresh_token"]?.ifEmpty { null }, installationId(), setup().deviceLabel, preferred, offerNewOrganisation)
    } catch (x: TimbereyeApiException) {
        val p = signInProblem(x)
        throw if (p == SignInProblem.WrongCode) SignInProblem.LinkDidNotWork else p
    }
    return step(result)
}

/** Step 2b: the organisation the worker picked; remembered for next time. An expired choice (10 minutes) is [SignInProblem.WrongCode]. */
@InternalTimbereyeApi
public fun FrontEngine.chooseOrganisation(organisation: Organisation, choice: SignInChoice): DeviceSignIn {
    val o = try {
        client().choose(choice.token, organisation.id, installationId(), setup().deviceLabel)
    } catch (x: TimbereyeApiException) {
        throw signInProblem(x)
    }
    return finishSignIn(o)
}

private fun FrontEngine.step(r: DeviceSignInVerifyResult): SignInStep = when (r) {
    is DeviceSignInVerifyResult.SignedIn -> SignInStep.SignedIn(finishSignIn(r.signIn))
    is DeviceSignInVerifyResult.Choose -> SignInStep.ChooseOrganisation(r.choice.organisations.map { Organisation(it.id, it.name) }, SignInChoice(r.choice.choiceToken, r.choice.email))
    is DeviceSignInVerifyResult.NoOrganisation -> SignInStep.NoOrganisation(
        NewOrganisationOffer(
            r.none.email,
            r.none.invitations.map { NewOrganisationOffer.Invitation(Organisation(it.organisation.id, it.organisation.name), it.role) },
            if (r.none.invitations.isEmpty()) r.none.newOrganisationToken else null,
        ),
    )
}

/** Checks the new sign-in may take over the logs on the phone, keeps it, connects. */
private fun FrontEngine.finishSignIn(o: DeviceSignInObject): DeviceSignIn {
    val setup = setup()
    val secret = o.secret
    if (secret == null || !DeviceSignIn.isDeviceSignIn(secret)) throw SignInProblem.Other("The server did not return a device sign-in.")
    val s = DeviceSignIn(o.id, secret, o.email, Organisation(o.organisation.id, o.organisation.name), !o.livemode, setup.baseUrl)
    val pending = refreshUploads()
    val previous = owner
    if (pending.scansOnPhone > 0 && previous != null && !previous.sameAs(s.owner)) {
        // Never send logs to another organisation or mode: give the new sign-in back.
        runCatching { signedInApi(s).deleteDeviceSignIn() }
        throw SignInProblem.LogsFromAnotherSignIn(previous.displayName, maxOf(pending.logsOnPhone, pending.scansOnPhone))
    }
    try {
        setup.secretStore.save(s.toJson().toByteArray(Charsets.UTF_8))
    } catch (e: Exception) {
        runCatching { signedInApi(s).deleteDeviceSignIn() }
        throw SignInProblem.Other("The sign-in could not be kept on this phone: ${e.javaClass.simpleName}")
    }
    connectSignIn(s)
    return s
}

/** A one-off client for a device sign-in (no retries): giving back a refused sign-in, signing out. */
private fun FrontEngine.signedInApi(s: DeviceSignIn): TimbereyeApi {
    val setup = setup()
    return TimbereyeApi(
        setup.transport, TokenProvider { s.secret },
        setup.options.copy(baseUrl = s.baseUrl, headers = keyHeaders(setup.installationDirectory, setup.appId), retry = RetryPolicy(maxRetries = 0)),
    )
}

/**
 * Signs this phone out. Refused ([SignOutRefused]) while any log is still on the phone: nothing is ever lost by
 * signing out. Offline, the phone forgets the sign-in and the office can revoke it.
 */
@InternalTimbereyeApi
public fun FrontEngine.signOut() {
    val pending = refreshUploads()
    if (!pending.isEverythingUploaded) throw SignOutRefused(maxOf(pending.logsOnPhone, pending.scansOnPhone, pending.extrasOnPhone))
    val s = deviceSignIn
    if (s != null && !deviceSignInRefused && signInSetup != null) runCatching { signedInApi(s).deleteDeviceSignIn() }
    runCatching { signInSetup?.secretStore?.delete() }
    File(baseDirectory, OPEN_GROUPS).delete()
    deviceSignIn = null
    deviceSignInRefused = false
    deconfigure()
    signInSetup?.disconnected?.invoke()
    refreshUploads()
}

/**
 * The way out of [TimbereyeProblem.OrganisationNowLive] (a test-mode sign-in of an organisation that has gone live): keeps
 * whatever this sign-in has not uploaded as "Made in test mode" ([UploadSummary.madeInTestMode]: shown, never uploaded with
 * another sign-in, removed only by [removeTestModeScans]), then signs this phone out so the worker signs in again (the same
 * email, returned to prefill) and new work goes to live. Unlike [signOut] it is not refused while work is on the phone.
 * Null, doing nothing, unless the phone is signed in to test mode.
 */
@InternalTimbereyeApi
public fun FrontEngine.signInAgainKeepingTestScans(): String? {
    val s = deviceSignIn ?: return null
    if (!s.isTestMode) return null
    try {
        keepWorkOnPhoneAsTestMode(s.organisation.name)
    } catch (_: Exception) {
        return null // not kept: then not signed out either
    }
    if (!deviceSignInRefused && signInSetup != null) runCatching { signedInApi(s).deleteDeviceSignIn() }
    runCatching { signInSetup?.secretStore?.delete() }
    File(baseDirectory, OPEN_GROUPS).delete()
    deviceSignIn = null
    deviceSignInRefused = false
    deconfigure()
    signInSetup?.disconnected?.invoke()
    refreshUploads()
    return s.email
}

// ---- the list ----

private const val OPEN_GROUPS = "open-groups.json"

/** The last unfiltered first page fetched with signal, and when; null before the first. */
@InternalTimbereyeApi
public fun FrontEngine.cachedOpenGroups(): OpenGroupsPage? = runCatching { OpenGroupsPage.fromJson(File(baseDirectory, OPEN_GROUPS).readText()) }.getOrNull()

/** `GET /capture_groups`: the organisation's open groups, newest first, 50 a page. The unfiltered first page is kept for offline. */
@InternalTimbereyeApi
public fun FrontEngine.openGroups(search: String?, kind: GroupKind?, after: String?): OpenGroupsPage {
    if (deviceSignIn == null) throw OpenGroupsProblem.NotSignedIn
    if (deviceSignInRefused) throw OpenGroupsProblem.SignedOut
    val api = api ?: throw OpenGroupsProblem.NotSignedIn
    val list = try {
        api.listCaptureGroups(search?.ifEmpty { null }, kind?.raw, 50, after)
    } catch (e: TimbereyeApiException.Api) {
        throw when {
            e.status == 401 -> OpenGroupsProblem.SignedOut
            e.status == 403 && e.code == "organisation_now_live" -> OpenGroupsProblem.OrganisationNowLive
            else -> OpenGroupsProblem.ServerError(hostOf(deviceSignIn?.baseUrl ?: ""), e.status)
        }
    } catch (e: TimbereyeApiException.Connection) {
        throw when (val f = ConnectionFailure.classify(e.cause, phoneOnline())) {
            ConnectionFailure.Offline -> OpenGroupsProblem.NoSignal
            is ConnectionFailure.Unreachable -> OpenGroupsProblem.ServerUnreachable(hostOf(deviceSignIn?.baseUrl ?: ""), f.reason)
        }
    } catch (e: TimbereyeApiException.BadResponse) {
        throw OpenGroupsProblem.ServerError(hostOf(deviceSignIn?.baseUrl ?: ""), null)
    } catch (e: TimbereyeApiException) {
        throw OpenGroupsProblem.Other(e.message ?: e.javaClass.simpleName)
    }
    val page = OpenGroupsPage(
        list.data.map {
            OpenGroup(it.id, it.name, it.externalRef, GroupKind(it.kind ?: ""), it.itemCount, LogSpec(it.defaults?.lengthM, it.defaults?.species, it.defaults?.grade), it.updatedAtMillis, it.volumeM3,
                GroupProduct.fromApi(it.holds))
        },
        list.hasMore, list.nextCursor, clock(),
    )
    if (search.isNullOrEmpty() && kind == null && after == null) {
        runCatching {
            val temp = File(baseDirectory, "$OPEN_GROUPS.tmp-${UUID.randomUUID()}")
            temp.writeText(page.toJson())
            if (!temp.renameTo(File(baseDirectory, OPEN_GROUPS))) temp.delete()
        }
    }
    return page
}

// ---- where the logs are ----

/** Reads the journal: what has not reached the server, per group. */
@InternalTimbereyeApi
public fun FrontEngine.refreshUploads(): UploadSummary {
    val journal = journal ?: return uploads
    val groups = LinkedHashMap<String, UploadSummary.Group>()
    var scans = 0
    for (m in journal.scans()) {
        val hasData = m.items.isNotEmpty() || m.observations.isNotEmpty() || m.images.isNotEmpty()
        if (!hasData || !(m.state == ScanState.CAPTURED || m.state == ScanState.SYNCING)) continue
        // Made in test mode and kept: in its own section, never waiting to upload.
        if (isKeptInTestMode(m.clientId)) continue
        scans++
        val local = m.scan.groupRef?.localId ?: "-"
        val r = store?.get(local)
        val g = groups.getOrPut(local) {
            val kind = r?.let { it.kind.ifEmpty { it.serverKind ?: "" } } ?: (m.scan.groupRef?.kind ?: "")
            UploadSummary.Group(local, r?.groupId ?: m.scan.groupId, r?.name ?: r?.serverName, r?.let { it.externalRef.ifEmpty { null } ?: it.serverRef }, GroupKind(kind), 0, 0)
        }
        val photo = m.scan.method == ScanMethod.PHOTO_COUNT
        groups[local] = g.copy(logs = g.logs + if (photo) 0 else m.items.size + m.observations.size, photos = g.photos + if (photo) m.images.size else 0)
    }
    // Photos and weights waiting in the groups' outboxes (not scans; GroupOutbox.kt).
    var extras = 0
    for ((local, f) in outbox?.all().orEmpty().toSortedMap()) {
        val photos = f.waitingPhotos
        val weights = f.waitingWeights
        if (photos + weights == 0 || isGroupKeptInTestMode(local)) continue
        extras += photos + weights
        val r = store?.get(local)
        val g = groups.getOrPut(local) {
            UploadSummary.Group(local, r?.groupId, r?.name ?: r?.serverName, r?.let { it.externalRef.ifEmpty { null } ?: it.serverRef }, GroupKind(r?.let { it.kind.ifEmpty { it.serverKind ?: "" } } ?: ""), 0, 0)
        }
        groups[local] = g.copy(photos = g.photos + photos, weights = g.weights + weights)
    }
    val list = groups.values.toList()
    val problem = if (deviceSignInRefused) TimbereyeProblem.SignedOut else credentialProblem
    val uploading = isUploading || outboxSending != null
    val summary = UploadSummary(list.sumOf { it.logs }, scans, list, uploading, if (scans + extras == 0) null else problem, extras, testModeGroups())
    if (summary != uploads) {
        uploads = summary
        bumpFront()
    }
    return summary
}

// ---- what the credential may do ----

/** What the configured credential may do (CredentialRights). */
@InternalTimbereyeApi
public val FrontEngine.credentialRights: CredentialRights
    get() = rights.let { CredentialRights(it.specWrite, it.fromServer == true, it.remainingToday, GroupProduct.of(it.products)) }

/**
 * Reads what the credential may do (`GET /account`, `key`) so the scanner shows only what will work: no "Change"
 * with `spec: read`. Offline, the last answer (or what a 403 taught) stands.
 */
@InternalTimbereyeApi
public fun FrontEngine.refreshKeyRights(): CredentialRights {
    val api = api ?: return credentialRights
    val key = try {
        api.getKeyRights()
    } catch (_: TimbereyeApiException) {
        null
    } ?: return credentialRights
    val lumber = key.lumber
    val products = if (lumber == null) emptyList() else listOf("lumber", "panel").filter { lumber.allows(it) }
    val r = rights.copy(specWrite = key.spec == "write", fromServer = true, remainingToday = key.remainingToday, products = products)
    if (r != rights) {
        setRights(r)
        changed()
    }
    return credentialRights
}

// ---- final values (display only) ----

/**
 * Asks the server for the final values of this phone's uploaded logs (`GET /scans/{id}/items`): only measured
 * logs (tag scale, AR scale) of scans on the server that still have a log without a final value, each past its
 * wait (30 s for the first 10 minutes after the upload, then doubling to 30 min) unless [force] (a scanner appearing). Never changes the journal: the values
 * are kept beside it in `Groups/finals.json`, for display.
 */
@InternalTimbereyeApi
public fun FrontEngine.refreshFinals(force: Boolean = false) {
    val api = api ?: return
    val journal = journal ?: return
    val now = clock()
    var all = finals
    var changedAny = false
    for (m in journal.scans()) {
        val serverId = m.sync.serverScanId ?: continue
        if (!(m.state == ScanState.SYNCED || m.state == ScanState.REFINED)) continue
        if (!(m.scan.method == ScanMethod.QR_SCALE || m.scan.method == ScanMethod.AR_SCALE) || m.items.isEmpty()) continue
        val known = all[m.clientId].orEmpty()
        if (m.items.all { known[it.clientId] != null }) continue
        val check = synchronized(finalsChecks) { finalsChecks[m.clientId] } ?: FinalsCheck()
        if (!force && check.nextAtMillis != null && check.nextAtMillis > now) continue
        val byClient = HashMap(known)
        val clientByServer = m.sync.itemServerIds.entries.associate { (client, server) -> server to client }
        var after: String? = null
        var ok = true
        do {
            val page = try {
                api.listScanItems(serverId, 100, after)
            } catch (_: TimbereyeApiException) {
                ok = false
                break
            }
            for (item in page.data) {
                if (!item.final) continue
                val client = item.clientId ?: clientByServer[item.itemId] ?: continue
                val x = item.measurement ?: continue
                byClient[client] = LogFinal(x.effectiveShortM, x.effectiveLongM, x.stage == "server_refined", x.perimeter, x.diameterLines, if (item.status == "removed") true else null)
            }
            after = if (page.hasMore) page.data.lastOrNull()?.itemId else null
        } while (after != null)
        if (byClient != known) {
            all = all + (m.clientId to byClient.toMap())
            changedAny = true
        }
        val delay = FinalsCheck.nextDelayMillis(check.delayMillis, m.sync.submittedAtMillis, now)
        synchronized(finalsChecks) { finalsChecks[m.clientId] = FinalsCheck(now + if (ok) delay else 60_000L, delay) }
    }
    if (changedAny) {
        finals = all
        runCatching {
            val dir = File(baseDirectory, "Groups").also { it.mkdirs() }
            val temp = File(dir, "finals.json.tmp-${UUID.randomUUID()}")
            temp.writeText(Json.write(LogFinal.tree(all)))
            if (!temp.renameTo(File(dir, "finals.json"))) temp.delete()
        }
        changed()
    }
}
