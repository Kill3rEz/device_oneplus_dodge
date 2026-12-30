/*
 * SPDX-FileCopyrightText: 2026 The PenguinOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.settings.audio

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.Spatializer
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import com.oplus.audio.effectcenter.IOplusEffectService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.lineageos.device.settings.R

/** Runs one sound enhancement at a time: O-Reality or Dolby Atmos. */
object AudioEffects {
    const val MODE_OFF = 0
    const val MODE_OREALITY = 1
    const val MODE_DOLBY = 2

    private const val TAG = "AudioEffects"
    private const val PREFS = "audio_effects"
    private const val KEY_MODE = "mode"
    private const val KEY_LAST_OTHER_MODE = "last_other_mode"
    private const val KEY_LAST_EFFECT = "last_effect"
    private const val OREALITY_TIMEOUT_S = 2L
    /** Where AudioEffectCenter keeps its switch, in Settings.System. */
    private const val OREALITY_SETTING = "system_dolby"
    private const val REAPPLY_DELAY_MS = 500L
    private const val KEY_CALL_BYPASS = "call_bypass"
    private const val COMMUNICATION_RESTORE_DELAY_MS = 8_000L
    private const val COMMUNICATION_RESTORE_RETRY_MS = 1_000L
    private const val RETRY_DELAY_MS = 3000L
    private const val MAX_RETRIES = 10
    private var retries = 0
    /** Dolby runs inside the audio service: this many restarts in the window turn it off. */
    private const val MAX_AUDIO_RESTARTS = 3
    private const val AUDIO_RESTART_WINDOW_MS = 60_000L
    private val audioRestarts = ArrayDeque<Long>()

    const val OREALITY_PACKAGE = "com.oplus.audio.effectcenter"
    const val OREALITY_ACTION = "com.oplus.audioxeffect.controlservice.START"
    /** AudioEffectCenter's test switch: after TURN_OFF it never enables AudioX until TURN_ON. */
    private const val OREALITY_TURN_ON = "com.oplus.audioeffect.action.TURN_ON"
    private const val OREALITY_TURN_OFF = "com.oplus.audioeffect.action.TURN_OFF"
    /** AudioEffectCenter handles a switch 20 ms later and drops it when another one follows. */
    private const val OREALITY_SETTLE_MS = 150L

    private val thread = HandlerThread(TAG).apply { start() }
    private val handler = Handler(thread.looper)
    private val reapply = Runnable { reapplyNow() }
    private var appContext: Context? = null
    @Volatile private var appProfiles: AppProfiles? = null
    @Volatile private var deviceMemory: DeviceMemory? = null

    fun deviceMemory(context: Context): DeviceMemory =
        deviceMemory ?: synchronized(this) {
            deviceMemory ?: DeviceMemory(context).also { deviceMemory = it }
        }

    /** Per-device memory and per-app profiles both pick the profile, so only one runs. */
    fun setDeviceMemoryEnabled(context: Context, enabled: Boolean) {
        if (enabled) appProfiles(context).enabled = false
        deviceMemory(context).enabled = enabled
    }

    fun setAppProfilesEnabled(context: Context, enabled: Boolean) {
        if (enabled) deviceMemory(context).enabled = false
        appProfiles(context).enabled = enabled
    }

    fun appProfiles(context: Context): AppProfiles =
        appProfiles ?: synchronized(this) {
            appProfiles ?: AppProfiles(context, handler).also { appProfiles = it }
        }
    private var monitoring = false

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** AudioEffectCenter can be left out of a build, or disabled by the user. */
    fun isOrealityAvailable(context: Context): Boolean =
        try {
            context.packageManager
                .getApplicationInfo(OREALITY_PACKAGE, PackageManager.ApplicationInfoFlags.of(0))
                .enabled
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }

    /** [mode], or off when it needs an O-Reality that is not there. */
    private fun usable(context: Context, mode: Int): Int =
        if (mode == MODE_OREALITY && !isOrealityAvailable(context)) MODE_OFF else mode

    fun getMode(context: Context): Int =
        usable(context, prefs(context).getInt(KEY_MODE, MODE_OFF))

    /** Calls [listener] on the main thread when the mode changes, until [unwatchMode]. */
    fun watchMode(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).registerOnSharedPreferenceChangeListener(listener)

    fun unwatchMode(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)

