/*
 * SPDX-FileCopyrightText: 2026 The PenguinOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.device.settings.kernel

import android.content.Context
import android.os.SystemProperties
import android.provider.Settings
import java.io.File

/** Memory, I/O and network knobs, applied by init from persist props. */
object KernelTweaks {
    private const val SCHEDULER_NODE = "/sys/block/sda/queue/scheduler"
    private const val KEY_STOCK_SCHEDULER = "tweak_stock_io_sched"
    private const val KEY_SCHEDULER_SET_BOOT = "tweak_io_sched_set_boot"

    enum class Tweak(val prop: String, val options: List<String>) {
        TCP("persist.sys.device_settings.tcp_cong", listOf("cubic", "bbr")),
        IO_SCHED("persist.sys.device_settings.io_sched", listOf("mq-deadline", "kyber", "bfq", "none")),
        READ_AHEAD("persist.sys.device_settings.read_ahead", listOf("128", "256", "512", "1024", "2048")),
        SWAPPINESS("persist.sys.device_settings.swappiness", listOf("60", "100", "140", "160", "200")),
        MGLRU("persist.sys.device_settings.mglru", listOf("y", "n")),
    }

    fun get(tweak: Tweak): String =
        SystemProperties.get(tweak.prop, "").takeIf { it in tweak.options }.orEmpty()

    /** [Tweak.options], cut down to what the running kernel has built in. */
    fun availableOptions(tweak: Tweak): List<String> {
        if (tweak != Tweak.IO_SCHED) return tweak.options
        val offered = readSchedulers().map { it.trim('[', ']') }
        return if (offered.isEmpty()) tweak.options else tweak.options.filter { it in offered }
    }

    /**
     * The scheduler the kernel picks when the tweak is unset, or null when it is not known. The
     * node only shows it in a boot where the tweak was never set, so the last such reading is kept.
     */
    fun stockScheduler(context: Context): String? {
        val prefs = KernelController.prefs(context)
        if (get(Tweak.IO_SCHED).isEmpty() && prefs.getInt(KEY_SCHEDULER_SET_BOOT, -1) != bootCount(context)) {
            readSchedulers().firstOrNull { it.startsWith("[") }?.let {
                prefs.edit().putString(KEY_STOCK_SCHEDULER, it.trim('[', ']')).apply()
            }
        }
        return prefs.getString(KEY_STOCK_SCHEDULER, null)
    }

    /** Every scheduler of the main storage, the active one in brackets: "[none] mq-deadline bfq". */
    private fun readSchedulers(): List<String> =
        runCatching { File(SCHEDULER_NODE).readText().trim().split(' ').filter { it.isNotEmpty() } }
            .getOrDefault(emptyList())

    private fun bootCount(context: Context): Int =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    /** Sets the tweak, or with an empty [value] leaves it to the system from the next boot on. */
    fun set(context: Context, tweak: Tweak, value: String): Boolean {
        if (tweak == Tweak.IO_SCHED) {
            stockScheduler(context)
            KernelController.prefs(context).edit().putInt(KEY_SCHEDULER_SET_BOOT, bootCount(context)).apply()
        }
        val v = if (value in tweak.options) value else ""
        return try {
            SystemProperties.set(tweak.prop, v)
            true
        } catch (e: RuntimeException) {
            false
        }
    }

    fun resetAll(context: Context) {
        Tweak.entries.forEach { set(context, it, "") }
    }
}
