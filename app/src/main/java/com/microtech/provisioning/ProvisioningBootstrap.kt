package com.microtech.provisioning

import org.json.JSONObject
import org.json.JSONException
import java.util.Base64

class ProvisioningBootstrap internal constructor(
    val deviceName: String,
    val deviceId: String,
    val username: String,
    proofOfPossession: ByteArray,
) : AutoCloseable {
    private val proof = proofOfPossession.copyOf()

    internal fun proofCopy(): ByteArray = proof.copyOf()

    override fun close() {
        proof.fill(0)
    }
}

object ProvisioningBootstrapParser {
    private const val MAX_QR_BYTES = 1024
    private val deviceIdPattern = Regex("[0-9A-F]{6}")
    private val popPattern = Regex("[A-Za-z0-9_-]{22}")

    fun parse(rawValue: String): ProvisioningBootstrap {
        require(rawValue.toByteArray(Charsets.UTF_8).size <= MAX_QR_BYTES) {
            "QR payload is too large"
        }
        val json = try {
            JSONObject(rawValue)
        } catch (error: JSONException) {
            throw IllegalArgumentException("Invalid QR payload", error)
        }
        val version = json.requiredString("ver")
        val deviceName = json.requiredString("name")
        val transport = json.requiredString("transport")
        val security = json.opt("security")
        val username = json.requiredString("username")
        val pop = json.requiredString("pop")
        val service = json.requiredString("service")
        val deviceId = json.requiredString("device_id")

        require(version == "v1") { "Unsupported QR version" }
        require(transport == "ble") { "Unsupported provisioning transport" }
        require(security is Int && security == 2) { "Security 2 is required" }
        require(username == ProvisioningConstants.SECURITY_USERNAME) {
            "Unexpected Security 2 username"
        }
        require(service.equals(ProvisioningConstants.SERVICE_UUID.toString(), ignoreCase = true)) {
            "Unexpected provisioning service"
        }
        require(deviceIdPattern.matches(deviceId)) { "Invalid device ID" }
        require(deviceName == "MT-$deviceId") { "Device name does not match device ID" }
        require(popPattern.matches(pop)) { "Invalid proof of possession" }

        val decoded = try {
            Base64.getUrlDecoder().decode("$pop==")
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid proof of possession", error)
        }
        require(decoded.size == 16) { "Proof of possession must decode to 16 bytes" }
        decoded.fill(0)
        val encodedProof = pop.toByteArray(Charsets.US_ASCII)
        return ProvisioningBootstrap(deviceName, deviceId, username, encodedProof).also {
            encodedProof.fill(0)
        }
    }

    private fun JSONObject.requiredString(name: String): String {
        val value = opt(name)
        require(value is String) { "Missing or invalid QR field: $name" }
        return value
    }
}
