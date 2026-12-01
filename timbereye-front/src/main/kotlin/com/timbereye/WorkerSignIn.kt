// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.api.TimbereyeApiException
import com.timbereye.json.IsoDates
import com.timbereye.json.Json
import java.net.URLDecoder

// A worker signs in once with an emailed code and stays signed in: the device sign-in (the Swift SDK,
// "Worker sign-in", mirrored). On the wire it behaves exactly like a publishable key, plus the list of open
// groups. Kept encrypted with an Android Keystore key in no-backup storage. It adds nothing that measures.

/** An organisation a worker may scan for. */
public data class Organisation(
    /** `acct_…`. */
    val id: String,
    val name: String,
)

/** A phone signed in as one person, for one organisation, in one mode (fixed at sign-in). The office can sign it out on the Team page. */
public class DeviceSignIn(
    /** `key_…`: what the office sees on the Team page and what scans record as their actor. */
    public val id: String,
    /** `te_live_ds_…` or `te_test_ds_…`. Never shown or logged. */
    public val secret: String,
    public val email: String,
    public val organisation: Organisation,
    /** Test mode: the organisation is trying Timbereye out; scans are practice, not billed, kept apart from live data. The app shows a quiet "Test mode" chip. */
    public val isTestMode: Boolean,
    public val baseUrl: String,
) {
    /** Who the logs scanned with it belong to: the organisation and the mode. */
    internal val owner: CredentialOwner get() = CredentialOwner(if (isTestMode) "test" else "live", organisation.id, organisation.name)

    /** The JSON kept on the phone (Swift's field names). */
    internal fun toJson(): String = Json.writeCompact(
        mapOf(
            "id" to id, "secret" to secret, "email" to email, "organisation" to mapOf("id" to organisation.id, "name" to organisation.name),
            "isTestMode" to isTestMode, "baseURL" to baseUrl,
        ),
    )

    override fun equals(other: Any?): Boolean = other is DeviceSignIn && other.id == id && other.secret == secret && other.email == email &&
        other.organisation == organisation && other.isTestMode == isTestMode && other.baseUrl == baseUrl

    override fun hashCode(): Int = listOf(id, email, organisation, isTestMode, baseUrl).hashCode()

    /** Never prints the secret. */
    override fun toString(): String = "DeviceSignIn(id=$id, organisation=${organisation.name}, isTestMode=$isTestMode)"

    internal companion object {
        fun isDeviceSignIn(secret: String): Boolean = (secret.startsWith("te_live_ds_") || secret.startsWith("te_test_ds_")) && secret.length > 20 && !secret.contains(' ')

        fun fromJson(text: String): DeviceSignIn? = runCatching {
            val m = Json.parse(text) as Map<*, *>
            val o = m["organisation"] as Map<*, *>
            DeviceSignIn(
                m["id"] as String, m["secret"] as String, m["email"] as? String ?: "", Organisation(o["id"] as String, o["name"] as? String ?: ""),
                m["isTestMode"] as? Boolean ?: false, m["baseURL"] as String,
            )
        }.getOrNull()?.takeIf { isDeviceSignIn(it.secret) }
    }
}

/** The answer to a code: signed in, or a choice of organisation. */
public sealed class SignInStep {
    public data class SignedIn(val signIn: DeviceSignIn) : SignInStep()

    /** The person may scan for several organisations: show them, pass the chosen one to `Timbereye.chooseOrganisation`. */
    public data class ChooseOrganisation(val organisations: List<Organisation>, val choice: SignInChoice) : SignInStep()

    /**
     * The email belongs to no organisation (only when the app asked with `offerNewOrganisation`): the invitations waiting
     * for it, or the way to start one with `Timbereye.startOrganisation`.
     */
    public data class NoOrganisation(val none: NewOrganisationOffer) : SignInStep()
}

/** An email that belongs to no organisation yet, after its code was checked. */
public class NewOrganisationOffer @InternalTimbereyeApi public constructor(
    public val email: String,
    /** Invitations waiting for the email, newest first. When there are any, nothing else is offered: the invitation wins. */
    public val invitations: List<Invitation>,
    internal val token: String?,
) {
    /** An organisation that invited this email. The invitation is accepted from its email, on the website. */
    public data class Invitation(val organisation: Organisation, val role: String)

    /** A new organisation may be started here (no invitation waiting, and sign-up is open to the email). */
    public val canStartOrganisation: Boolean get() = token != null

    override fun equals(other: Any?): Boolean = other is NewOrganisationOffer && other.email == email && other.invitations == invitations && other.token == token
    override fun hashCode(): Int = (email.hashCode() * 31 + invitations.hashCode()) * 31 + (token?.hashCode() ?: 0)
    override fun toString(): String = "NewOrganisationOffer(invitations=${invitations.map { it.organisation.id }}, canStart=$canStartOrganisation)"
}

