package com.microtech.link.tlv

import com.microtech.link.LinkException

enum class LinkError(val value: Int) {
    OK(1),
    MALFORMED_FRAME(2),
    UNSUPPORTED_VERSION(3),
    UNSUPPORTED_OPERATION(4),
    UNSUPPORTED_CAPABILITY(5),
    UNAUTHENTICATED(6),
    PERMISSION_DENIED(7),
    CONFIRMATION_REQUIRED(8),
    INVALID_ARGUMENT(9),
    BUSY(10),
    NOT_FOUND(11),
    RESOURCE_EXHAUSTED(12),
    CONFLICT(13),
    UNAVAILABLE(14),
    STORAGE(15),
    INTERNAL(16),
    ;

    companion object {
        fun fromValue(value: Long): LinkError =
            entries.firstOrNull { it.value.toLong() == value }
                ?: throw LinkException.Protocol("unknown LinkError value $value")
    }
}

enum class AuthorizationState(val value: Int) {
    UNAUTHORIZED(1),
    BOOTSTRAP_AUTHENTICATED(2),
    CONFIRMATION_PENDING(3),
    PREPARED(4),
    AUTHORIZED(5),
    ;

    companion object {
        fun fromValue(value: Long): AuthorizationState =
            entries.firstOrNull { it.value.toLong() == value }
                ?: throw LinkException.Protocol("unknown AuthorizationState value $value")
    }
}

enum class OperationState(val value: Int) {
    PENDING(1),
    RUNNING(2),
    SUCCEEDED(3),
    FAILED(4),
    CANCELED(5),
    ;

    companion object {
        fun fromValue(value: Long): OperationState =
            entries.firstOrNull { it.value.toLong() == value }
                ?: throw LinkException.Protocol("unknown OperationState value $value")
    }
}

internal object CoreTlv {
    fun singular(fields: List<TlvField>, id: Int): TlvValue? {
        val matches = fields.filter { it.id == id }
        if (matches.size > 1) {
            throw LinkException.Protocol("duplicate singular field $id")
        }
        return matches.firstOrNull()?.value
    }

    fun repeated(fields: List<TlvField>, id: Int): List<TlvValue> = fields.filter { it.id == id }.map { it.value }

    fun uInt(value: TlvValue?, what: String, required: Boolean = true): Long? {
        if (value == null) {
            if (required) throw LinkException.Protocol("missing required field $what")
            return null
        }
        if (value !is TlvValue.UInt) throw LinkException.Protocol("field $what has wrong wire type")
        return value.value
    }

    fun sInt(value: TlvValue?, what: String, required: Boolean = true): Long? {
        if (value == null) {
            if (required) throw LinkException.Protocol("missing required field $what")
            return null
        }
        if (value !is TlvValue.SInt) throw LinkException.Protocol("field $what has wrong wire type")
        return value.value
    }

    fun bool(value: TlvValue?, what: String, required: Boolean = true): Boolean? {
        val raw = uInt(value, what, required) ?: return null
        if (raw != 0L && raw != 1L) throw LinkException.Protocol("field $what must be 0 or 1")
        return raw == 1L
    }

    fun fixed64(value: TlvValue?, what: String, required: Boolean = true): Long? {
        if (value == null) {
            if (required) throw LinkException.Protocol("missing required field $what")
            return null
        }
        if (value !is TlvValue.Fixed64) throw LinkException.Protocol("field $what has wrong wire type")
        return value.value
    }

    fun bytes(value: TlvValue?, what: String, required: Boolean = true): ByteArray? {
        if (value == null) {
            if (required) throw LinkException.Protocol("missing required field $what")
            return null
        }
        if (value !is TlvValue.LengthDelimited) throw LinkException.Protocol("field $what has wrong wire type")
        return value.bytes
    }

    fun enumList(values: List<TlvValue>, what: String): List<Int> {
        val result = ArrayList<Int>(values.size)
        for (value in values) {
            if (value !is TlvValue.UInt) throw LinkException.Protocol("field $what has wrong wire type")
            val raw = value.value
            /* Reject values that cannot be narrowed to Int without wrapping:
             * a wrapped value would bypass the per-message bounds. */
            if (raw < 0 || raw > Int.MAX_VALUE.toLong()) {
                throw LinkException.Protocol("field $what exceeds the supported range")
            }
            result.add(raw.toInt())
        }
        return result
    }

