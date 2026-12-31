/*
 * SPDX-FileCopyrightText: 2025 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.device.settings.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.android.axion.compose.preferences.ClickablePreference
import com.android.axion.compose.preferences.PreferenceGroup
import com.android.axion.compose.preferences.SwitchPreference
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.lineageos.device.settings.Constants
import org.lineageos.device.settings.R
import org.lineageos.device.settings.bypasschrg.BypassChargingController
import org.lineageos.device.settings.bypasschrg.BypassChargingManager
import org.lineageos.device.settings.ui.AppIcon
import org.lineageos.device.settings.ui.OnResume
import org.lineageos.device.settings.ui.PrefIcon
import org.lineageos.device.settings.ui.SettingsScroll
import org.lineageos.device.settings.ui.appLabel
import org.lineageos.device.settings.ui.picker.AppPickerDialog
import org.lineageos.device.settings.ui.picker.ConfirmDeleteDialog
import org.lineageos.device.settings.utils.AppListManager

@Composable
fun BypassChargingScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val controller = remember { BypassChargingController.getInstance(context) }
    val appList = remember {
        AppListManager(context, Constants.KEY_BYPASS_CHARGING_APPS) {
            BypassChargingManager.notifyStateChanged(context, controller.state)
        }.also { it.refreshAppList() }
    }
    val supported = controller.isBypassChargingSupported
    var enabled by remember {
        mutableStateOf(controller.bypassChargingStatus != Constants.BYPASS_OFF)
    }
    var waiting by remember { mutableStateOf(false) }
    var level by remember { mutableIntStateOf(controller.globalBypassLevel) }
    var packages by remember { mutableStateOf(appList.appList.keys.toList()) }
    var showPicker by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<String?>(null) }

    fun refreshState() {
        val status = controller.bypassChargingStatus
        enabled = status != Constants.BYPASS_OFF
        level = controller.globalBypassLevel
        // Unplugged above that level it also waits, but only for the charger
        waiting = status == Constants.BYPASS_WAITING && controller.currentBatteryLevel < level
    }

    fun refreshPackages() {
        appList.refreshAppList()
        packages = appList.appList.keys.toList()
    }

    OnResume { refreshPackages() }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                // Also changes with the battery level, the tile and the notification
                refreshState()
                delay(2000)
            }
        }
    }

    val listedPackages = packages

    SettingsScroll(contentPadding) {
        PreferenceGroup(title = stringResource(R.string.bypass_charging_category_title)) {
            item {
                SwitchPreference(
                    title = stringResource(R.string.bypass_charging_title),
                    summary = when {
                        !supported -> stringResource(R.string.bypass_charging_unavailable)
                        waiting -> stringResource(
                            R.string.bypass_charging_waiting_for_target, level,
                        )
                        else -> stringResource(R.string.bypass_charging_summary)
                    },
                    checked = enabled,
                    enabled = supported,
                    customIcon = { PrefIcon(R.drawable.ic_bypass_charging) },
                    onCheckedChange = { enable ->
                        if (enable) controller.enableBypassCharging()
                        else controller.disableBypassCharging()
                        refreshState()
                    },
                )
            }
        }

        PreferenceGroup(title = stringResource(R.string.bypass_charging_app_picker_title)) {
            item {
                ClickablePreference(
                    title = stringResource(R.string.add_bypass_charging_package_title),
                    customIcon = { PrefIcon(R.drawable.ic_add) },
                    onClick = { showPicker = true },
                )
            }
            listedPackages.forEach { pkg ->
                item {
                    ClickablePreference(
                        title = appLabel(context, pkg).ifEmpty { pkg },
                        summary = pkg,
                        customIcon = { AppIcon(pkg) },
                        onClick = { pendingDelete = pkg },
                    )
                }
            }
        }

        Text(
            text = stringResource(R.string.bypass_charging_info_title),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier,
        )
    }

    if (showPicker) {
        AppPickerDialog(
            title = stringResource(R.string.add_app),
            excluded = packages.toSet() + context.packageName,
            onPick = { pkg ->
                appList.addApp(pkg)
                refreshPackages()
                showPicker = false
            },
            onDismiss = { showPicker = false },
        )
    }
    val toDelete = pendingDelete
    if (toDelete != null) {
        ConfirmDeleteDialog(
            onConfirm = {
                appList.removeApp(toDelete)
                refreshPackages()
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null },
        )
    }
}
