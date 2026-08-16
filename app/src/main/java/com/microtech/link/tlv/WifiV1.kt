package com.microtech.link.tlv

import com.microtech.link.LinkException

enum class WifiSecurity(val value: Int) {
    OPEN(1),
    PERSONAL(2),
    UNSUPPORTED(3),
    ;

    companion object {
        fun fromValue(value: Long): WifiSecurity =
            entries.firstOrNull { it.value.toLong() == value }
                ?: throw LinkException.Protocol("unknown WifiSecurity value $value")
    }
}

enum class WifiState(val value: Int) {
    UNAVAILABLE(1),
    IDLE(2),
    SCANNING(3),
    CONNECTING(4),
    OBTAINING_IP(5),
    CONNECTED(6),
    RETRY_WAIT(7),
    SUSPENDED(8),
    ;

    companion object {
        fun fromValue(value: Long): WifiState =
            entries.firstOrNull { it.value.toLong() == value }
                ?: throw LinkException.Protocol("unknown WifiState value $value")
    }
}

enum class WifiFailure(val value: Int) {
    NONE(1),
    AUTHENTICATION(2),
    AP_NOT_FOUND(3),
    ASSOCIATION_TIMEOUT(4),
    DHCP_TIMEOUT(5),
    LINK_LOST(6),
    RADIO(7),
    STORAGE(8),
    INTERNAL(9),
    ;

    companion object {
        fun fromValue(value: Long): WifiFailure =
            entries.firstOrNull { it.value.toLong() == value }
                ?: throw LinkException.Protocol("unknown WifiFailure value $value")
    }
}

data class WifiCredentials(
    val ssid: ByteArray,
    val password: ByteArray,
    val security: WifiSecurity,
) {
    companion object {
        const val MAX_BYTES = 128

        fun encode(value: WifiCredentials): ByteArray {
            TlvCodec.requireLength(value.ssid, 1, 32, "ssid")
            TlvCodec.requireLength(value.password, 0, 64, "password")
            validatePasswordRule(value.security, value.password)
            return TlvBuilder(MAX_BYTES)
                .apply {
                    bytes(1, value.ssid)
                    bytes(2, value.password)
                    enum(3, value.security.value)
                }
                .build()
        }

        fun decode(data: ByteArray): WifiCredentials = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): WifiCredentials {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            var password: ByteArray? = null
            try {
                password = CoreTlv.bytes(CoreTlv.singular(fields, 2), "password")!!
                val value = WifiCredentials(
                    ssid = CoreTlv.bytes(CoreTlv.singular(fields, 1), "ssid")!!,
                    password = password,
                    security = WifiSecurity.fromValue(CoreTlv.uInt(CoreTlv.singular(fields, 3), "security")!!),
                )
                encode(value)
                return value
            } catch (error: Throwable) {
                /* No write-only password copy may survive a failed decode,
                 * including duplicates rejected inside singular(). */
                password?.fill(0)
                for (field in fields) {
                    (field.value as? TlvValue.LengthDelimited)?.bytes?.fill(0)
                }
                throw error
            }
        }

        private fun validatePasswordRule(security: WifiSecurity, password: ByteArray) {
            when (security) {
                WifiSecurity.OPEN -> {
                    if (password.isNotEmpty()) {
                        throw LinkException.InvalidCredentials("open credentials require an empty password")
                    }
                }

                WifiSecurity.PERSONAL -> {
                    if (password.isEmpty()) {
                        throw LinkException.InvalidCredentials("personal credentials require a nonempty password")
                    }
                }

                WifiSecurity.UNSUPPORTED -> {
                    throw LinkException.InvalidCredentials("unsupported credential security is rejected")
                }
            }
        }
    }
}

data class WifiNetwork(
    val ssid: ByteArray,
    val rssi: Int,
    val channel: Int,
    val security: WifiSecurity,
    val saved: Boolean,
) {
    companion object {
        const val MAX_BYTES = 64

        fun encode(value: WifiNetwork): ByteArray {
            TlvCodec.requireLength(value.ssid, 1, 32, "ssid")
            TlvCodec.requireRange(value.rssi.toLong(), -127, 20, "rssi")
            TlvCodec.requireRange(value.channel.toLong(), 1, 14, "channel")
            return TlvBuilder(MAX_BYTES)
                .apply {
                    bytes(1, value.ssid)
                    sint(2, value.rssi.toLong())
                    uint(3, value.channel.toLong())
                    enum(4, value.security.value)
                    bool(5, value.saved)
                }
                .build()
        }

        fun decode(data: ByteArray): WifiNetwork = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): WifiNetwork {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            val value = WifiNetwork(
                ssid = CoreTlv.bytes(CoreTlv.singular(fields, 1), "ssid")!!,
                rssi = CoreTlv.sIntRange(CoreTlv.singular(fields, 2), "rssi", -127, 20),
                channel = CoreTlv.uIntRange(CoreTlv.singular(fields, 3), "channel", 1, 14),
                security = WifiSecurity.fromValue(CoreTlv.uInt(CoreTlv.singular(fields, 4), "security")!!),
                saved = CoreTlv.bool(CoreTlv.singular(fields, 5), "saved")!!,
            )
            encode(value)
            return value
        }
    }
}