    /** Narrow a required unsigned value to Int after validating the raw
     * schema range, so oversized wire values cannot wrap past the bounds. */
    fun uIntRange(value: TlvValue?, what: String, min: Long, max: Long): Int {
        val raw = uInt(value, what)!!
        if (raw < min || raw > max) {
            throw LinkException.Protocol("$what out of range [$min, $max]: $raw")
        }
        return raw.toInt()
    }

    /** Narrow a required signed value to Int after validating the raw
     * schema range. */
    fun sIntRange(value: TlvValue?, what: String, min: Long, max: Long): Int {
        val raw = sInt(value, what)!!
        if (raw < min || raw > max) {
            throw LinkException.Protocol("$what out of range [$min, $max]: $raw")
        }
        return raw.toInt()
    }

    fun validatePermissionList(values: List<Int>, what: String) {
        if (values.isEmpty()) {
            throw LinkException.Protocol("$what must not be empty")
        }
        var previous = 0
        for (value in values) {
            if (value < 1) throw LinkException.Protocol("$what contains a zero permission")
            if (value > 0xffff) throw LinkException.Protocol("$what exceeds uint16")
            if (value !in REGISTERED_PERMISSION_IDS) {
                throw LinkException.Protocol("$what contains an unregistered permission $value")
            }
            if (value <= previous) {
                throw LinkException.Protocol("$what must be unique and ascending")
            }
            previous = value
        }
    }

    /** Frozen permission registry (registry/permissions.yaml). */
    val REGISTERED_PERMISSION_IDS = setOf(
        0x0001, 0x0002, 0x0003,
        0x0101, 0x0102, 0x0103,
        0x0201, 0x0202,
        0x0301, 0x0302,
    )

    fun validateOperationSemantics(state: OperationState, error: LinkError) {
        when (state) {
            OperationState.PENDING, OperationState.RUNNING -> {
                if (error != LinkError.OK) {
                    throw LinkException.Protocol("non-terminal operation must carry error OK")
                }
            }

            OperationState.SUCCEEDED -> {
                if (error != LinkError.OK) {
                    throw LinkException.Protocol("succeeded operation must carry error OK")
                }
            }

            OperationState.FAILED -> {
                if (error == LinkError.OK) {
                    throw LinkException.Protocol("failed operation must carry a non-OK error")
                }
            }

            OperationState.CANCELED -> Unit
        }
    }

    fun validateManifestDomains(domains: List<DomainDescriptor>) {
        var previousDomain = -1
        for (domain in domains) {
            if (domain.domainId <= previousDomain) {
                throw LinkException.Protocol("manifest domains must be unique")
            }
            previousDomain = domain.domainId
            if (domain.methods.isEmpty()) {
                throw LinkException.Protocol("manifest domain ${domain.domainId} publishes no methods")
            }
            var previousMethod = -1
            for (method in domain.methods) {
                if (method.methodId <= previousMethod) {
                    throw LinkException.Protocol("manifest domain ${domain.domainId} has duplicate methods")
                }
                previousMethod = method.methodId
            }
        }
    }
}

data class ProtocolVersion(val major: Int, val minor: Int) {
    companion object {
        const val MAX_BYTES = 20

        fun encode(value: ProtocolVersion): ByteArray {
            TlvCodec.requireRange(value.major.toLong(), 0, 255, "protocol major")
            TlvCodec.requireRange(value.minor.toLong(), 0, 255, "protocol minor")
            return TlvBuilder(MAX_BYTES)
                .apply {
                    uint(1, value.major.toLong())
                    uint(2, value.minor.toLong())
                }
                .build()
        }

        fun decode(data: ByteArray): ProtocolVersion = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): ProtocolVersion {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            val major = CoreTlv.uIntRange(CoreTlv.singular(fields, 1), "major", 0, 255)
            val minor = CoreTlv.uIntRange(CoreTlv.singular(fields, 2), "minor", 0, 255)
            return ProtocolVersion(major, minor)
        }
    }
}

