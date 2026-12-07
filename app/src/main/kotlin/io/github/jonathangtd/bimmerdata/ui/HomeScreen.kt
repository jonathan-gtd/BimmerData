/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jonathangtd.bimmerdata.R
import io.github.jonathangtd.bimmerdata.dashboard.ui.RoundIconButton
import io.github.jonathangtd.bimmerdata.vehicle.VehicleRepository

/** What the app is opened for: chosen on the home screen. */
enum class AppMode(@param:DrawableRes val icon: Int, @param:StringRes val title: Int, @param:StringRes val hint: Int, val available: Boolean = true) {
    Logging(R.drawable.ic_dashboard, R.string.home_logging, R.string.home_logging_hint),
    Faults(R.drawable.ic_faults, R.string.home_faults, R.string.home_faults_hint),
    Coding(R.drawable.ic_coding, R.string.home_coding, R.string.home_coding_hint),
    Expert(R.drawable.ic_tool32, R.string.home_expert, R.string.home_expert_hint),
    Programming(R.drawable.ic_upload, R.string.home_programming, R.string.home_programming_hint, available = false),
}

/**
 * The first screen: the car shown (tap: My cars, to change or add one) and what to do: logging
 * (dashboard, graphs, recording, profiles), faults, coding, EDIABAS jobs (Tool32, expert),
 * programming (later). Nothing talks to the car here (see [AppRoot]).
 */
@Composable
fun HomeScreen(onMode: (AppMode) -> Unit, onSettings: () -> Unit, onCars: () -> Unit) {
    val context = LocalContext.current
    val vehicles by remember { VehicleRepository.get(context).state }.collectAsStateWithLifecycle()
    val car = vehicles.current
    HomeContent(
        carLabel = car?.let { listOfNotNull(it.label, it.series).joinToString(" · ") },
        cars = vehicles.garage.vehicles.size,
        onMode = onMode, onSettings = onSettings, onCars = onCars,
    )
}

/** The home screen without its data (screenshots). */
@Composable
fun HomeContent(carLabel: String?, cars: Int, onMode: (AppMode) -> Unit, onSettings: () -> Unit, onCars: () -> Unit) {
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    LazyColumn(
        Modifier.fillMaxSize().background(Cockpit.Background).padding(top = insets.calculateTopPadding()),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = insets.calculateBottomPadding() + 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("BimmerData", color = Cockpit.Text, fontSize = 28.sp, fontFamily = BarlowCondensed, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                RoundIconButton(R.drawable.ic_settings, stringResource(R.string.nav_settings), onSettings)
            }
        }
        item(key = "car") {
            // the car shown: tap to change it (or to add the first one)
            Surface(
                Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onCars),
                color = Cockpit.Card, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, Cockpit.Border),
            ) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_profile), contentDescription = null, tint = Cockpit.Accent, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(carLabel ?: stringResource(R.string.home_no_car), color = Cockpit.Text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            stringResource(if (cars == 0) R.string.home_add_car else if (cars > 1) R.string.home_change_car else R.string.home_cars),
                            color = Cockpit.Muted, fontSize = 12.sp,
                        )
                    }
                    Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = Cockpit.Muted, modifier = Modifier.size(20.dp))
                }
            }
        }
        AppMode.entries.forEach { mode ->
            item(key = mode.name) { ModeCard(mode) { onMode(mode) } }
        }
    }
}

@Composable
private fun ModeCard(mode: AppMode, onClick: () -> Unit) {
    val enabled = mode.available
    Surface(
        Modifier.fillMaxWidth().heightIn(min = 88.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        color = Cockpit.Card,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Cockpit.Border),
    ) {
        Row(Modifier.padding(horizontal = 18.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(48.dp).background(if (enabled) Cockpit.Accent.copy(alpha = 0.14f) else Cockpit.Border, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(mode.icon), contentDescription = null, tint = if (enabled) Cockpit.Accent else Cockpit.Muted, modifier = Modifier.size(26.dp))
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(stringResource(mode.title), color = if (enabled) Cockpit.Text else Cockpit.Muted, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                Text(stringResource(mode.hint), color = Cockpit.Muted, fontSize = 13.sp)
            }
            if (enabled) Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = Cockpit.Muted, modifier = Modifier.size(20.dp))
        }
    }
}