/** Opaque: what the chooser needs to finish signing in. Good for 10 minutes. */
public class SignInChoice @InternalTimbereyeApi public constructor(internal val token: String, internal val email: String) {
    override fun toString(): String = "SignInChoice"
}

/** Why signing in did not work, in one line for the worker ([message]). */
public sealed class SignInProblem(
    /** The line the worker reads. */
    override val message: String,
) : Exception(message) {
    /** The code is wrong or too old (also an expired organisation choice). */
    public object WrongCode : SignInProblem("That code did not work. It may be mistyped or more than 10 minutes old. Check the newest email, or send a new code.")

    /** No organisation added this email. */
    public object NotOnATeam : SignInProblem("This email is not set up to scan yet. Ask whoever runs Timbereye at your company to add it under Team › Scanners.")

    /** The server refused this email or phone for another reason (403). */
    public object NotAllowed : SignInProblem("This email cannot sign in to the app. Ask whoever runs Timbereye at your company.")

    /** Too many codes or tries in a short time. */
    public object TooManyTries : SignInProblem("Too many tries. Wait a minute, then try again.")

    /** The server cannot send email here. */
    public object EmailUnavailable : SignInProblem("Sign-in emails are not working right now. Try again later, or ask whoever runs Timbereye at your company.")

    /** The phone is offline: no Wi-Fi or mobile data (airplane mode, no route). */
    public object NoSignal : SignInProblem("No signal. Move to signal and try again.")

    /**
     * The phone is online but the server did not answer: its name was not found, it refused the connection, the secure
     * connection failed, or it timed out. [host] is the server's address. Not "no signal": Wi-Fi with a failing server is online.
     */
    public data class ServerUnreachable(val host: String, val reason: ServerUnreachableReason) :
        SignInProblem("Can't reach the Timbereye server ($host). Your phone is online; the server did not answer. Try again in a moment.")

    /** The server answered with an error (5xx) or with something that is not a Timbereye answer (404, an HTML page); [status] null when unreadable. */
    public data class ServerError(val host: String, val status: Int?) : SignInProblem(
        if (status != null && status >= 500) "The Timbereye server ($host) has a problem right now. Try again in a few minutes."
        else "The server at $host did not answer like a Timbereye server. Check the server address.",
    )

    /** The address does not look like an email. */
    public object NotAnEmail : SignInProblem("Type your email, like name@example.com.")

    /** Starting an organisation: a name is missing, or the organisation's name is shorter than 2 characters. */
    public object NamesNeeded : SignInProblem("Type your name, and an organisation name of at least 2 characters.")

    /** Starting an organisation: an organisation invited this email meanwhile. Open the invitation email. */
    public object InvitationWaiting : SignInProblem("An organisation has invited this email. Open the invitation email to join it.")

    /** The link in the email was used already, expired, or needs a second factor: type the code instead. */
    public object LinkDidNotWork : SignInProblem("That link did not work. Type the code from the email instead.")

    /**
     * Logs saved under another sign-in (another organisation or mode, or a linked group) are still on this
     * phone; signing in here would send them to the wrong place. They upload when that sign-in is back.
     */
    public class LogsFromAnotherSignIn(public val organisation: String, public val logs: Int) : SignInProblem(
        "${if (logs == 1) "1 log" else "$logs logs"} from $organisation ${if (logs == 1) "is" else "are"} still on this phone. " +
            "Sign in to $organisation so ${if (logs == 1) "it uploads" else "they upload"} first.",
    ) {
        override fun equals(other: Any?): Boolean = other is LogsFromAnotherSignIn && other.organisation == organisation && other.logs == logs
        override fun hashCode(): Int = organisation.hashCode() * 31 + logs
    }

    /** Anything else; [detail] is for the developer, the worker reads "Something went wrong. Try again." */
    public class Other(public val detail: String) : SignInProblem("Something went wrong. Try again.")

    internal companion object {
        /** The worker's line for an error of the sign-in calls. [host] names the server; [isOnline] is the phone's network, null when not known. */
        fun from(e: Throwable, host: String = "the server", isOnline: Boolean? = null): SignInProblem = when (e) {
            is SignInProblem -> e
            is TimbereyeApiException.Api -> when {
                e.status == 401 -> WrongCode
                e.status == 403 && e.code == "not_a_member" -> NotOnATeam
                e.status == 409 && e.code == "invitation_pending" -> InvitationWaiting
                e.status == 403 -> NotAllowed
                e.status == 429 -> TooManyTries
                e.status == 503 && e.code == "email_unavailable" -> EmailUnavailable
                e.status == 400 -> NotAnEmail
                // A JSON error with a Timbereye code is a Timbereye answer; anything else (404, HTML, a 5xx) is the server's problem.
                else -> ServerError(host, e.status)
            }
            is TimbereyeApiException.BadResponse -> ServerError(host, null)
            is TimbereyeApiException.Connection -> when (val f = ConnectionFailure.classify(e.cause, isOnline)) {
                ConnectionFailure.Offline -> NoSignal
                is ConnectionFailure.Unreachable -> ServerUnreachable(host, f.reason)
            }
            else -> Other(e.message ?: e.javaClass.simpleName)
        }
    }
}

