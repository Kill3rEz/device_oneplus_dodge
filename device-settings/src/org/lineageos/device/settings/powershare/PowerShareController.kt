/*
 * SPDX-FileCopyrightText: 2026 The PenguinOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.device.settings.powershare

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.ServiceManager
import android.util.Log
import com.android.internal.os.BackgroundThread
import vendor.aospa.powershare.IPowerShare

/**
 * Reverse wireless charging through the AOSPA powershare HAL. The Quick Settings tile is
 * Battery Share in SystemUI. The HAL calls can block for over half a second: keep them off the
 * main thread.
 */
object PowerShareController {
    private const val TAG = "PowerShare"
    private val SERVICE = IPowerShare.DESCRIPTOR + "/default"

    // Only touched on the background thread
    private var batteryGuard: BroadcastReceiver? = null

    private fun hal(): IPowerShare? = try {
        if (!ServiceManager.isDeclared(SERVICE)) null
        else ServiceManager.checkService(SERVICE)?.let { IPowerShare.Stub.asInterface(it) }
    } catch (e: RuntimeException) {
        Log.w(TAG, "PowerShare HAL unavailable", e)
        null
    }

    /** Null when the HAL is missing or did not answer. */
    fun isEnabled(): Boolean? = try {
        hal()?.isEnabled
    } catch (e: Exception) {
        Log.w(TAG, "isEnabled failed", e)
        null
    }

    /** False on low battery and in battery saver, the same limits as the SystemUI tile. */
    fun isAllowed(context: Context): Boolean {
        if (context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true) return false
        val level = context.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: return true
        val min = try {
            hal()?.minBattery ?: 0
        } catch (e: Exception) {
            Log.w(TAG, "getMinBattery failed", e)
            0
        }
        return level >= min
    }

    /**
     * False when the change did not take: the HAL returns the state it reads back, and the kernel
     * refuses to share while the phone is on a charger.
     */
    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        if (enabled && !isAllowed(context)) return false
        val state = try {
            hal()?.setEnabled(enabled)
        } catch (e: Exception) {
            Log.w(TAG, "setEnabled failed", e)
            null
        }
        resumeBatteryGuard(context)
        return state == enabled
    }

    /**
     * Turns sharing off on low battery or battery saver for as long as it is on. The kernel has no
     * such limit, and the SystemUI tile only watches the battery once it is added.
     */
    fun resumeBatteryGuard(context: Context) {
        val app = context.applicationContext
        BackgroundThread.getHandler().post { updateBatteryGuard(app) }
    }

    private fun updateBatteryGuard(app: Context) {
        val sharing = isEnabled() == true
        val current = batteryGuard
        if (!sharing) {
            if (current != null) app.unregisterReceiver(current)
            batteryGuard = null
            return
        }
        if (current != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (isEnabled() == true && !isAllowed(app)) {
                    Log.i(TAG, "Low battery or battery saver, turning reverse charging off")
                    setEnabled(app, false)
                } else {
                    updateBatteryGuard(app)
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        app.registerReceiver(receiver, filter, null, BackgroundThread.getHandler())
        batteryGuard = receiver
    }
}