data class FramingLimits(
    val framingVersion: Int,
    val headerBytes: Int,
    val preferredAttMtu: Int,
    val maximumControlMessageBytes: Int,
    val maximumSessionMessageBytes: Int,
    val maximumDomainPayloadBytes: Int,
) {
    companion object {
        const val MAX_BYTES = 64

        fun encode(value: FramingLimits): ByteArray {
            fun check(name: String, v: Int, max: Int) = TlvCodec.requireRange(v.toLong(), 0, max.toLong(), name)
            check("framing_version", value.framingVersion, 255)
            check("header_bytes", value.headerBytes, 255)
            check("preferred_att_mtu", value.preferredAttMtu, 517)
            check("maximum_control_message_bytes", value.maximumControlMessageBytes, 4096)
            check("maximum_session_message_bytes", value.maximumSessionMessageBytes, 1024)
            check("maximum_domain_payload_bytes", value.maximumDomainPayloadBytes, 3072)
            return TlvBuilder(MAX_BYTES)
                .apply {
                    uint(1, value.framingVersion.toLong())
                    uint(2, value.headerBytes.toLong())
                    uint(3, value.preferredAttMtu.toLong())
                    uint(4, value.maximumControlMessageBytes.toLong())
                    uint(5, value.maximumSessionMessageBytes.toLong())
                    uint(6, value.maximumDomainPayloadBytes.toLong())
                }
                .build()
        }

        fun decode(data: ByteArray): FramingLimits = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): FramingLimits {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            fun u(id: Int, name: String, max: Long) =
                CoreTlv.uIntRange(CoreTlv.singular(fields, id), name, 0, max)
            val framingVersion = u(1, "framing_version", 255)
            val headerBytes = u(2, "header_bytes", 255)
            val preferredAttMtu = u(3, "preferred_att_mtu", 517)
            val maximumControlMessageBytes = u(4, "maximum_control_message_bytes", 4096)
            val maximumSessionMessageBytes = u(5, "maximum_session_message_bytes", 1024)
            val maximumDomainPayloadBytes = u(6, "maximum_domain_payload_bytes", 3072)
            val value = FramingLimits(
                framingVersion, headerBytes, preferredAttMtu,
                maximumControlMessageBytes, maximumSessionMessageBytes,
                maximumDomainPayloadBytes,
            )
            encode(value)
            return value
        }
    }
}

data class SecurityRequirements(
    val leSecureConnectionsOnly: Boolean,
    val encryptionKeyBytes: Int,
    val maximumBonds: Int,
    val protocommSecurityVersion: Int,
    val protocommSecurityPatchVersion: Int,
    val localConfirmationForGrants: Boolean,
    val qrBootstrapUsesPop: Boolean,
    val publicBootstrapUsesScLocalConfirmation: Boolean,
) {
    companion object {
        const val MAX_BYTES = 64

        fun encode(value: SecurityRequirements): ByteArray {
            fun check(name: String, v: Int, max: Int) = TlvCodec.requireRange(v.toLong(), 0, max.toLong(), name)
            check("encryption_key_bytes", value.encryptionKeyBytes, 16)
            check("maximum_bonds", value.maximumBonds, 1)
            check("protocomm_security_version", value.protocommSecurityVersion, 2)
            check("protocomm_security_patch_version", value.protocommSecurityPatchVersion, 1)
            return TlvBuilder(MAX_BYTES)
                .apply {
                    bool(1, value.leSecureConnectionsOnly)
                    uint(2, value.encryptionKeyBytes.toLong())
                    uint(3, value.maximumBonds.toLong())
                    uint(4, value.protocommSecurityVersion.toLong())
                    uint(5, value.protocommSecurityPatchVersion.toLong())
                    bool(6, value.localConfirmationForGrants)
                    bool(7, value.qrBootstrapUsesPop)
                    bool(8, value.publicBootstrapUsesScLocalConfirmation)
                }
                .build()
        }

        fun decode(data: ByteArray): SecurityRequirements = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): SecurityRequirements {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            fun b(id: Int, name: String) = CoreTlv.bool(CoreTlv.singular(fields, id), name)!!
            fun u(id: Int, name: String, max: Long) =
                CoreTlv.uIntRange(CoreTlv.singular(fields, id), name, 0, max)
            val value = SecurityRequirements(
                leSecureConnectionsOnly = b(1, "le_secure_connections_only"),
                encryptionKeyBytes = u(2, "encryption_key_bytes", 16),
                maximumBonds = u(3, "maximum_bonds", 1),
                protocommSecurityVersion = u(4, "protocomm_security_version", 2),
                protocommSecurityPatchVersion = u(5, "protocomm_security_patch_version", 1),
                localConfirmationForGrants = b(6, "local_confirmation_for_grants"),
                qrBootstrapUsesPop = b(7, "qr_bootstrap_uses_pop"),
                publicBootstrapUsesScLocalConfirmation = b(8, "public_bootstrap_uses_sc_local_confirmation"),
            )
            encode(value)
            return value
        }
    }
}

