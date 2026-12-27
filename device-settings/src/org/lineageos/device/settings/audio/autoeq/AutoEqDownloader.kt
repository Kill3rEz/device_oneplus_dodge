/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.settings.audio.autoeq

import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Headphone corrections of the AutoEq project (MIT license), repackaged for LunarisDolby. */
object AutoEqConfig {
    private const val BASE_URL =
        "https://raw.githubusercontent.com/Pong-Development/DolbyProfiles/main"
    const val METADATA = "$BASE_URL/metadata.json"
    const val INDEX = "$BASE_URL/index.json.gz"
    fun profile(id: String) = "$BASE_URL/profiles/$id.json.gz"

    // Unpacked sizes; the index is about 1.5 MB.
    const val MAX_METADATA = 64 * 1024
    const val MAX_INDEX = 8 * 1024 * 1024
    const val MAX_PROFILE = 256 * 1024

    const val TAG = "AutoEqNetwork"
    const val USER_AGENT = "Lunaris-Dolby-AutoEQ/1.0"

    private val ID = Regex("[A-Za-z0-9_-]{1,160}")

    /** Ids come from the network and end up in URLs and file names. */
    fun isValidId(id: String) = ID.matches(id)
}

class AutoEqDownloader {

    /** The text at [url], or null when it cannot be fetched or is over [maxBytes] unpacked. */
    suspend fun fetchString(url: String, maxBytes: Int, isGzipped: Boolean = false): String? =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("User-Agent", AutoEqConfig.USER_AGENT)
                }
                val code = connection.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    Log.w(AutoEqConfig.TAG, "HTTP $code for $url")
                    return@withContext null
                }
                connection.inputStream.use { raw ->
                    val stream = if (isGzipped) GZIPInputStream(raw) else raw
                    readLimited(stream, maxBytes).toString(Charsets.UTF_8)
                }
            } catch (e: IOException) {
                Log.w(AutoEqConfig.TAG, "Cannot fetch $url", e)
                null
            } catch (e: RuntimeException) {
                Log.w(AutoEqConfig.TAG, "Cannot fetch $url", e)
                null
            } finally {
                connection?.disconnect()
            }
        }

    private fun readLimited(stream: InputStream, maxBytes: Int): ByteArray {
        val deadline = SystemClock.elapsedRealtime() + TOTAL_TIMEOUT_MS
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) return out.toByteArray()
            if (out.size() + count > maxBytes) throw IOException("Over $maxBytes bytes")
            if (SystemClock.elapsedRealtime() > deadline) throw IOException("Too slow")
            out.write(buffer, 0, count)
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        const val TOTAL_TIMEOUT_MS = 90_000L
    }
}

class AutoEqApi(private val downloader: AutoEqDownloader) {

    suspend fun getMetadata(): String? =
        downloader.fetchString(AutoEqConfig.METADATA, AutoEqConfig.MAX_METADATA)

    suspend fun getIndex(): String? =
        downloader.fetchString(AutoEqConfig.INDEX, AutoEqConfig.MAX_INDEX, isGzipped = true)

    suspend fun getProfile(id: String): String? =
        downloader.fetchString(AutoEqConfig.profile(id), AutoEqConfig.MAX_PROFILE, isGzipped = true)
}
