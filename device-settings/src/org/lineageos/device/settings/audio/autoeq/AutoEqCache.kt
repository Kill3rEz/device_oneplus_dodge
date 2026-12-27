/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.settings.audio.autoeq

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException

class AutoEqCache(context: Context) {
    private val baseDir = File(context.filesDir, "autoeq")
    private val metadataFile = File(baseDir, "metadata.json")
    private val indexFile = File(baseDir, "index.json")

    private fun profileFile(id: String) = File(File(baseDir, "profiles"), "$id.json")

    suspend fun saveMetadata(metadata: AutoEqMetadata) =
        write(metadataFile) { AutoEqMetadata.toJson(metadata) }

    suspend fun loadMetadata(): AutoEqMetadata? =
        read(metadataFile) { AutoEqMetadata.fromJson(it) }

    suspend fun saveIndex(index: AutoEqIndex) = write(indexFile) { AutoEqIndex.toJson(index) }

    suspend fun loadIndex(): AutoEqIndex? = read(indexFile) { AutoEqIndex.fromJson(it) }

    suspend fun saveProfile(id: String, profile: AutoEqProfile) =
        write(profileFile(id)) { AutoEqProfile.toJson(profile) }

    suspend fun loadProfile(id: String): AutoEqProfile? =
        read(profileFile(id)) { AutoEqProfile.fromJson(it) }

    private suspend fun write(file: File, text: () -> String): Unit = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        val atomic = AtomicFile(file)
        try {
            val out = atomic.startWrite()
            try {
                out.write(text().toByteArray(Charsets.UTF_8))
                atomic.finishWrite(out)
            } catch (e: IOException) {
                atomic.failWrite(out)
                throw e
            }
        } catch (e: IOException) {
            Log.w(TAG, "Cannot store ${file.name}", e)
        }
    }

    private suspend fun <T> read(file: File, parse: (String) -> T): T? =
        withContext(Dispatchers.IO) {
            if (!file.exists()) return@withContext null
            try {
                parse(AtomicFile(file).readFully().toString(Charsets.UTF_8))
            } catch (e: IOException) {
                Log.w(TAG, "Cannot read ${file.name}", e)
                null
            } catch (e: JSONException) {
                Log.w(TAG, "Dropping the damaged ${file.name}", e)
                file.delete()
                null
            }
        }

    private companion object {
        const val TAG = "AutoEqCache"
    }
}
