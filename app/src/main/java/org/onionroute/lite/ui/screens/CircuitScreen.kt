// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2024-2026 Ubaid ur Rehman and OnionRoute Lite contributors

package org.onionroute.lite.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.onionroute.lite.tor.TorCircuit
import org.onionroute.lite.ui.OnionRouteAppState
import org.onionroute.lite.ui.theme.ConnectionState
import org.onionroute.lite.ui.theme.OnionRouteColors
import org.onionroute.lite.ui.theme.OnionRouteTypography
import org.onionroute.lite.ui.theme.SyneFontFamily

/**
 * Circuit Viewer — shows the live Tor circuits (entry → middle → exit hops)
 * fetched from the control port's `GETINFO circuit-status`.
 *
 * Auto-refreshes every 5s while visible. Orbot removed this view; it's one
 * of the most-requested transparency features.
 */
@Composable
fun CircuitScreen(appState: OnionRouteAppState) {
    // Auto-refresh, gated on the screen being VISIBLE.
    //
    // The previous `LaunchedEffect(Unit) { while (true) { … delay(5000) } }` was
    // scoped to the COMPOSITION, and the old comment claimed "cancelled
    // automatically when the user navigates away — no leaks". True for
    // navigation, false for the case that matters most: the composition survives
    // screen-off and the Home button, so the loop kept running with the app in
    // the background.
    //
    // Each iteration is not cheap. It crosses a process boundary into
    // TorService, takes requestLock on the shared control connection for a
    // `GETINFO circuit-status` with a 10s latch timeout, and sends a broadcast
    // that MainActivity parses on every delivery. A user who opens the Circuit
    // Viewer and then locks the phone — entirely plausible, since the point of
    // the screen is to watch a circuit build — paid 17,280 of those per day.
    //
    // Tor circuits rotate on the order of minutes, not seconds, so the cadence
    // is also relaxed to 15s: for a screen documenting a multi-hop route, a
    // 15s refresh is indistinguishable from live and costs a third as much.
    // Auto-refresh, gated on the screen being VISIBLE.
    //
    // The previous `LaunchedEffect(Unit) { while (true) { … delay(5000) } }` was
    // scoped to the COMPOSITION, and the old comment claimed "cancelled
    // automatically when the user navigates away — no leaks". True for
    // navigation, false for the case that matters: the composition survives
    // screen-off and the Home button, so the loop kept running in the
    // background.
    //
    // Each iteration is not cheap. It crosses into TorService, takes
    // requestLock on the shared control connection for a `GETINFO
    // circuit-status` with a 10s latch timeout, and broadcasts a payload
    // MainActivity parses on delivery. A user who opens the Circuit Viewer and
    // then locks the phone paid 17,280 of those per day.
    //
    // repeatOnLifecycle(STARTED) suspends the loop while the screen is not
    // started and restarts it on return, which is exactly the intended
    // behaviour — and unlike a hand-rolled observer it cannot leak one.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                appState.onRefreshCircuits?.invoke()
                delay(CIRCUIT_POLL_INTERVAL_MS)
            }
        }
    }

    // Clock backing the per-card "age" labels.
    //
    // Bucketed to MINUTES_AGE_RESOLUTION rather than ticking every second.
    // nowMs was passed to all MAX_SHOWN cards, so each tick recomposed and
    // re-measured every visible card: ~20 layout passes plus per-card
    // buildList/joinToString/TextStyle.copy allocations, once a second, for as
    // long as the user watched the screen.
    //
    // Age is rendered in seconds below one minute, then minutes, then hours
    // and days. Quantising the clock to 30s means a sub-minute age label is at
    // most half a minute stale — imperceptible — while cutting the
    // recomposition rate by 30x. Anything coarser would visibly lag.
    var nowBucket by remember { mutableLongStateOf(ageBucket(System.currentTimeMillis())) }
    LaunchedEffect(Unit) {
        while (true) {
            nowBucket = ageBucket(System.currentTimeMillis())
            delay(AGE_BUCKET_MS)
        }
    }
    // Round the bucket UP to its next boundary. Dividing down and multiplying
    // back floors, so nowMs was always <= the real time and only ever jumped
    // once per bucket. Combined with CircuitCard's coerceAtLeast(0) that pinned
    // every sub-minute age to "0s ago" for up to 30s at a time — and Tor
    // circuits are usually seconds old, so the common case was a frozen label,
    // which is the opposite of what the bucketing was meant to achieve.
    val nowMs = (nowBucket + 1) * AGE_BUCKET_MS

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(OnionRouteColors.Black)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp)
    ) {
        Spacer(modifier = Modifier.height(48.dp))

        // ── Header ──────────────────────────────────────────────
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "\u2190",
                color = OnionRouteColors.TextSecondary,
                fontSize = 24.sp,
                fontFamily = SyneFontFamily,
                modifier = Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { appState.navigateBack() }
            )
            Spacer(modifier = Modifier.width(16.dp))
            Text(
                text = "CIRCUITS",
                style = OnionRouteTypography.HeadlineMedium.copy(color = OnionRouteColors.TextPrimary)
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Live paths your traffic takes through the Tor network",
            style = OnionRouteTypography.LabelSmall.copy(color = OnionRouteColors.TextSecondary)
        )

        Spacer(modifier = Modifier.height(24.dp))

        val circuits = appState.circuits
        if (circuits.isEmpty()) {
            val hint = when (appState.connectionState) {
                is ConnectionState.Connected ->
                    "No circuit information yet — tor is still building circuits…"
                else ->
                    "Connect to Tor to see live circuits."
            }
            Text(
                text = hint,
                style = OnionRouteTypography.BodyMedium.copy(color = OnionRouteColors.TextSecondary),
                modifier = Modifier.padding(vertical = 32.dp)
            )
        } else {
            circuits.take(MAX_SHOWN).forEach { circuit ->
                CircuitCard(circuit = circuit, nowMs = nowMs)
                Spacer(modifier = Modifier.height(10.dp))
            }
            if (circuits.size > MAX_SHOWN) {
                Text(
                    text = "+ ${circuits.size - MAX_SHOWN} more internal circuits",
                    style = OnionRouteTypography.LabelSmall.copy(color = OnionRouteColors.TextTertiary),
                    modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
                )
            }
        }

        item0Spacer()
    }
}

