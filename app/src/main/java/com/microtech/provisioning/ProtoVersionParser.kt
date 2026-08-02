package com.microtech.provisioning

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class ProtoVersionAdvertisement(
    val encryptedEvents: Boolean,
)

internal object ProtoVersionParser {
    fun parse(serialized: String): ProtoVersionAdvertisement {
        try {
            val root = JSONObject(serialized)
            val provisioning = root.opt("prov")
            require(provisioning is JSONObject) { "Missing provisioning version object" }
            require(provisioning.opt("ver") is String && provisioning.opt("ver") == "v1.0") {
                "Unsupported provisioning protocol version"
            }
            require(provisioning.opt("sec_ver") is Int && provisioning.opt("sec_ver") == 2) {
                "Unsupported provisioning security version"
            }
            require(
                provisioning.opt("sec_patch_ver") is Int &&
                    provisioning.opt("sec_patch_ver") == 1,
            ) { "Unsupported provisioning security patch version" }

            val capabilities = provisioning.opt("cap")
            require(capabilities is JSONArray) { "Missing provisioning capabilities" }
            val values = LinkedHashSet<String>(capabilities.length())
            for (index in 0 until capabilities.length()) {
                val capability = capabilities.opt(index)
                require(capability is String) { "Provisioning capabilities must be strings" }
                require(values.add(capability)) { "Provisioning capabilities must be unique" }
            }
            require(BASE_CAPABILITY in values) { "Base provisioning capability is missing" }
            return ProtoVersionAdvertisement(EVENT_CAPABILITY in values)
        } catch (error: JSONException) {
            throw IllegalArgumentException("Invalid provisioning version payload", error)
        }
    }

    private const val BASE_CAPABILITY = "mt-prov-v1"
    private const val EVENT_CAPABILITY = "mt-events-v1"
}
