package io.paila.bridge.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build

/**
 * Helpers for checking and launching PAILA's on-device companion apps (Termux, Termux:Boot,
 * TTS engine, and the optional ADB support tunnel). Compatible with minSdk 26+.
 */
object SetupCompanionHelper {

    const val PKG_TERMUX = "com.termux"
    const val PKG_TERMUX_BOOT = "com.termux.boot"
    const val PKG_ADB_TUNNEL = "ch.heuscher.adbtunnel"
    private const val ADB_TUNNEL_ACTIVITY = "ch.heuscher.adbtunnel.TunnelActivity"

    fun isPackageInstalled(context: Context, pkg: String): Boolean = try {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: Exception) {
        false
    }

    fun hasTtsEngine(context: Context): Boolean = try {
        val pm = context.packageManager
        val intent = Intent("android.intent.action.TTS_SERVICE")
        val services = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(intent, 0)
        }
        services.isNotEmpty()
    } catch (_: Exception) {
        false
    }

    fun launchPackage(context: Context, pkg: String): Boolean {
        return try {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun startSupportTunnel(context: Context): Boolean {
        if (!isPackageInstalled(context, PKG_ADB_TUNNEL)) return false
        return try {
            val intent = Intent().apply {
                component = ComponentName(PKG_ADB_TUNNEL, ADB_TUNNEL_ACTIVITY)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            launchPackage(context, PKG_ADB_TUNNEL)
        }
    }

    fun openUrl(context: Context, url: String): Boolean = try {
        val uri = Uri.parse(url.trim())
        val scheme = uri.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
            false
        } else {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }
    } catch (_: Exception) {
        false
    }

    /**
     * Opens Google's consumer account signup directly in the browser for DIY PAILA setup.
     * Avoids Android's Settings.ACTION_ADD_ACCOUNT first because Device-Owner devices
     * (isOrganizationOwnedDevice=true) force GMS MinuteMaid into a Workspace/Work-only login.
     */
    fun openAddGoogleAccount(context: Context): Boolean {
        if (openUrl(context, "https://accounts.google.com/signup")) return true
        return try {
            val intent = Intent(android.provider.Settings.ACTION_ADD_ACCOUNT).apply {
                putExtra(android.provider.Settings.EXTRA_ACCOUNT_TYPES, arrayOf("com.google"))
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