data class MethodDescriptor(
    val methodId: Int,
    val permissionId: Int,
    val asynchronous: Boolean,
    val maximumRequestBytes: Int,
    val maximumResponseBytes: Int,
) {
    companion object {
        const val MAX_BYTES = 64

        fun encode(value: MethodDescriptor): ByteArray {
            fun check(name: String, v: Int, max: Int) = TlvCodec.requireRange(v.toLong(), 0, max.toLong(), name)
            check("method_id", value.methodId, 254)
            check("permission_id", value.permissionId, 65535)
            check("maximum_request_bytes", value.maximumRequestBytes, 3072)
            check("maximum_response_bytes", value.maximumResponseBytes, 3072)
            return TlvBuilder(MAX_BYTES)
                .apply {
                    uint(1, value.methodId.toLong())
                    uint(2, value.permissionId.toLong())
                    bool(3, value.asynchronous)
                    uint(4, value.maximumRequestBytes.toLong())
                    uint(5, value.maximumResponseBytes.toLong())
                }
                .build()
        }

        fun decode(data: ByteArray): MethodDescriptor = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): MethodDescriptor {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            fun b(id: Int, name: String) = CoreTlv.bool(CoreTlv.singular(fields, id), name)!!
            fun u(id: Int, name: String, max: Long) =
                CoreTlv.uIntRange(CoreTlv.singular(fields, id), name, 0, max)
            val value = MethodDescriptor(
                methodId = u(1, "method_id", 254),
                permissionId = u(2, "permission_id", 65535),
                asynchronous = b(3, "asynchronous"),
                maximumRequestBytes = u(4, "maximum_request_bytes", 3072),
                maximumResponseBytes = u(5, "maximum_response_bytes", 3072),
            )
            encode(value)
            return value
        }
    }
}

data class DomainDescriptor(
    val domainId: Int,
    val major: Int,
    val minor: Int,
    val methods: List<MethodDescriptor>,
) {
    companion object {
        const val MAX_BYTES = 768

        fun encode(value: DomainDescriptor): ByteArray {
            TlvCodec.requireRange(value.domainId.toLong(), 0, 254, "domain_id")
            TlvCodec.requireRange(value.major.toLong(), 0, 255, "major")
            TlvCodec.requireRange(value.minor.toLong(), 0, 255, "minor")
            if (value.methods.size > 12) {
                throw LinkException.Protocol("domain publishes more than 12 methods")
            }
            var previous = -1
            for (method in value.methods) {
                if (method.methodId <= previous) {
                    throw LinkException.Protocol("domain methods must be unique")
                }
                previous = method.methodId
            }
            val builder = TlvBuilder(MAX_BYTES)
            builder.uint(1, value.domainId.toLong())
            builder.uint(2, value.major.toLong())
            builder.uint(3, value.minor.toLong())
            for (method in value.methods) {
                builder.message(4, MethodDescriptor.encode(method))
            }
            return builder.build()
        }

        fun decode(data: ByteArray): DomainDescriptor = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): DomainDescriptor {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            fun u(id: Int, name: String, max: Long) =
                CoreTlv.uIntRange(CoreTlv.singular(fields, id), name, 0, max)
            val methods = CoreTlv.repeated(fields, 4).map {
                MethodDescriptor.decodeAt(it.bytes(), depth + 1)
            }
            val value = DomainDescriptor(
                domainId = u(1, "domain_id", 254),
                major = u(2, "major", 255),
                minor = u(3, "minor", 255),
                methods = methods,
            )
            encode(value)
            return value
        }
    }
}