/**
 * How often to re-read `GETINFO circuit-status` while the screen is visible.
 *
 * Tor circuits are built and rotated over minutes, so a 5s poll was spending a
 * control-port round trip and a broadcast to redraw a picture that had not
 * changed. 15s is visually indistinguishable for a route diagram.
 */
private const val CIRCUIT_POLL_INTERVAL_MS = 15_000L

private const val MAX_SHOWN = 20

/**
 * Resolution of the "age" clock, in ms.
 *
 * Bounds how stale an age label can be to 30s while cutting the per-card
 * recomposition rate from 1Hz to once per 30s. Sub-minute ages are shown in
 * whole seconds, so this is the trade between an imperceptible lag and 20
 * avoided re-layouts every second.
 */
private const val AGE_BUCKET_MS = 30_000L

/**
 * Quantises [now] to a bucket index that ADVANCES at each bucket boundary.
 *
 * Rounding up means `(bucket + 1) * AGE_BUCKET_MS` is >= `now`, so an age
 * computed from it is never more than one bucket stale and never negative for a
 * circuit that genuinely exists.
 */
private fun ageBucket(now: Long): Long =
    (now + AGE_BUCKET_MS - 1) / AGE_BUCKET_MS

/** Bottom scroll padding (kept as a helper for readability). */
@Composable
private fun item0Spacer() {
    Spacer(modifier = Modifier.height(32.dp))
}

@Composable
private fun CircuitCard(circuit: TorCircuit, nowMs: Long) {
    val statusColor = when (circuit.status) {
        "BUILT" -> OnionRouteColors.Jade
        "EXTENDED", "LAUNCHED" -> OnionRouteColors.StatusAmber
        "FAILED", "CLOSED" -> OnionRouteColors.StatusRed
        else -> OnionRouteColors.BorderMid
    }

    val ageText = if (circuit.timeCreatedMs > 0) {
        val ageSec = ((nowMs - circuit.timeCreatedMs) / 1000L).coerceAtLeast(0)
        when {
            ageSec < 60 -> "${ageSec}s ago"
            ageSec < 3600 -> "${ageSec / 60}m ago"
            else -> "${ageSec / 3600}h ago"
        }
    } else ""

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(OnionRouteColors.Surface2)
            .border(1.dp, OnionRouteColors.BorderSubtle, RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (circuit.isActive) statusColor else statusColor.copy(alpha = 0.5f))
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "#${circuit.id}",
                    style = OnionRouteTypography.LabelMedium.copy(color = OnionRouteColors.TextSecondary)
                )
            }
            Text(
                text = circuit.status,
                fontSize = 11.sp,
                fontFamily = SyneFontFamily,
                color = statusColor
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (circuit.hops.isNotEmpty()) {
            Text(
                text = circuit.hops.joinToString("  \u2192  "),
                style = OnionRouteTypography.BodyMedium.copy(color = OnionRouteColors.TextPrimary)
            )
        } else {
            Text(
                text = "Building path\u2026",
                style = OnionRouteTypography.BodyMedium.copy(color = Color(0xFF6B7280))
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        val metaParts = buildList {
            add(circuit.purpose)
            if (ageText.isNotEmpty()) add(ageText)
        }
        Text(
            text = metaParts.joinToString("  \u00b7  "),
            style = OnionRouteTypography.LabelSmall.copy(color = OnionRouteColors.TextTertiary)
        )
    }
}