/** Why an online phone could not reach the server. For the developer (shown in debug builds); the worker reads one line for all of them. */
public enum class ServerUnreachableReason(public val detail: String) {
    /** The server's name was not found (DNS). */
    NotFound("server name not found"),

    /** Nothing answers at that address and port (connection refused). */
    Refused("connection refused"),

    /** The secure connection failed (certificate, TLS, or plain http where only https is allowed). */
    SecureConnection("secure connection failed"),

    /** The server did not answer in time. */
    TimedOut("timed out"),
    Other("no answer"),
}

/** A request that got no answer: the phone is offline, or it is online and the server could not be reached. */
public sealed class ConnectionFailure {
    public object Offline : ConnectionFailure()
    public data class Unreachable(val reason: ServerUnreachableReason) : ConnectionFailure()

    public companion object {
        /**
         * The phone's network ([isOnline], from the platform's connectivity manager) wins when it says offline; otherwise the
         * network error decides. An unknown host while the network says online is the server's name, not "no signal".
         */
        public fun classify(cause: Throwable?, isOnline: Boolean?): ConnectionFailure {
            if (isOnline == false) return Offline
            var c: Throwable? = cause
            while (c is TimbereyeApiException && c.cause != null && c.cause !== c) c = c.cause
            return when (c) {
                is java.net.UnknownHostException -> if (isOnline == true) Unreachable(ServerUnreachableReason.NotFound) else Offline
                is java.net.NoRouteToHostException -> Offline
                is java.net.ConnectException -> Unreachable(ServerUnreachableReason.Refused)
                is javax.net.ssl.SSLException -> Unreachable(ServerUnreachableReason.SecureConnection)
                is java.net.SocketTimeoutException -> Unreachable(ServerUnreachableReason.TimedOut)
                // No recognisable cause: the network decides; unknown counts as no signal, as before.
                else -> if (isOnline == null) Offline else Unreachable(ServerUnreachableReason.Other)
            }
        }
    }
}

/** The worker asked to sign out while logs are still on the phone. Nothing was changed. */
public class SignOutRefused(public val logs: Int) : Exception() {
    override val message: String
        get() = "${if (logs == 1) "1 log is" else "$logs logs are"} still on this phone. Get signal so ${if (logs == 1) "it uploads" else "they upload"}, then sign out."
}

/** A group waiting to be scanned, as the list shows it: never its figures. */
public data class OpenGroup(
    /** `grp_…`; open it with `TimbereyeScanner(groupId = …)`. */
    val id: String,
    val name: String?,
    val reference: String?,
    val kind: GroupKind,
    /** Logs the group holds on the server. */
    val logCount: Int,
    val spec: LogSpec = LogSpec(),
    val updatedAtMillis: Long? = null,
    /** The logs' volume as the server has it (`volume.m3`, JAS); null from an older server. */
    val volumeM3: Double? = null,
    /** What the Timbereye apps scan into the group (the server's `holds`); null when nobody chose yet. */
    val product: GroupProduct? = null,
) {
    /** The name, else the reference, else "Group". */
    val title: String get() = name ?: reference ?: "Group"
}

