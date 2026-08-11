package com.microtech.link

import org.json.JSONArray
import org.json.JSONObject

object LinkFixtures {
    fun jsonObject(path: String): JSONObject = JSONObject(read(path))

    fun jsonArray(path: String): JSONArray = JSONArray(read(path))

    private fun read(path: String): String =
        requireNotNull(LinkFixtures::class.java.getResource(path)) {
            "Missing fixture resource $path"
        }.readText(Charsets.UTF_8)
}

fun String.hexBytes(): ByteArray = chunked(2)
    .map { it.toInt(16).toByte() }
    .toByteArray()

fun JSONArray.case(id: String): JSONObject =
    (0 until length())
        .asSequence()
        .map(::getJSONObject)
        .first { it.getString("id") == id }
