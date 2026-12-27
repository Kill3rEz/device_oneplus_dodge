/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.settings.audio.autoeq

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException

/** The headphone list and its profiles. Only [refreshIndex] and [getProfile] use the network. */
class AutoEqRepository(context: Context) {
    private val cache = AutoEqCache(context)
    private val api = AutoEqApi(AutoEqDownloader())
    private val downloadMutex = Mutex()

    /** The list as downloaded earlier; empty when it never was. */
    suspend fun cachedIndex(): List<IndexEntry> = cache.loadIndex()?.profiles.orEmpty()

    /** Downloads the list unless [current] is up to date; null when that fails. */
    suspend fun refreshIndex(current: List<IndexEntry>): List<IndexEntry>? =
        withContext(Dispatchers.IO) {
            downloadMutex.withLock {
                val remote = parse { api.getMetadata()?.let { AutoEqMetadata.fromJson(it) } }
                    ?: return@withLock null
                if (current.isNotEmpty() && cache.loadMetadata()?.indexHash == remote.indexHash) {
                    return@withLock current
                }
                val index = parse { api.getIndex()?.let { AutoEqIndex.fromJson(it) } }
                if (index == null || index.profiles.isEmpty()) return@withLock null
                cache.saveIndex(index)
                cache.saveMetadata(remote)
                index.profiles
            }
        }

    suspend fun getProfile(id: String): AutoEqProfile? {
        if (!AutoEqConfig.isValidId(id)) return null
        return cache.loadProfile(id) ?: withContext(Dispatchers.IO) {
            downloadMutex.withLock {
                parse { api.getProfile(id)?.let { AutoEqProfile.fromJson(it) } }
                    ?.also { cache.saveProfile(id, it) }
            }
        }
    }

    private inline fun <T> parse(block: () -> T?): T? =
        try {
            block()
        } catch (e: JSONException) {
            Log.w(AutoEqConfig.TAG, "Unexpected data from the AutoEQ source", e)
            null
        }
}