data class Manifest(
    val protocolVersion: ProtocolVersion,
    val profileVersion: ProtocolVersion,
    val framing: FramingLimits,
    val security: SecurityRequirements,
    val domains: List<DomainDescriptor>,
) {
    companion object {
        const val MAX_BYTES = 1005

        fun encode(value: Manifest): ByteArray {
            if (value.domains.isEmpty()) {
                throw LinkException.Protocol("manifest must publish at least one domain")
            }
            if (value.domains.size > 4) {
                throw LinkException.Protocol("manifest publishes more than 4 domains")
            }
            CoreTlv.validateManifestDomains(value.domains)
            val builder = TlvBuilder(MAX_BYTES)
            builder.message(1, ProtocolVersion.encode(value.protocolVersion))
            builder.message(2, ProtocolVersion.encode(value.profileVersion))
            builder.message(3, FramingLimits.encode(value.framing))
            builder.message(4, SecurityRequirements.encode(value.security))
            for (domain in value.domains) {
                builder.message(5, DomainDescriptor.encode(domain))
            }
            return builder.build()
        }

        fun decode(data: ByteArray): Manifest = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): Manifest {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            fun required(id: Int, what: String): ByteArray {
                val field = CoreTlv.singular(fields, id)
                    ?: throw LinkException.Protocol("missing required field $what")
                return field.bytes()
            }
            val domains = CoreTlv.repeated(fields, 5).map {
                DomainDescriptor.decodeAt(it.bytes(), depth + 1)
            }
            val value = Manifest(
                protocolVersion = ProtocolVersion.decodeAt(required(1, "protocol_version"), depth + 1),
                profileVersion = ProtocolVersion.decodeAt(required(2, "profile_version"), depth + 1),
                framing = FramingLimits.decodeAt(required(3, "framing"), depth + 1),
                security = SecurityRequirements.decodeAt(required(4, "security"), depth + 1),
                domains = domains,
            )
            encode(value)
            return value
        }
    }
}

data class OperationStatus(
    val operationId: Long,
    val domainId: Int,
    val methodId: Int,
    val state: OperationState,
    val error: LinkError,
    val resultPayload: ByteArray?,
) {
    companion object {
        const val MAX_BYTES = 3072

        fun encode(value: OperationStatus): ByteArray {
            TlvCodec.requireNonzero(value.operationId, "operation_id")
            TlvCodec.requireRange(value.domainId.toLong(), 0, 254, "domain_id")
            TlvCodec.requireRange(value.methodId.toLong(), 0, 254, "method_id")
            CoreTlv.validateOperationSemantics(value.state, value.error)
            validateResultPayloadRule(value.state, value.resultPayload)
            if (value.resultPayload != null && value.resultPayload.size > 3000) {
                throw LinkException.Protocol("result_payload exceeds 3000 bytes")
            }
            val builder = TlvBuilder(MAX_BYTES)
            builder.fixed64(1, value.operationId)
            builder.uint(2, value.domainId.toLong())
            builder.uint(3, value.methodId.toLong())
            builder.enum(4, value.state.value)
            builder.enum(5, value.error.value)
            value.resultPayload?.let { builder.bytes(6, it) }
            return builder.build()
        }

        fun decode(data: ByteArray): OperationStatus {
            val fields = decodeTlv(data, MAX_BYTES)
            val resultPayload = CoreTlv.bytes(CoreTlv.singular(fields, 6), "result_payload", required = false)
            if (resultPayload != null && resultPayload.size > 3000) {
                throw LinkException.Protocol("result_payload exceeds 3000 bytes")
            }
            val state = OperationState.fromValue(
                CoreTlv.uInt(CoreTlv.singular(fields, 4), "state")!!,
            )
            validateResultPayloadRule(state, resultPayload)
            val value = OperationStatus(
                operationId = CoreTlv.fixed64(CoreTlv.singular(fields, 1), "operation_id")!!,
                domainId = CoreTlv.uIntRange(CoreTlv.singular(fields, 2), "domain_id", 0, 254),
                methodId = CoreTlv.uIntRange(CoreTlv.singular(fields, 3), "method_id", 0, 254),
                state = state,
                error = LinkError.fromValue(CoreTlv.uInt(CoreTlv.singular(fields, 5), "error")!!),
                resultPayload = resultPayload,
            )
            encode(value)
            return value
        }

        /** A `result_payload` is carried only by a terminal `SUCCEEDED`
         * record; every other state must omit it (docs/core/v2/operations.md). */
        private fun validateResultPayloadRule(state: OperationState, resultPayload: ByteArray?) {
            if (state != OperationState.SUCCEEDED && resultPayload != null) {
                throw LinkException.Protocol("result_payload is allowed only for SUCCEEDED")
            }
        }
    }
}

