package com.muses.handler

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.service.notification.NotificationListenerService

/**
 * Keeps the listener service alive. Android (and phone makers' battery managers) can quietly stop a
 * notification listener after a few hours and then never start it again, while the setting still says
 * "allowed". This is the way back that does not need the person to switch access off and on again.
 */
object Rebind {

    fun accessGranted(context: Context): Boolean {
        val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
        return enabled.contains(ComponentName(context, HandlerService::class.java).flattenToString())
    }

    /**
     * Makes sure the service is running. Asks Android to rebind it first; if it is still not up, flips
     * the component off and on, which forces a fresh bind. Blocks for a few seconds: call it off the
     * main thread. [force] skips the "already running" shortcut (the Restart button).
     */
    fun ensureRunning(context: Context, force: Boolean = false) {
        if (!accessGranted(context)) return
        if (HandlerService.connected && !force) return
        val component = ComponentName(context, HandlerService::class.java)
        runCatching { NotificationListenerService.requestRebind(component) }
        if (!force && waitForConnection(8_000)) return
        val packages = context.packageManager
        runCatching {
            packages.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            packages.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        }
        if (!waitForConnection(6_000)) runCatching { NotificationListenerService.requestRebind(component) }
    }

    private fun waitForConnection(ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (HandlerService.connected) return true
            Thread.sleep(250)
        }
        return HandlerService.connected
    }
}