/** One page of open groups, newest first, and when it was fetched. */
public data class OpenGroupsPage(
    val groups: List<OpenGroup>,
    val hasMore: Boolean = false,
    /** Pass to `openGroups(after = …)` for the next page. */
    val nextCursor: String? = null,
    /** When the server answered. */
    val fetchedAtMillis: Long,
) {
    internal fun toJson(): String = Json.write(
        mapOf(
            "groups" to groups.map {
                mapOf(
                    "id" to it.id, "name" to it.name, "reference" to it.reference, "kind" to it.kind.raw, "log_count" to it.logCount.toLong(),
                    "spec" to GroupRecord.specTree(it.spec), "updated_at" to it.updatedAtMillis?.let(IsoDates::format),
                    "volume_m3" to it.volumeM3, "product" to it.product?.api,
                )
            },
            "has_more" to hasMore, "next_cursor" to nextCursor, "fetched_at" to IsoDates.format(fetchedAtMillis),
        ),
    )

    internal companion object {
        fun fromJson(text: String): OpenGroupsPage? = runCatching {
            val m = Json.parse(text) as Map<*, *>
            OpenGroupsPage(
                (m["groups"] as List<*>).map { v ->
                    val g = v as Map<*, *>
                    OpenGroup(
                        g["id"] as String, g["name"] as? String, g["reference"] as? String, GroupKind(g["kind"] as? String ?: ""),
                        (g["log_count"] as? Number)?.toInt() ?: 0, GroupRecord.spec(g["spec"]) ?: LogSpec(), (g["updated_at"] as? String)?.let(IsoDates::parse),
                        (g["volume_m3"] as? Number)?.toDouble(), GroupProduct.fromApi(g["product"] as? String),
                    )
                },
                m["has_more"] as? Boolean ?: false, m["next_cursor"] as? String, IsoDates.parse(m["fetched_at"] as String)!!,
            )
        }.getOrNull()
    }
}

/** Why the list could not be fetched. */
public sealed class OpenGroupsProblem(message: String) : Exception(message) {
    public object NoSignal : OpenGroupsProblem("No signal")

    /** The phone is online but the server did not answer (see [SignInProblem.ServerUnreachable]). */
    public data class ServerUnreachable(val host: String, val reason: ServerUnreachableReason) : OpenGroupsProblem("Can't reach $host")

    /** The server answered with an error or not like a Timbereye server. */
    public data class ServerError(val host: String, val status: Int?) : OpenGroupsProblem("Server error at $host")

    /** The device sign-in was refused (signed out by the office, or the person removed). */
    public object SignedOut : OpenGroupsProblem("Signed out")

    /** A test sign-in of an organisation that has turned live mode on: sign in again (once nothing is on the phone) to scan live. Uploads keep working. */
    public object OrganisationNowLive : OpenGroupsProblem("Your organisation is live now")

    public object NotSignedIn : OpenGroupsProblem("Not signed in")

    public class Other(public val detail: String) : OpenGroupsProblem(detail)
}

/** Where the logs on this phone are, for one persistent status line and per-group markers. */
public data class UploadSummary(
    /** Logs on this phone that have not reached the server. */
    val logsOnPhone: Int = 0,
    /** Scans with anything not uploaded (logs or photos): signing out or switching sign-in waits for 0. */
    val scansOnPhone: Int = 0,
    val groups: List<Group> = emptyList(),
    /** An upload is running now. */
    val isUploading: Boolean = false,
    /** Something only a person can fix (signed out, live mode off, daily limit), or null. */
    val problem: TimbereyeProblem? = null,
    /** Group photos and weights entered on this phone and not uploaded yet (they are not scans). */
    val extrasOnPhone: Int = 0,
    /**
     * What this phone made in test mode and kept when the worker signed in again after the organisation went live
     * ([signInAgainKeepingTestScans]): shown in its own section, never uploaded, removed only when the worker asks
     * ([removeTestModeScans]). Not counted in anything above.
     */
    val madeInTestMode: List<Group> = emptyList(),
) {
    /** One group with something still on the phone. */
    public data class Group(
        /** The device-local group id. */
        val id: String,
        /** `grp_…` once the server has it (always, for a group opened by id). */
        val groupId: String?,
        val name: String?,
        val reference: String?,
        val kind: GroupKind,
        /** Logs (measured or counted) not uploaded yet. */
        val logs: Int,
        /** Photos not uploaded yet (photo count, and photos added to the group). */
        val photos: Int,
        /** A weighbridge ticket entered on this phone and not sent yet (0 or 1). */
        val weights: Int = 0,
    ) {
        val title: String get() = name ?: reference ?: "Group"
    }

    /** Nothing is waiting: no scan, no photo, no weight. Signing out or switching sign-in waits for this. */
    val isEverythingUploaded: Boolean get() = scansOnPhone == 0 && extrasOnPhone == 0

    /** Logs (and photos) still on this phone for the group with this id. */
    public fun logsOnPhone(groupId: String): Int = groups.filter { it.groupId == groupId }.sumOf { it.logs + it.photos }

    /** The status line: "Everything uploaded", "Uploading 8 logs", "8 logs on this phone, waiting for signal". */
    val title: String
        get() {
            if (isEverythingUploaded) return "Everything uploaded"
            val photos = groups.sumOf { it.photos }
            if (logsOnPhone == 0 && photos == 0) return if (isUploading) "Uploading the weight" else "The weight is on this phone, waiting for signal"
            val n = if (logsOnPhone > 0) logsOnPhone else photos
            val what = if (logsOnPhone > 0) (if (n == 1) "1 log" else "$n logs") else (if (n == 1) "1 photo" else "$n photos")
            return if (isUploading) "Uploading $what" else "$what on this phone, waiting for signal"
        }
}