data class WifiStatus(
    val generation: Long,
    val state: WifiState,
    val failure: WifiFailure,
    val ssid: ByteArray?,
    val hasIpv4: Boolean,
    val savedProfile: Boolean,
    val profilePersisted: Boolean,
    val autoConnect: Boolean,
    val manualHold: Boolean,
    val profileRevision: Long,
    val appliedClientSyncId: Long?,
) {
    companion object {
        const val MAX_BYTES = 256

        fun encode(value: WifiStatus): ByteArray {
            TlvCodec.requireNonzero(value.generation, "generation")
            TlvCodec.requireNonzero(value.profileRevision, "profile_revision")
            value.ssid?.let { TlvCodec.requireLength(it, 0, 32, "ssid") }
            value.appliedClientSyncId?.let { TlvCodec.requireNonzero(it, "applied_client_sync_id") }
            val builder = TlvBuilder(MAX_BYTES)
            builder.fixed64(1, value.generation)
            builder.enum(2, value.state.value)
            builder.enum(3, value.failure.value)
            value.ssid?.let { builder.bytes(4, it) }
            builder.bool(5, value.hasIpv4)
            builder.bool(6, value.savedProfile)
            builder.bool(7, value.profilePersisted)
            builder.bool(8, value.autoConnect)
            builder.bool(9, value.manualHold)
            builder.fixed64(10, value.profileRevision)
            value.appliedClientSyncId?.let { builder.fixed64(11, it) }
            return builder.build()
        }

        fun decode(data: ByteArray): WifiStatus {
            val fields = decodeTlv(data, MAX_BYTES)
            val ssid = CoreTlv.bytes(CoreTlv.singular(fields, 4), "ssid", required = false)
            ssid?.let { TlvCodec.requireLength(it, 0, 32, "ssid") }
            val appliedClientSyncId = CoreTlv.fixed64(
                CoreTlv.singular(fields, 11), "applied_client_sync_id", required = false,
            )
            appliedClientSyncId?.let { TlvCodec.requireNonzero(it, "applied_client_sync_id") }
            val value = WifiStatus(
                generation = CoreTlv.fixed64(CoreTlv.singular(fields, 1), "generation")!!,
                state = WifiState.fromValue(CoreTlv.uInt(CoreTlv.singular(fields, 2), "state")!!),
                failure = WifiFailure.fromValue(CoreTlv.uInt(CoreTlv.singular(fields, 3), "failure")!!),
                ssid = ssid,
                hasIpv4 = CoreTlv.bool(CoreTlv.singular(fields, 5), "has_ipv4")!!,
                savedProfile = CoreTlv.bool(CoreTlv.singular(fields, 6), "saved_profile")!!,
                profilePersisted = CoreTlv.bool(CoreTlv.singular(fields, 7), "profile_persisted")!!,
                autoConnect = CoreTlv.bool(CoreTlv.singular(fields, 8), "auto_connect")!!,
                manualHold = CoreTlv.bool(CoreTlv.singular(fields, 9), "manual_hold")!!,
                profileRevision = CoreTlv.fixed64(CoreTlv.singular(fields, 10), "profile_revision")!!,
                appliedClientSyncId = appliedClientSyncId,
            )
            encode(value)
            return value
        }
    }
}

data class StartScanRequest(val forceRefresh: Boolean) {
    companion object {
        const val MAX_BYTES = 8

        fun encode(value: StartScanRequest): ByteArray =
            TlvBuilder(MAX_BYTES).bool(1, value.forceRefresh).build()

        fun decode(data: ByteArray): StartScanRequest {
            val fields = decodeTlv(data, MAX_BYTES)
            return StartScanRequest(
                forceRefresh = CoreTlv.bool(
                    CoreTlv.singular(fields, 1), "force_refresh", required = false,
                ) ?: false,
            )
        }
    }
}