    fun setMode(context: Context, mode: Int) {
        if (mode !in MODE_OFF..MODE_DOLBY || usable(context, mode) != mode) return
        val p = prefs(context)
        val old = getMode(context)
        val edit = p.edit().putInt(KEY_MODE, mode)
        if (mode == MODE_DOLBY && old != MODE_DOLBY) edit.putInt(KEY_LAST_OTHER_MODE, old)
        edit.apply()
        apply(context)
    }

    /** Toggles Dolby, returning to the previous mode when it is switched off (QS tile). */
    fun toggleDolby(context: Context) {
        if (getMode(context) == MODE_DOLBY) {
            setMode(context, usable(context, prefs(context).getInt(KEY_LAST_OTHER_MODE, MODE_OFF)))
        } else {
            setMode(context, MODE_DOLBY)
        }
    }

    /** Turns the effect off, or back on to the one used last (Audio effects tile). */
    fun toggleEffects(context: Context) {
        val mode = getMode(context)
        if (mode != MODE_OFF) {
            prefs(context).edit().putInt(KEY_LAST_EFFECT, mode).apply()
            setMode(context, MODE_OFF)
        } else {
            val last = usable(context, prefs(context).getInt(KEY_LAST_EFFECT, MODE_DOLBY))
            setMode(context, if (last == MODE_OFF) MODE_DOLBY else last)
        }
    }

    /** Blocking, never on the main thread: runs [block] against AudioEffectCenter. */
    fun <T> withOrealityBlocking(context: Context, block: (IOplusEffectService) -> T): T? {
        val done = CountDownLatch(1)
        var result: T? = null
        withOreality(context.applicationContext) { service, release ->
            try {
                if (service != null) result = block(service)
            } catch (e: RemoteException) {
                Log.e(TAG, "AudioEffectCenter call failed", e)
            } catch (e: RuntimeException) {
                Log.e(TAG, "AudioEffectCenter call failed", e)
            } finally {
                release()
                done.countDown()
            }
        }
        done.await(OREALITY_TIMEOUT_S, TimeUnit.SECONDS)
        return result
    }

    /** Enforces the stored mode; on first run, adopts O-Reality's current state instead. */
    fun apply(context: Context) {
        val app = context.applicationContext
        appContext = app
        handler.post {
            if (!prefs(app).contains(KEY_MODE)) {
                adoptInitialMode(app)
                return@post
            }
            SpatialAudio.applyStereo(app)
            when (getMode(app)) {
                MODE_DOLBY -> {
                    DolbyController.get(app).setEnabled(true)
                    turnOrealityOff(app)
                    retryIfUnavailable(app)
                }
                MODE_OREALITY -> {
                    DolbyController.get(app).disable()
                    turnOrealityOn(app)
                }
                else -> {
                    DolbyController.get(app).disable()
                    turnOrealityOff(app)
                }
            }
        }
    }