data class OperationSummary(
    val operationId: Long,
    val domainId: Int,
    val methodId: Int,
    val state: OperationState,
    val error: LinkError,
) {
    companion object {
        const val MAX_BYTES = 128

        fun encode(value: OperationSummary): ByteArray {
            TlvCodec.requireNonzero(value.operationId, "operation_id")
            TlvCodec.requireRange(value.domainId.toLong(), 0, 254, "domain_id")
            TlvCodec.requireRange(value.methodId.toLong(), 0, 254, "method_id")
            CoreTlv.validateOperationSemantics(value.state, value.error)
            return TlvBuilder(MAX_BYTES)
                .apply {
                    fixed64(1, value.operationId)
                    uint(2, value.domainId.toLong())
                    uint(3, value.methodId.toLong())
                    enum(4, value.state.value)
                    enum(5, value.error.value)
                }
                .build()
        }

        fun decode(data: ByteArray): OperationSummary = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): OperationSummary {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            val value = OperationSummary(
                operationId = CoreTlv.fixed64(CoreTlv.singular(fields, 1), "operation_id")!!,
                domainId = CoreTlv.uIntRange(CoreTlv.singular(fields, 2), "domain_id", 0, 254),
                methodId = CoreTlv.uIntRange(CoreTlv.singular(fields, 3), "method_id", 0, 254),
                state = OperationState.fromValue(CoreTlv.uInt(CoreTlv.singular(fields, 4), "state")!!),
                error = LinkError.fromValue(CoreTlv.uInt(CoreTlv.singular(fields, 5), "error")!!),
            )
            encode(value)
            return value
        }
    }
}

data class OperationAccepted(val operationId: Long) {
    companion object {
        const val MAX_BYTES = 16

        fun encode(value: OperationAccepted): ByteArray {
            TlvCodec.requireNonzero(value.operationId, "operation_id")
            return TlvBuilder(MAX_BYTES).fixed64(1, value.operationId).build()
        }

        fun decode(data: ByteArray): OperationAccepted {
            val fields = decodeTlv(data, MAX_BYTES)
            val operationId = CoreTlv.fixed64(CoreTlv.singular(fields, 1), "operation_id")!!
            TlvCodec.requireNonzero(operationId, "operation_id")
            return OperationAccepted(operationId)
        }
    }
}

data class Snapshot(
    val eventSequence: Long,
    val linkState: ByteArray,
    val operations: List<OperationSummary>,
) {
    companion object {
        const val MAX_BYTES = 1005

        fun encode(value: Snapshot): ByteArray {
            TlvCodec.requireNonzero(value.eventSequence, "event_sequence")
            TlvCodec.requireLength(value.linkState, 16, 16, "link_state")
            if (value.operations.size > 4) {
                throw LinkException.Protocol("snapshot carries more than 4 operations")
            }
            val builder = TlvBuilder(MAX_BYTES)
            builder.fixed64(1, value.eventSequence)
            builder.bytes(2, value.linkState)
            for (operation in value.operations) {
                builder.message(3, OperationSummary.encode(operation))
            }
            return builder.build()
        }

        fun decode(data: ByteArray): Snapshot = decodeAt(data, 0)

        internal fun decodeAt(data: ByteArray, depth: Int): Snapshot {
            val fields = decodeTlvAt(data, MAX_BYTES, depth)
            val linkState = CoreTlv.bytes(CoreTlv.singular(fields, 2), "link_state")!!
            val value = Snapshot(
                eventSequence = CoreTlv.fixed64(CoreTlv.singular(fields, 1), "event_sequence")!!,
                linkState = linkState,
                operations = CoreTlv.repeated(fields, 3).map {
                    OperationSummary.decodeAt(it.bytes(), depth + 1)
                },
            )
            encode(value)
            return value
        }
    }
}

data class OperationRequest(val operationId: Long) {
    companion object {
        const val MAX_BYTES = 32

        fun encode(value: OperationRequest): ByteArray {
            TlvCodec.requireNonzero(value.operationId, "operation_id")
            return TlvBuilder(MAX_BYTES).fixed64(1, value.operationId).build()
        }

        fun decode(data: ByteArray): OperationRequest {
            val fields = decodeTlv(data, MAX_BYTES)
            val operationId = CoreTlv.fixed64(CoreTlv.singular(fields, 1), "operation_id")!!
            TlvCodec.requireNonzero(operationId, "operation_id")
            return OperationRequest(operationId)
        }
    }
}

