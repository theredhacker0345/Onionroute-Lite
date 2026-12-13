// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2024-2026 Ubaid ur Rehman and OnionRoute Lite contributors

package org.onionroute.lite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.onionroute.lite.service.KindnessService
import org.onionroute.lite.service.TorService
import org.onionroute.lite.service.TorVpnService
import org.onionroute.lite.util.IconSwitcher
import org.onionroute.lite.tor.BridgeConfig
import org.onionroute.lite.tor.TorCircuit
import org.onionroute.lite.ui.OnionRouteAppState
import org.onionroute.lite.ui.OnionRouteNavigation
import org.onionroute.lite.ui.theme.ConnectionState
import org.onionroute.lite.ui.theme.OnionRouteTheme

/**
 * Main activity for OnionRoute Lite — OnionRoute UI with Jetpack Compose.
 *
 * The entire UI is rendered through Compose using the OnionRoute design system:
 * OLED black (#000000), Jade accent (#00E5C4), Swiss precision typography.
 * ComponentActivity is required for Compose's setContent extension.
 */
class MainActivity : ComponentActivity() {

    private val tag = "MainActivity"

    private val appState = OnionRouteAppState()

    /**
     * Application-scoped coroutine scope. Lives for the lifetime of this
     * Activity (cleared in onDestroy). Used for fire-and-forget background
     * work that should NOT outlive the activity (e.g. bridge fetching).
     *
     * SupervisorJob so one failed child doesn't cancel siblings.
     */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * POST_NOTIFICATIONS runtime request (API 33+).
     *
     * The permission is declared in the manifest but was NEVER requested, so on
     * Android 13 and newer — which is essentially every phone shipped in the
     * target markets — it is denied by default. A denied POST_NOTIFICATIONS does
     * not stop the foreground service, but it does silently drop every
     * notification, which costs this app specifically:
     *   - the ongoing "Connected" indicator,
     *   - the "Disconnect" action, which exists ONLY in that notification, so
     *     the user cannot stop Tor from the shade at all,
     *   - "Reconnecting…", "VPN unavailable (reason)" and "VPN stopped" — the
     *     only user-visible signal that anything went wrong.
     * Several OEM ROMs also treat an absent notification as grounds for
     * stricter background handling, so this is not purely cosmetic.
     */
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // The battery-exemption prompt is chained HERE, after the permission
        // dialog is dismissed: launching both back-to-back on first connect
        // stacked two system dialogs on top of each other. Either outcome
        // (granted/denied) proceeds to it — it is a separate ask.
        maybeRequestBatteryExemption()
        if (granted) {
            appState.updateNotificationsBlocked(false)
        } else {
            // Not fatal, and NOT worth nagging about repeatedly: record it so
            // Settings can show an honest warning that the Disconnect button and
            // the connection indicator are unavailable.
            Log.w(tag, "POST_NOTIFICATIONS denied — no notification, no shade Disconnect action")
            appState.updateNotificationsBlocked(true)
        }
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) startVpn()
        else {
            appState.updateVpnMode(false)
            Toast.makeText(this, "VPN permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Constants.ACTION_STATUS_UPDATE -> handleStatusUpdate(intent)
                Constants.ACTION_BANDWIDTH_UPDATE -> handleBandwidthUpdate(intent)
                Constants.ACTION_KINDNESS_STATS -> handleKindnessStats(intent)
                Constants.ACTION_KINDNESS_UPDATE -> handleKindnessUpdate(intent)
                Constants.ACTION_EXIT_IP_UPDATE -> handleExitIpUpdate(intent)
                Constants.ACTION_CIRCUITS_UPDATE -> handleCircuitsUpdate(intent)
                Constants.ACTION_HEALTH_UPDATE -> {
                    val latency = intent.getLongExtra(Constants.EXTRA_HEALTH_LATENCY_MS, -1L)
                    runOnUiThread { appState.addHealthPoint(latency) }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(Constants.PREFS_NAME, MODE_PRIVATE)
        appState.updateVpnMode(prefs.getBoolean(Constants.PREF_VPN_ENABLED, false))
        // Tor runs in its own process and survives this activity's process
        // death; restore its state instead of defaulting to Disconnected
        // (which refused the VPN toggle — "Connect to Tor first" — while
        // Tor was actually up). Exit IP refills via the next broadcast.
        if (prefs.getBoolean(Constants.PREF_TOR_CONNECTED, false)) {
            appState.updateConnectionState(ConnectionState.Connected(""))
        }
        appState.updateKillSwitch(KillSwitch.isEnabledInPrefs(this))
        appState.updateAutoStart(prefs.getBoolean(Constants.PREF_AUTO_START, false))
        appState.updateSnowflake(prefs.getBoolean(Constants.PREF_SNOWFLAKE_ENABLED, false))
        appState.updateObfs4(prefs.getBoolean(Constants.PREF_OBFS4_ENABLED, false))
        appState.updateWebTunnel(prefs.getBoolean(Constants.PREF_WEBTUNNEL_ENABLED, false))
        appState.updateKindness(prefs.getBoolean(Constants.PREF_KINDNESS_ENABLED, false))

        // Load custom bridges from BridgeConfig
        val bridgeConfig = BridgeConfig(this)
        appState.updateCustomBridges(bridgeConfig.getCustomBridges())

        // ── Restore circuit viewer / exit country / kindness level ──
        appState.exitCountry = prefs.getString(Constants.PREF_EXIT_COUNTRY, "") ?: ""
        appState.kindnessCapacity = prefs.getInt(
            Constants.PREF_KINDNESS_CAPACITY, Constants.KINDNESS_CAPACITY_DEFAULT
        )

        // ── Restore camouflage icon preference ────────────────────
        val savedIconKey = prefs.getString(Constants.PREF_APP_ICON, "default") ?: "default"
        appState.updateCurrentIcon(savedIconKey)

        // RE-APPLY the saved choice, not just mirror it into the UI state.
        //
        // The launcher entry is whichever activity-alias is currently enabled,
        // and the manifest declares AliasDefault enabled with every camouflage
        // alias disabled. So the component-enabled state is the real source of
        // truth for what the launcher shows, while PREF_APP_ICON is only the
        // user's recorded intent.
        //
        // Those two can diverge: PackageManager resets component enabled states
        // on some OEMs after an app update, and a reinstall certainly clears
        // them. Without this call the launcher silently reverts to the onion
        // while Settings still shows "Quick Calc" selected — the camouflage
        // reporting itself as active while not being active, which is the worst
        // possible failure for the one feature whose entire purpose is not being
        // noticed. Re-applying on every start makes the state self-healing.
        //
        // getCurrentIcon() deliberately reads component state FIRST and only
        // then falls back to the preference, so guarding on that comparison
        // keeps this a no-op in the common case where the two already agree.
        val iconSwitcher = IconSwitcher(applicationContext)
        val desiredIcon = IconSwitcher.AppIcon.entries.firstOrNull { it.key == savedIconKey }
            ?: IconSwitcher.AppIcon.DEFAULT
        if (iconSwitcher.getCurrentIcon() != desiredIcon) {
            Log.i(tag, "Re-applying camouflage icon '${desiredIcon.key}' " +
                "(launcher currently shows '${iconSwitcher.getCurrentIcon().key}')")
            iconSwitcher.switchTo(desiredIcon)
        }

        // ── Wire appState callbacks to service commands ────────────
        appState.onVpnToggle = { enabled ->
            if (enabled) requestVpnPermission()
            else stopVpn()
        }
        appState.onKillSwitchToggle = { enabled ->
            KillSwitch.setEnabledInPrefs(this, enabled)
        }
        appState.onSnowflakeToggle = { enabled ->
            val p = getSharedPreferences(Constants.PREFS_NAME, MODE_PRIVATE)
            p.edit().putBoolean(Constants.PREF_SNOWFLAKE_ENABLED, enabled).apply()
            sendCommandToService(Constants.ACTION_TOGGLE_SNOWFLAKE)
        }
        appState.onObfs4Toggle = { enabled ->
            val p = getSharedPreferences(Constants.PREFS_NAME, MODE_PRIVATE)
            p.edit().putBoolean(Constants.PREF_OBFS4_ENABLED, enabled).apply()
            sendCommandToService(Constants.ACTION_TOGGLE_OBFS4)
        }
        appState.onWebTunnelToggle = { enabled ->
            val p = getSharedPreferences(Constants.PREFS_NAME, MODE_PRIVATE)
            p.edit().putBoolean(Constants.PREF_WEBTUNNEL_ENABLED, enabled).apply()
            sendCommandToService(Constants.ACTION_TOGGLE_WEBTUNNEL)
        }
        appState.onKindnessToggle = { enabled ->
            val p = getSharedPreferences(Constants.PREFS_NAME, MODE_PRIVATE)
            p.edit().putBoolean(Constants.PREF_KINDNESS_ENABLED, enabled).apply()
            if (enabled) KindnessService.start(this) else KindnessService.stop(this)
        }
        appState.onAutoStartToggle = { enabled ->
            val p = getSharedPreferences(Constants.PREFS_NAME, MODE_PRIVATE)
            p.edit().putBoolean(Constants.PREF_AUTO_START, enabled).apply()
        }
        // (Custom-bridge import is handled directly by BridgeScreen via
        // BridgeConfig; there is no MainActivity callback for it.)
        // ── Circuit Viewer ──────────────────────────────────────────
        appState.onRefreshCircuits = {
            sendCommandToService(Constants.ACTION_GET_CIRCUITS)
        }

        // ── Exit Country Selector ───────────────────────────────────
        // Persist the choice (generateTorrc writes it for future starts) and
        // ask TorService to apply it live to a connected session via SETCONF.
        appState.onExitCountryChange = { code ->
            prefs.edit().putString(Constants.PREF_EXIT_COUNTRY, code).apply()
            val intent = Intent(this, TorService::class.java).apply {
                action = Constants.ACTION_SET_EXIT_COUNTRY
                putExtra(Constants.EXTRA_EXIT_COUNTRY, code)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
        }

        // ── Kindness Donation Level ────────────────────────────────
        // Persist the -capacity value; if the proxy is running, restart it so
        // the new level applies immediately.
        appState.onKindnessCapacityChange = { capacity ->
            prefs.edit().putInt(Constants.PREF_KINDNESS_CAPACITY, capacity).apply()
            if (appState.isKindnessEnabled) {
                val intent = Intent(this, KindnessService::class.java).apply {
                    action = Constants.ACTION_RESTART_KINDNESS_PROXY
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
                else startService(intent)
            }
        }
        appState.onConnectToggle = {
            when (appState.connectionState) {
                is ConnectionState.Disconnected, is ConnectionState.Error -> startTor()
                is ConnectionState.Connected, is ConnectionState.Connecting -> stopTor()
            }
        }

        setContent {
            OnionRouteTheme {
                OnionRouteNavigation(appState = appState)
            }
        }

        // Register the status receiver in onCreate (not onResume) so we
        // don't miss broadcasts while the app is paused. Previously this
        // was in onResume/onPause which meant: if Tor broadcast CONNECTED
        // while the user had pressed Home, the broadcast was lost and the
        // UI showed stale CONNECTING state on resume.
        registerStatusReceiver()
    }

    override fun onDestroy() {
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
        // Cancel any in-flight background work (e.g. bridge fetching).
        appScope.cancel()
        super.onDestroy()
    }

    fun startTor() {
        // Notification permission first; the battery prompt is chained in
        // its result callback (see notificationPermissionLauncher) so the
        // two system dialogs never stack.
        maybeRequestNotificationPermission()
        appState.updateConnectionState(ConnectionState.Connecting(progress = 0))
        sendCommandToService(Constants.ACTION_START_TOR)
    }

    /**
     * One-time prompt to exempt the app from battery optimization.
     *
     * RELIABILITY: without the exemption, aggressive OEM battery managers
     * (MIUI, EMUI, ColorOS, …) kill the background tor process minutes after
     * screen-off — the #1 cause of "Tor randomly stops working" reports on
     * non-Pixel devices. The manifest already declares
     * REQUEST_IGNORE_BATTERY_OPTIMIZATIONS; this actually shows the system
     * dialog, exactly once, on the user's first manual connect (never during
     * boot/auto-start so we don't fight the OS from the background).
     */
    /**
     * Asks for POST_NOTIFICATIONS on API 33+, once, on a manual connect.
     *
     * Deliberately NOT requested on the boot or QS-tile paths: those run in the
     * background, where an activity result would never be delivered.
     */
    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            maybeRequestBatteryExemption()
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            appState.updateNotificationsBlocked(false)
            maybeRequestBatteryExemption()
            return
        }
        // Re-requesting after a denial is a no-op on Android, so the flag only
        // gates our own nagging, not the system dialog.
        notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun maybeRequestBatteryExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return

        val prefs = getSharedPreferences(Constants.PREFS_NAME, MODE_PRIVATE)
        if (prefs.getBoolean(Constants.PREF_BATTERY_PROMPT_SHOWN, false)) return
        prefs.edit().putBoolean(Constants.PREF_BATTERY_PROMPT_SHOWN, true).apply()

        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            // Some OEM ROMs strip the settings activity. Fall back silently, but
            // clear the latch so the prompt is offered again later — it was set
            // BEFORE startActivity, so a stripped activity (or a user dismissal)
            // would otherwise suppress it for the life of the install.
            Log.w(tag, "Battery exemption dialog unavailable: ${e.message}")
            prefs.edit().putBoolean(Constants.PREF_BATTERY_PROMPT_SHOWN, false).apply()
        }
    }

    fun stopTor() {
        appState.updateConnectionState(ConnectionState.Disconnected)
        sendCommandToService(Constants.ACTION_STOP_TOR)
        if (appState.isVpnMode) {
            stopVpn()
            appState.updateVpnMode(false)
        }
    }

    fun requestVpnPermission() {
        if (appState.connectionState !is ConnectionState.Connected) {
            Toast.makeText(this, "Connect to Tor first", Toast.LENGTH_SHORT).show()
            // Revert the VPN toggle UI to OFF without triggering the
            // onVpnToggle callback (which would call stopVpn() unnecessarily
            // — VPN was never started). We set isVpnMode directly instead
            // of using updateVpnMode(false) to avoid the callback chain:
            //   updateVpnMode(false) → onVpnToggle(false) → stopVpn()
            //     → updateVpnMode(false) → ... (wasteful, harmless but noisy)
            appState.isVpnMode = false
            return
        }
        val intent = VpnService.prepare(this)
        if (intent != null) {
            vpnPermissionLauncher.launch(intent)
        } else {
            startVpn()
        }
    }

    private fun startVpn() {
        appState.updateVpnMode(true)
        val p = getSharedPreferences(Constants.PREFS_NAME, MODE_PRIVATE)
        p.edit().putBoolean(Constants.PREF_VPN_ENABLED, true).apply()

        val intent = Intent(this, TorVpnService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        Toast.makeText(this, "VPN mode active", Toast.LENGTH_SHORT).show()
    }

    private fun stopVpn() {
        appState.updateVpnMode(false)
        val p = getSharedPreferences(Constants.PREFS_NAME, MODE_PRIVATE)
        p.edit().putBoolean(Constants.PREF_VPN_ENABLED, false).apply()

        val intent = Intent(this, TorVpnService::class.java)
        intent.action = Constants.ACTION_STOP_VPN
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        // Also tell TorService so its kill-switch drops VPN mode. Its
        // handler demotes/stops itself when Tor is idle (stopIfIdle), so
        // this trailing intent no longer resurrects a foreground service
        // after ACTION_STOP_TOR's stopSelfResult.
        sendCommandToService(Constants.ACTION_STOP_VPN)
    }

    private fun handleStatusUpdate(intent: Intent) {        // VPN state arrives on its OWN extra. EXTRA_VPN_STATUS previously had no
        // reader, so a revocation or a failed start surfaced as a generic
        // DISCONNECTED and the VPN toggle kept claiming to be on.
        intent.getStringExtra(Constants.EXTRA_VPN_STATUS)?.let { vpnStatus ->
            when (vpnStatus) {
                "ACTIVE" -> appState.updateVpnMode(true)
                "STARTING", "FAILED", "REVOKED" -> {
                    appState.updateVpnMode(false)
                    if (vpnStatus != "STARTING") {
                        Toast.makeText(
                            this,
                            if (vpnStatus == "REVOKED") "VPN permission revoked"
                            else "VPN failed to start",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

        val torStatus = intent.getStringExtra(Constants.EXTRA_TOR_STATUS) ?: "UNKNOWN"
        runOnUiThread {
            when (torStatus) {
                "CONNECTED" -> appState.updateConnectionState(
                    // exit IP is not queried — leave empty so UI shows just "CONNECTED"
                    ConnectionState.Connected(exitNodeIp = "")
                )
                "CONNECTING", "STARTING" -> appState.updateConnectionState(
                    ConnectionState.Connecting(progress = 0)
                )
                "BOOTSTRAPPING" -> {
                    // Tor control port is up; Tor is building circuits.
                    val progress = intent.getIntExtra(Constants.EXTRA_BOOTSTRAP_PROGRESS, 0)
                    appState.updateConnectionState(ConnectionState.Connecting(progress = progress))
                }
                "DISCONNECTED" -> appState.updateConnectionState(
                    ConnectionState.Disconnected
                )
                "ERROR" -> {
                    val errMsg = intent.getStringExtra("error_message") ?: "Unknown error"
                    appState.updateConnectionState(ConnectionState.Error(errMsg))
                }
            }
        }
    }

    private fun handleBandwidthUpdate(intent: Intent) {
        val speedDown = intent.getLongExtra(Constants.EXTRA_SPEED_DOWN, 0)
        val speedUp = intent.getLongExtra(Constants.EXTRA_SPEED_UP, 0)
        val totalDown = intent.getLongExtra(Constants.EXTRA_BYTES_DOWN, 0)
        val totalUp = intent.getLongExtra(Constants.EXTRA_BYTES_UP, 0)

        runOnUiThread {
            appState.updateBandwidth(
                upload = formatSpeed(speedUp),
                download = formatSpeed(speedDown),
                totalUp = formatBytes(totalUp),
                totalDown = formatBytes(totalDown)
            )
            appState.addSpeedDataPoint(speedDown.toFloat())
        }
    }

    private fun handleExitIpUpdate(intent: Intent) {
        val ip = intent.getStringExtra(Constants.EXTRA_EXIT_IP) ?: ""
        runOnUiThread {
            appState.updateExitIp(ip)
        }
    }

    private fun handleKindnessStats(intent: Intent) {
        val dataDonated = intent.getLongExtra(Constants.EXTRA_KINDNESS_DATA_DONATED, 0)
        val peopleNow = intent.getLongExtra(Constants.EXTRA_KINDNESS_PEOPLE_NOW, 0)
        val peopleTotal = intent.getLongExtra(Constants.EXTRA_KINDNESS_PEOPLE_TOTAL, 0)

        val prefs = getSharedPreferences(Constants.PREFS_NAME, MODE_PRIVATE)
        val sessionStart = prefs.getLong(Constants.PREF_KINDNESS_SESSION_START, 0L)

        runOnUiThread {
            appState.updateKindnessStats(
                dataDonated = dataDonated,
                peopleNow = peopleNow,
                peopleTotal = peopleTotal,
                sessionStart = sessionStart
            )
        }
    }

    /**
     * KindnessService broadcasts its actual active/inactive state (e.g. when
     * the proxy process dies and restarts fail, or after a clean stop).
     * This was previously broadcast but never listened to. We update the UI
     * state SILENTLY (no service command re-trigger) to avoid a feedback
     * loop of start/stop intents.
     */
    private fun handleKindnessUpdate(intent: Intent) {
        val active = intent.getBooleanExtra(Constants.EXTRA_KINDNESS_ACTIVE, false)
        runOnUiThread {
            appState.updateKindnessState(active)
        }
    }

    /** Circuit Viewer: TorService broadcasts the parsed circuit list as JSON. */
    private fun handleCircuitsUpdate(intent: Intent) {
        val json = intent.getStringExtra(Constants.EXTRA_CIRCUITS_JSON)
        val circuits = TorCircuit.fromJsonArray(json)
        runOnUiThread {
            appState.updateCircuits(circuits)
        }
    }

    private fun sendCommandToService(action: String) {
        val intent = Intent(this, TorService::class.java).apply { this.action = action }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun registerStatusReceiver() {
        val filter = IntentFilter().apply {
            addAction(Constants.ACTION_STATUS_UPDATE)
            addAction(Constants.ACTION_BANDWIDTH_UPDATE)
            addAction(Constants.ACTION_EXIT_IP_UPDATE)
            addAction(Constants.ACTION_KINDNESS_STATS)
            addAction(Constants.ACTION_KINDNESS_UPDATE)
            addAction(Constants.ACTION_CIRCUITS_UPDATE)
            addAction(Constants.ACTION_HEALTH_UPDATE)
        }
        // ContextCompat.registerReceiver, NOT the platform 3-arg overload.
        //
        // These seven broadcasts drive connection state, the exit IP, and the
        // kill-switch banner, and they are unprotected — any app on the device
        // can send them. RECEIVER_NOT_EXPORTED keeps them app-private.
        //
        // The previous code branched on SDK_INT >= 33 and called the platform
        // 3-arg registerReceiver. That was wrong twice over:
        //   - The platform flags overload only exists from API 26, so the guarded
        //     branch was the only place it could legally be called.
        //   - Between API 26 and 32 the else branch registered with no flag at
        //     all, leaving the receiver open to spoofed broadcasts on eight
        //     Android versions, including the ones this app most targets.
        //
        // ContextCompat does the version dispatch internally, so one call is
        // correct on every supported API level (23+) and no guard is needed.
        ContextCompat.registerReceiver(
            this, statusReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun formatSpeed(bytesPerSec: Long): String = when {
        bytesPerSec >= 1_048_576 -> "%.1f MB/s".format(bytesPerSec / 1_048_576.0)
        bytesPerSec >= 1024 -> "%.1f KB/s".format(bytesPerSec / 1024.0)
        bytesPerSec > 0 -> "$bytesPerSec B/s"
        else -> "0 KB/s"
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_073_741_824 -> "%.1f GB".format(bytes / 1_073_741_824.0)
        bytes >= 1_048_576 -> "%.1f MB".format(bytes / 1_048_576.0)
        bytes >= 1024 -> "%.1f KB".format(bytes / 1024.0)
        bytes > 0 -> "$bytes B"
        else -> "0 B"
    }
}