data class GetScanResultsRequest(
    val generation: Long,
    val page: Int,
) {
    companion object {
        const val MAX_BYTES = 32

        fun encode(value: GetScanResultsRequest): ByteArray {
            TlvCodec.requireNonzero(value.generation, "generation")
            TlvCodec.requireRange(value.page.toLong(), 0, 31, "page")
            return TlvBuilder(MAX_BYTES)
                .apply {
                    fixed64(1, value.generation)
                    uint(2, value.page.toLong())
                }
                .build()
        }

        fun decode(data: ByteArray): GetScanResultsRequest {
            val fields = decodeTlv(data, MAX_BYTES)
            val value = GetScanResultsRequest(
                generation = CoreTlv.fixed64(CoreTlv.singular(fields, 1), "generation")!!,
                page = CoreTlv.uIntRange(CoreTlv.singular(fields, 2), "page", 0, 31),
            )
            encode(value)
            return value
        }
    }
}

data class ScanResults(
    val generation: Long,
    val page: Int,
    val networks: List<WifiNetwork>,
    val hasMore: Boolean,
    val truncated: Boolean,
) {
    companion object {
        const val MAX_BYTES = 768

        fun encode(value: ScanResults): ByteArray {
            TlvCodec.requireNonzero(value.generation, "generation")
            TlvCodec.requireRange(value.page.toLong(), 0, 31, "page")
            if (value.networks.size > 8) {
                throw LinkException.Protocol("scan results page exceeds 8 networks")
            }
            val builder = TlvBuilder(MAX_BYTES)
            builder.fixed64(1, value.generation)
            builder.uint(2, value.page.toLong())
            for (network in value.networks) {
                builder.message(3, WifiNetwork.encode(network))
            }
            builder.bool(4, value.hasMore)
            builder.bool(5, value.truncated)
            return builder.build()
        }

        fun decode(data: ByteArray): ScanResults = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): ScanResults {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            val networks = CoreTlv.repeated(fields, 3).map {
                WifiNetwork.decodeAt(it.bytes(), depth + 1)
            }
            if (networks.size > 8) {
                throw LinkException.Protocol("scan results page exceeds 8 networks")
            }
            val value = ScanResults(
                generation = CoreTlv.fixed64(CoreTlv.singular(fields, 1), "generation")!!,
                page = CoreTlv.uIntRange(CoreTlv.singular(fields, 2), "page", 0, 31),
                networks = networks,
                hasMore = CoreTlv.bool(CoreTlv.singular(fields, 4), "has_more")!!,
                truncated = CoreTlv.bool(CoreTlv.singular(fields, 5), "truncated")!!,
            )
            encode(value)
            return value
        }
    }
}

data class SetCredentialsRequest(
    val credentials: WifiCredentials,
    val clientSyncId: Long,
    val autoConnect: Boolean,
) {
    companion object {
        const val MAX_BYTES = 160

        fun encode(value: SetCredentialsRequest): ByteArray {
            TlvCodec.requireNonzero(value.clientSyncId, "client_sync_id")
            val nested = WifiCredentials.encode(value.credentials)
            return try {
                TlvBuilder(MAX_BYTES)
                    .apply {
                        message(1, nested)
                        fixed64(2, value.clientSyncId)
                        bool(3, value.autoConnect)
                    }
                    .build()
            } finally {
                /* The nested encoding carries the cleartext password copy. */
                nested.fill(0)
            }
        }

        fun decode(data: ByteArray): SetCredentialsRequest = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): SetCredentialsRequest {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            var credentials: WifiCredentials? = null
            try {
                credentials = WifiCredentials.decodeAt(
                    CoreTlv.bytes(CoreTlv.singular(fields, 1), "credentials")!!,
                    depth + 1,
                )
                val value = SetCredentialsRequest(
                    credentials = credentials,
                    clientSyncId = CoreTlv.fixed64(CoreTlv.singular(fields, 2), "client_sync_id")!!,
                    autoConnect = CoreTlv.bool(CoreTlv.singular(fields, 3), "auto_connect")!!,
                )
                encode(value)
                return value
            } catch (error: Throwable) {
                credentials?.password?.fill(0)
                throw error
            } finally {
                /* The outer payload holds a cleartext nested copy; the inner
                 * parser already made an independent password copy. */
                for (field in fields) {
                    (field.value as? TlvValue.LengthDelimited)?.bytes?.fill(0)
                }
            }
        }
    }
}

data class SetAutoConnectRequest(val enabled: Boolean) {
    companion object {
        const val MAX_BYTES = 8

        fun encode(value: SetAutoConnectRequest): ByteArray =
            TlvBuilder(MAX_BYTES).bool(1, value.enabled).build()

        fun decode(data: ByteArray): SetAutoConnectRequest {
            val fields = decodeTlv(data, MAX_BYTES)
            return SetAutoConnectRequest(
                enabled = CoreTlv.bool(CoreTlv.singular(fields, 1), "enabled")!!,
            )
        }
    }
}