    /** Re-applies the mode whenever playback starts or the output device changes. */
    fun startMonitoring(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (monitoring) return
        monitoring = true
        appProfiles(app).start()
        deviceMemory(app).prime()
        val am = app.getSystemService(AudioManager::class.java)
        am.registerAudioPlaybackCallback(object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                if (configs.any { it.isActive }) scheduleReapply()
            }
        }, handler)
        // A restarted audioserver drops every effect, including the global DAP.
        am.addOnModeChangedListener({ handler.post(it) }) { mode ->
            updateCommunicationBypass(app, mode)
        }
        updateCommunicationBypass(app)
        am.setAudioServerStateCallback({ handler.post(it) }, object : AudioManager.AudioServerStateCallback() {
            override fun onAudioServerUp() {
                if (!stopDolbyIfCrashing(app)) scheduleReapply(deviceChanged = true)
            }
        })
        // Switching spatial audio rebuilds the media output.
        am.spatializer.addOnSpatializerStateChangedListener({ handler.post(it) },
            object : Spatializer.OnSpatializerStateChangedListener {
                override fun onSpatializerEnabledChanged(spat: Spatializer, enabled: Boolean) {
                    scheduleReapply()
                }

                override fun onSpatializerAvailableChanged(spat: Spatializer, available: Boolean) {
                    scheduleReapply()
                }
            })
        am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) {
                scheduleReapply(deviceChanged = true)
            }

            override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) {
                scheduleReapply(deviceChanged = true)
            }
        }, handler)
    }

    private var pendingDeviceChange = false

    /** Bypass Dolby during calls and VoIP, so the speaker is not left quieter afterwards. */
    fun isCallBypassEnabled(context: Context) = prefs(context).getBoolean(KEY_CALL_BYPASS, true)

    fun setCallBypassEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CALL_BYPASS, enabled).apply()
        handler.post { updateCommunicationBypass(context.applicationContext) }
    }

    private fun isCommunicationMode(mode: Int) =
        mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL

    private val restoreAfterCommunication = object : Runnable {
        override fun run() {
            val app = appContext ?: return
            val am = app.getSystemService(AudioManager::class.java)
            if (am.mode != AudioManager.MODE_NORMAL) {
                handler.postDelayed(this, COMMUNICATION_RESTORE_RETRY_MS)
                return
            }
            Log.d(TAG, "Communication route settle window ended, restoring Dolby state")
            DolbyController.get(app).setCommunicationBypass(false)
            scheduleReapply(deviceChanged = true)
        }
    }

    private fun updateCommunicationBypass(app: Context, mode: Int? = null) {
        val am = app.getSystemService(AudioManager::class.java)
        val current = mode ?: am.mode
        val dolby = DolbyController.get(app)
        handler.removeCallbacks(restoreAfterCommunication)
        when {
            !isCallBypassEnabled(app) -> dolby.setCommunicationBypass(false)
            isCommunicationMode(current) -> dolby.setCommunicationBypass(true)
            current == AudioManager.MODE_NORMAL && dolby.communicationBypass ->
                handler.postDelayed(restoreAfterCommunication, COMMUNICATION_RESTORE_DELAY_MS)
        }
    }

    /** Re-applies the stored mode soon, for example after the DAP lost its control. */
    fun requestReapply() = scheduleReapply()

    /** The DAP can fail to load early in boot, before the DMS service is up: try again. */
    private fun retryIfUnavailable(app: Context) {
        if (getMode(app) != MODE_DOLBY) return
        if (DolbyController.get(app).effectState().exists) {
            retries = 0
            return
        }
        if (retries++ >= MAX_RETRIES) {
            Log.e(TAG, "Dolby effect still unavailable after $MAX_RETRIES retries")
            return
        }
        handler.postDelayed({
            if (getMode(app) == MODE_DOLBY) DolbyController.get(app).reapply()
            retryIfUnavailable(app)
        }, RETRY_DELAY_MS)
    }

    /**
     * Reloading a DAP that crashes the audio service would leave the phone without sound for good.
     * Returns true when Dolby was turned off for that.
     */
    private fun stopDolbyIfCrashing(app: Context): Boolean {
        val now = SystemClock.elapsedRealtime()
        audioRestarts.addLast(now)
        while (now - audioRestarts.first() > AUDIO_RESTART_WINDOW_MS) audioRestarts.removeFirst()
        if (audioRestarts.size < MAX_AUDIO_RESTARTS || getMode(app) != MODE_DOLBY) return false
        Log.e(TAG, "Audio service restarted ${audioRestarts.size} times in a row, turning Dolby off")
        audioRestarts.clear()
        // The quick settings tile turns the last effect back on.
        prefs(app).edit().putInt(KEY_LAST_EFFECT, MODE_DOLBY).apply()
        setMode(app, MODE_OFF)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(app, R.string.dolby_stopped_after_crashes, Toast.LENGTH_LONG).show()
        }
        return true
    }

    private fun scheduleReapply(deviceChanged: Boolean = false) {
        if (deviceChanged) pendingDeviceChange = true
        handler.removeCallbacks(reapply)
        handler.postDelayed(reapply, REAPPLY_DELAY_MS)
    }

    private fun reapplyNow() {
        val app = appContext ?: return
        val deviceChanged = pendingDeviceChange
        pendingDeviceChange = false
        if (DolbyController.get(app).communicationBypass) {
            if (deviceChanged) pendingDeviceChange = true
            return
        }
        if (deviceChanged) deviceMemory(app).onOutputChanged()
        // The output switcher moves media without adding or removing a device.
        SpatialAudio.applyStereo(app)
        when (getMode(app)) {
            MODE_DOLBY -> {
                DolbyController.get(app).reapply()
                turnOrealityOff(app)
            }
            MODE_OREALITY -> if (deviceChanged) refreshOreality(app)
            MODE_OFF -> turnOrealityOff(app)
        }
    }

    private fun adoptInitialMode(app: Context) {
        if (hadLunarisDolbyTile(app)) {
            setMode(app, MODE_DOLBY)
            return
        }
        // Never written means AudioEffectCenter's own default, which is on, not a user choice.
        // Its service is no help here: on the speaker it always reports the effect as on.
        val enabled = Settings.System.getInt(app.contentResolver, OREALITY_SETTING, 0) != 0
        setMode(app, usable(app, if (enabled) MODE_OREALITY else MODE_OFF))
    }

    /**
     * LunarisDolby ran Dolby before this app and its settings went away with it. Its tile, which
     * stays in the Quick Settings list, is the only sign left that the user had Dolby in use.
     */
    private fun hadLunarisDolbyTile(app: Context): Boolean =
        Settings.Secure.getString(app.contentResolver, Settings.Secure.QS_TILES)
            ?.contains("(org.lunaris.dolby/") == true

    /**
     * On the speaker AudioEffectCenter enables AudioX with every playback, even when it is off and
     * reports so. Its own switch only covers headphones, so hold AudioX off with the test switch
     * too. Sent again with each playback, because a restarted AudioEffectCenter forgets it.
     */
    private fun turnOrealityOff(app: Context) {
        withOreality(app) { service, release ->
            if (service != null && getMode(app) != MODE_OREALITY) {
                switchOreality(service, false)
                app.sendBroadcastAsUser(orealityIntent(OREALITY_TURN_OFF), UserHandle.SYSTEM)
            }
            release()
        }
    }

    /**
     * Lifts the test switch, then turns the effect off and on: AudioEffectCenter skips a request
     * for the state it believes it is in, and held off it can believe AudioX is on.
     */
    private fun turnOrealityOn(app: Context) {
        withOreality(app) { service, release ->
            if (service == null || getMode(app) != MODE_OREALITY) {
                release()
                return@withOreality
            }
            val lifted = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (getMode(app) == MODE_OREALITY) switchOreality(service, false)
                    handler.postDelayed({
                        if (getMode(app) == MODE_OREALITY) switchOreality(service, true)
                        release()
                    }, OREALITY_SETTLE_MS)
                }
            }
            app.sendOrderedBroadcastAsUser(orealityIntent(OREALITY_TURN_ON), UserHandle.SYSTEM,
                null, lifted, handler, Activity.RESULT_OK, null, null)
        }
    }

    /** Turns the effect on for a new output, where AudioEffectCenter can start with it off. */
    private fun refreshOreality(app: Context) {
        withOreality(app) { service, release ->
            if (service != null && getMode(app) == MODE_OREALITY) switchOreality(service, true)
            release()
        }
    }

    private fun orealityIntent(action: String) = Intent(action)
        .setPackage(OREALITY_PACKAGE)
        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_RECEIVER_REGISTERED_ONLY)

    private fun switchOreality(service: IOplusEffectService, enabled: Boolean) {
        try {
            service.setEnabled(enabled)
        } catch (e: RemoteException) {
            Log.e(TAG, "AudioEffectCenter call failed", e)
        } catch (e: RuntimeException) {
            Log.e(TAG, "AudioEffectCenter call failed", e)
        }
    }

    /**
     * Binds AudioEffectCenter for [block], which gets null when it cannot be reached and runs the
     * second argument once it is done with the service.
     */
    private fun withOreality(
        app: Context,
        block: (service: IOplusEffectService?, release: () -> Unit) -> Unit,
    ) {
        if (!isOrealityAvailable(app)) {
            block(null) {}
            return
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                finish(IOplusEffectService.Stub.asInterface(binder))
            }

            override fun onNullBinding(name: ComponentName) = finish(null)

            override fun onBindingDied(name: ComponentName) = finish(null)

            override fun onServiceDisconnected(name: ComponentName) {}

            private var finished = false

            private fun finish(service: IOplusEffectService?) {
                handler.post {
                    if (finished) return@post
                    finished = true
                    block(service) {
                        try {
                            app.unbindService(this)
                        } catch (e: IllegalArgumentException) {
                            // already unbound
                        }
                    }
                }
            }
        }
        val intent = Intent(OREALITY_ACTION).setPackage(OREALITY_PACKAGE)
        val bound = try {
            app.bindServiceAsUser(intent, connection, Context.BIND_AUTO_CREATE, UserHandle.SYSTEM)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Cannot bind to AudioEffectCenter", e)
            false
        }
        if (!bound) {
            try {
                app.unbindService(connection)
            } catch (e: IllegalArgumentException) {
                // never bound
            }
            block(null) {}
        }
    }
}