/** What the configured credential may do, read up front from `GET /account` (`key`). Null: not known yet (assumed allowed; a refusal still teaches it). */
public data class CredentialRights(
    /** The worker may change a group's species, length and grade (`spec: write`). */
    val canChangeSpec: Boolean?,
    /** The values came from the server's answer, not only from a refusal. */
    val isFromServer: Boolean,
    /** What is left of today's caps, when the server said. */
    val remainingToday: Map<String, Int>?,
    /** What this organisation's phones may hold in a group: logs always, lumber bundles and panel units when `GET /account` `lumber` allows them. */
    val products: List<GroupProduct> = listOf(GroupProduct.Logs),
)

/** Whose logs are on the phone: the credential they will upload with (`credential-owner.json`). */
internal data class CredentialOwner(
    /** `live` or `test` (a device sign-in), `capture_token`, `publishable`. */
    val kind: String,
    val organisationId: String? = null,
    val organisationName: String? = null,
) {
    val displayName: String
        get() = organisationName?.let { if (kind == "test") "$it (test)" else it } ?: if (kind == "capture_token") "the linked group" else "the app's key"

    /** The same organisation and mode (a renamed organisation is the same one). */
    fun sameAs(o: CredentialOwner): Boolean = kind == o.kind && organisationId == o.organisationId

    fun toJson(): String = Json.write(mapOf("kind" to kind, "organisation_id" to organisationId, "organisation_name" to organisationName))

    companion object {
        fun fromJson(text: String): CredentialOwner? = runCatching {
            val m = Json.parse(text) as Map<*, *>
            CredentialOwner(m["kind"] as String, m["organisation_id"] as? String, m["organisation_name"] as? String)
        }.getOrNull()
    }
}

/** Where the device sign-in is kept: an Android Keystore-encrypted file on a phone, memory in tests. */
@InternalTimbereyeApi
public interface SecretStore {
    public fun load(): ByteArray?
    public fun save(data: ByteArray)
    public fun delete()
}

@InternalTimbereyeApi
public class MemorySecretStore : SecretStore {
    @Volatile
    private var data: ByteArray? = null
    override fun load(): ByteArray? = data
    override fun save(data: ByteArray) { this.data = data }
    override fun delete() { data = null }
}

/**
 * The sign-in email's link, `<scheme>://signed-in#access_token=…&refresh_token=…&expires_in=…&token_type=bearer`
 * (the kernel's sign-in fragment; a query is read the same way). Strings, so it is parsed the same on the JVM.
 */
@InternalTimbereyeApi
public object EmailLink {
    /** The app was opened from the sign-in email's link (the host is `signed-in`). */
    public fun isSignInLink(link: String): Boolean {
        val rest = link.substringAfter("://", "")
        if (rest.isEmpty() || !link.substringBefore("://").matches(Regex("[A-Za-z][A-Za-z0-9+.-]*"))) return false
        return rest.takeWhile { it != '/' && it != '?' && it != '#' }.equals("signed-in", ignoreCase = true)
    }

    /** The fragment's fields (else the query's), percent-decoded. */
    public fun fields(link: String): Map<String, String> {
        val raw = when {
            link.contains('#') -> link.substringAfter('#')
            link.contains('?') -> link.substringAfter('?')
            else -> ""
        }
        val out = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val key = decode(pair.substringBefore('='))
            out[key] = if (pair.contains('=')) decode(pair.substringAfter('=')) else ""
        }
        return out
    }

    private fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
