package com.microtech.link.wire

import com.microtech.link.LinkException

/**
 * The public 16-byte fixed link state shared by the GATT characteristic and
 * the `GetLinkSnapshot` response (never Typed-TLV). All integers are
 * little-endian: protocol/profile major and minor, a LE `uint32` flag word,
 * and a non-zero LE `uint64` boot id.
 */
class LinkState private constructor(
    val protocolMajor: Int,
    val protocolMinor: Int,
    val profileMajor: Int,
    val profileMinor: Int,
    val flags: Int,
    val bootId: Long,
) {
    val bindable: Boolean get() = flags and FLAG_BINDABLE != 0
    val bound: Boolean get() = flags and FLAG_BOUND != 0
    val publicDiscovery: Boolean get() = flags and FLAG_PUBLIC_DISCOVERY != 0
    val bluetoothEnabled: Boolean get() = flags and FLAG_BLUETOOTH_ENABLED != 0
    val transitioning: Boolean get() = flags and FLAG_TRANSITIONING != 0
    val authenticated: Boolean get() = flags and FLAG_AUTHENTICATED != 0
    val authorized: Boolean get() = flags and FLAG_AUTHORIZED != 0
    val error: Boolean get() = flags and FLAG_ERROR != 0

    override fun equals(other: Any?): Boolean =
        other is LinkState && encode().contentEquals(other.encode())

    override fun hashCode(): Int = encode().contentHashCode()

    fun encode(): ByteArray {
        val bytes = ByteArray(BYTES)
        bytes[0] = protocolMajor.toByte()
        bytes[1] = protocolMinor.toByte()
        bytes[2] = profileMajor.toByte()
        bytes[3] = profileMinor.toByte()
        ApplicationHeader.writeLe32(bytes, 4, flags.toLong() and 0xffffffffL)
        ApplicationHeader.writeLe64(bytes, 8, bootId)
        return bytes
    }

    companion object {
        const val BYTES = 16
        const val PROTOCOL_MAJOR = 2
        const val PROTOCOL_MINOR = 0
        const val PROFILE_MAJOR = 2
        const val PROFILE_MINOR = 0

        const val BOOT_ID_OFFSET = 8
        const val BOOT_ID_BYTES = 8

        const val FLAG_BINDABLE = 0x01
        const val FLAG_BOUND = 0x02
        const val FLAG_PUBLIC_DISCOVERY = 0x04
        const val FLAG_BLUETOOTH_ENABLED = 0x08
        const val FLAG_TRANSITIONING = 0x10
        const val FLAG_AUTHENTICATED = 0x20
        const val FLAG_AUTHORIZED = 0x40
        const val FLAG_ERROR = 0x80
        const val FLAG_RESERVED_MASK = 0xffffff00.toInt()

        fun parse(value: ByteArray): LinkState {
            if (value.size != BYTES) {
                throw LinkException.Protocol("link state must be 16 bytes")
            }
            val protocolMajor = value[0].toInt() and 0xff
            val protocolMinor = value[1].toInt() and 0xff
            val profileMajor = value[2].toInt() and 0xff
            val profileMinor = value[3].toInt() and 0xff
            val flags = ApplicationHeader.readLe32(value, 4).toInt()
            val bootId = ApplicationHeader.readLe64(value, 8)
            if (protocolMajor != PROTOCOL_MAJOR) {
                throw LinkException.Protocol("unsupported protocol major $protocolMajor")
            }
            if (protocolMinor != PROTOCOL_MINOR) {
                throw LinkException.Protocol("unsupported protocol minor $protocolMinor")
            }
            if (profileMajor != PROFILE_MAJOR) {
                throw LinkException.Protocol("unsupported profile major $profileMajor")
            }
            if (profileMinor != PROFILE_MINOR) {
                throw LinkException.Protocol("unsupported profile minor $profileMinor")
            }
            if (bootId == 0L) {
                throw LinkException.Protocol("zero boot id")
            }
            if (flags and FLAG_RESERVED_MASK != 0) {
                throw LinkException.Protocol("reserved link state flag bit set")
            }
            if (flags and FLAG_BINDABLE != 0 &&
                (flags and FLAG_PUBLIC_DISCOVERY != 0 || flags and FLAG_BOUND != 0)
            ) {
                throw LinkException.Protocol("bindable excludes public discovery and bound")
            }
            if (flags and FLAG_AUTHORIZED != 0 &&
                (flags and FLAG_AUTHENTICATED == 0 || flags and FLAG_BOUND == 0)
            ) {
                throw LinkException.Protocol("authorized implies authenticated and bound")
            }
            if (flags and FLAG_AUTHENTICATED != 0 && flags and FLAG_BOUND == 0) {
                throw LinkException.Protocol("authenticated implies bound")
            }
            return LinkState(
                protocolMajor, protocolMinor, profileMajor, profileMinor, flags, bootId,
            )
        }
    }
}