data class AuthorizePrepareRequest(val requestedPermissions: List<Int>) {
    companion object {
        const val MAX_BYTES = 80

        fun encode(value: AuthorizePrepareRequest): ByteArray {
            CoreTlv.validatePermissionList(value.requestedPermissions, "requested_permissions")
            if (value.requestedPermissions.size > 16) {
                throw LinkException.Protocol("requested_permissions exceeds 16 entries")
            }
            val builder = TlvBuilder(MAX_BYTES)
            for (permission in value.requestedPermissions) {
                builder.uint(1, permission.toLong())
            }
            return builder.build()
        }

        fun decode(data: ByteArray): AuthorizePrepareRequest {
            val fields = decodeTlv(data, MAX_BYTES)
            val permissions = CoreTlv.enumList(CoreTlv.repeated(fields, 1), "requested_permissions")
            if (permissions.size > 16) {
                throw LinkException.Protocol("requested_permissions exceeds 16 entries")
            }
            CoreTlv.validatePermissionList(permissions, "requested_permissions")
            return AuthorizePrepareRequest(permissions)
        }
    }
}

data class AuthorizePrepareResponse(
    val authorizationTxnId: Long,
    val credentialId: ByteArray,
    val applicationPassword: ByteArray,
    val expiresInMs: Int,
    val requestedPermissions: List<Int>,
) {
    companion object {
        const val MAX_BYTES = 256

        fun encode(value: AuthorizePrepareResponse): ByteArray {
            TlvCodec.requireNonzero(value.authorizationTxnId, "authorization_txn_id")
            TlvCodec.requireLength(value.credentialId, 16, 16, "credential_id")
            TlvCodec.requireNonzero(value.credentialId, "credential_id")
            /* The schema bounds application_password to exactly 16 bytes
             * without a nonzero requirement. */
            TlvCodec.requireLength(value.applicationPassword, 16, 16, "application_password")
            TlvCodec.requireRange(value.expiresInMs.toLong(), 1, 120000, "expires_in_ms")
            CoreTlv.validatePermissionList(value.requestedPermissions, "requested_permissions")
            if (value.requestedPermissions.size > 16) {
                throw LinkException.Protocol("requested_permissions exceeds 16 entries")
            }
            val builder = TlvBuilder(MAX_BYTES)
            builder.fixed64(1, value.authorizationTxnId)
            builder.bytes(2, value.credentialId)
            builder.bytes(3, value.applicationPassword)
            builder.uint(4, value.expiresInMs.toLong())
            for (permission in value.requestedPermissions) {
                builder.uint(5, permission.toLong())
            }
            return builder.build()
        }

        fun decode(data: ByteArray): AuthorizePrepareResponse {
            val fields = decodeTlv(data, MAX_BYTES)
            var credentialId: ByteArray? = null
            var applicationPassword: ByteArray? = null
            try {
                credentialId = CoreTlv.bytes(CoreTlv.singular(fields, 2), "credential_id")!!
                applicationPassword = CoreTlv.bytes(CoreTlv.singular(fields, 3), "application_password")!!
                val permissions = CoreTlv.enumList(CoreTlv.repeated(fields, 5), "requested_permissions")
                if (permissions.size > 16) {
                    throw LinkException.Protocol("requested_permissions exceeds 16 entries")
                }
                CoreTlv.validatePermissionList(permissions, "requested_permissions")
                val value = AuthorizePrepareResponse(
                    authorizationTxnId = CoreTlv.fixed64(CoreTlv.singular(fields, 1), "authorization_txn_id")!!,
                    credentialId = credentialId,
                    applicationPassword = applicationPassword,
                    expiresInMs = CoreTlv.uIntRange(CoreTlv.singular(fields, 4), "expires_in_ms", 1, 120000),
                    requestedPermissions = permissions,
                )
                encode(value)
                return value
            } catch (error: Throwable) {
                /* No password or credential copy may survive a failed decode,
                 * including duplicates rejected inside singular(). */
                applicationPassword?.fill(0)
                credentialId?.fill(0)
                for (field in fields) {
                    (field.value as? TlvValue.LengthDelimited)?.bytes?.fill(0)
                }
                throw error
            }
        }
    }
}

