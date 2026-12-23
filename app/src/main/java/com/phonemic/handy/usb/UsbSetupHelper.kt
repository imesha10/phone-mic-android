package com.phonemic.handy.usb

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings

enum class UsbSetupBannerState {
    NEED_DEV_OPTIONS,
    NEED_USB_DEBUGGING,
    TIP_ADB_TIMEOUT,
    ALL_READY
}

object UsbSetupHelper {

    const val PREF_KEY_ENABLE_ADB = "enable_adb"
    const val PREF_KEY_ADB_AUTH_TIMEOUT = "adb_authorization_timeout"
    private const val DEFAULT_ADB_TIMEOUT_MS = 604_800_000L

    fun isDeveloperOptionsEnabled(context: Context): Boolean {
        return try {
            Settings.Global.getInt(
                context.contentResolver,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                0
            ) == 1
        } catch (_: Exception) {
            false
        }
    }

    fun isUsbDebuggingEnabled(context: Context): Boolean {
        return try {
            Settings.Global.getInt(
                context.contentResolver,
                Settings.Global.ADB_ENABLED,
                0
            ) == 1
        } catch (_: Exception) {
            false
        }
    }

    fun isAdbTimeoutDisabled(context: Context): Boolean {
        return try {
            Settings.Global.getLong(
                context.contentResolver,
                "adb_allowed_connection_time",
                DEFAULT_ADB_TIMEOUT_MS
            ) == 0L
        } catch (_: SecurityException) {
            // Do not nag if an OEM ROM blocks reading this secure/global value.
            true
        } catch (_: Exception) {
            true
        }
    }

    fun evaluateBannerState(context: Context, timeoutTipDismissed: Boolean): UsbSetupBannerState {
        if (!isDeveloperOptionsEnabled(context)) {
            return UsbSetupBannerState.NEED_DEV_OPTIONS
        }
        if (!isUsbDebuggingEnabled(context)) {
            return UsbSetupBannerState.NEED_USB_DEBUGGING
        }
        if (!timeoutTipDismissed && !isAdbTimeoutDisabled(context)) {
            return UsbSetupBannerState.TIP_ADB_TIMEOUT
        }
        return UsbSetupBannerState.ALL_READY
    }

    fun openAboutPhone(context: Context) {
        val intent = Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            context.startActivity(
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /**
     * Jumps directly into Android Developer Options scrolled to and flash-highlighting
     * the requested preference key (works on both Samsung One UI and AOSP/Pixel).
     */
    fun openDeveloperSettingHighlighted(context: Context, preferenceKey: String) {
        val args = Bundle().apply {
            putString(":settings:fragment_args_key", preferenceKey)
        }
        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            putExtra(":settings:fragment_args_key", preferenceKey)
            putExtra(":settings:show_fragment_args", args)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
                context.startActivity(
                    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }
}
