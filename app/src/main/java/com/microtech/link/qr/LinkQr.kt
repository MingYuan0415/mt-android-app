package com.microtech.link.qr

import java.util.UUID

class LinkQr(
    val name: String,
    val serviceUuid: UUID,
    private val discriminator: ByteArray,
    private val pop: ByteArray,
    val expiresInMs: Long,
) : AutoCloseable {
    val discriminatorValue: Int
        get() = (discriminator[0].toInt() and 0xff) or
            ((discriminator[1].toInt() and 0xff) shl 8) or
            ((discriminator[2].toInt() and 0xff) shl 16)

    fun discriminatorCopy(): ByteArray = discriminator.copyOf()

    fun popCopy(): ByteArray = pop.copyOf()

    override fun close() {
        discriminator.fill(0)
        pop.fill(0)
    }
}