data class AuthorizeCommitRequest(
    val authorizationTxnId: Long,
    val credentialId: ByteArray,
) {
    companion object {
        const val MAX_BYTES = 64

        fun encode(value: AuthorizeCommitRequest): ByteArray {
            TlvCodec.requireNonzero(value.authorizationTxnId, "authorization_txn_id")
            TlvCodec.requireLength(value.credentialId, 16, 16, "credential_id")
            TlvCodec.requireNonzero(value.credentialId, "credential_id")
            return TlvBuilder(MAX_BYTES)
                .apply {
                    fixed64(1, value.authorizationTxnId)
                    bytes(2, value.credentialId)
                }
                .build()
        }

        fun decode(data: ByteArray): AuthorizeCommitRequest {
            val fields = decodeTlv(data, MAX_BYTES)
            val value = AuthorizeCommitRequest(
                authorizationTxnId = CoreTlv.fixed64(CoreTlv.singular(fields, 1), "authorization_txn_id")!!,
                credentialId = CoreTlv.bytes(CoreTlv.singular(fields, 2), "credential_id")!!,
            )
            encode(value)
            return value
        }
    }
}

data class GetAuthorizationRequest(val credentialId: ByteArray) {
    companion object {
        const val MAX_BYTES = 20

        fun encode(value: GetAuthorizationRequest): ByteArray {
            TlvCodec.requireLength(value.credentialId, 16, 16, "credential_id")
            TlvCodec.requireNonzero(value.credentialId, "credential_id")
            return TlvBuilder(MAX_BYTES).bytes(1, value.credentialId).build()
        }

        fun decode(data: ByteArray): GetAuthorizationRequest {
            val fields = decodeTlv(data, MAX_BYTES)
            val value = GetAuthorizationRequest(
                CoreTlv.bytes(CoreTlv.singular(fields, 1), "credential_id")!!,
            )
            encode(value)
            return value
        }
    }
}

data class AuthorizationResult(
    val credentialId: ByteArray,
    val deviceAuthorizationId: ByteArray,
    val state: AuthorizationState,
    val grantedPermissions: List<Int>,
    val confirmationToken: Long?,
) {
    companion object {
        const val MAX_BYTES = 256

        fun encode(value: AuthorizationResult): ByteArray {
            TlvCodec.requireLength(value.credentialId, 16, 16, "credential_id")
            TlvCodec.requireNonzero(value.credentialId, "credential_id")
            TlvCodec.requireLength(value.deviceAuthorizationId, 16, 16, "device_authorization_id")
            TlvCodec.requireNonzero(value.deviceAuthorizationId, "device_authorization_id")
            CoreTlv.validatePermissionList(value.grantedPermissions, "granted_permissions")
            if (value.grantedPermissions.size > 16) {
                throw LinkException.Protocol("granted_permissions exceeds 16 entries")
            }
            validateTokenRule(value.state, value.confirmationToken)
            val builder = TlvBuilder(MAX_BYTES)
            builder.bytes(1, value.credentialId)
            builder.bytes(2, value.deviceAuthorizationId)
            builder.enum(3, value.state.value)
            for (permission in value.grantedPermissions) {
                builder.uint(4, permission.toLong())
            }
            value.confirmationToken?.let { builder.fixed64(5, it) }
            return builder.build()
        }

        fun decode(data: ByteArray): AuthorizationResult {
            val fields = decodeTlv(data, MAX_BYTES)
            val confirmationToken = CoreTlv.fixed64(
                CoreTlv.singular(fields, 5), "confirmation_token", required = false,
            )
            val grantedPermissions = CoreTlv.enumList(CoreTlv.repeated(fields, 4), "granted_permissions")
            if (grantedPermissions.size > 16) {
                throw LinkException.Protocol("granted_permissions exceeds 16 entries")
            }
            CoreTlv.validatePermissionList(grantedPermissions, "granted_permissions")
            val value = AuthorizationResult(
                credentialId = CoreTlv.bytes(CoreTlv.singular(fields, 1), "credential_id")!!,
                deviceAuthorizationId = CoreTlv.bytes(CoreTlv.singular(fields, 2), "device_authorization_id")!!,
                state = AuthorizationState.fromValue(CoreTlv.uInt(CoreTlv.singular(fields, 3), "state")!!),
                grantedPermissions = grantedPermissions,
                confirmationToken = confirmationToken,
            )
            encode(value)
            return value
        }

        private fun validateTokenRule(state: AuthorizationState, token: Long?) {
            if (state == AuthorizationState.CONFIRMATION_PENDING) {
                if (token == null) {
                    throw LinkException.Protocol("CONFIRMATION_PENDING must carry confirmation_token")
                }
                if (token == 0L) {
                    throw LinkException.Protocol("confirmation_token must be nonzero")
                }
            } else if (token != null) {
                throw LinkException.Protocol("confirmation_token must be omitted unless CONFIRMATION_PENDING")
            }
        }
    }
}
