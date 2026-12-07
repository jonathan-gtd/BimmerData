/*
 * BimmerData - Copyright (C) 2026 Jonathan GATARD - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.ui

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jonathangtd.bimmerdata.R
import io.github.jonathangtd.bimmerdata.cars.CarTabScreen
import io.github.jonathangtd.bimmerdata.cars.CarsScreen
import io.github.jonathangtd.bimmerdata.dashboard.ui.DashboardScreen
import io.github.jonathangtd.bimmerdata.faults.FaultsScreen
import io.github.jonathangtd.bimmerdata.graph.ui.GraphScreen
import io.github.jonathangtd.bimmerdata.settings.ApiDocsScreen
import io.github.jonathangtd.bimmerdata.settings.AppServices
import io.github.jonathangtd.bimmerdata.settings.AutoConnect
import io.github.jonathangtd.bimmerdata.settings.SettingsScreen

/** [needsCar]: hidden while there is no car (they show a car's profile or faults). */
enum class AppTab(@param:DrawableRes val icon: Int, @param:StringRes val label: Int, val needsCar: Boolean = false) {
    Dashboard(R.drawable.ic_dashboard, R.string.nav_dashboard, needsCar = true),
    Graph(R.drawable.ic_graph, R.string.nav_graph, needsCar = true),
    Car(R.drawable.ic_profile, R.string.nav_profiles),
    Settings(R.drawable.ic_settings, R.string.nav_settings),
}

/**
 * At start the home screen ([HomeScreen]): the car shown and the modes. Nothing talks to the car
 * there: leaving a mode for the home screen disconnects, and the automatic connections (cable
 * plugged in, Bluetooth adapter) only start when a mode is opened ([AutoConnect]).
 *
 * Modes: Logging (dashboard, graphs, profiles, settings: the bottom bar, hidden while editing the
 * dashboard layout), Faults, Coding, EDIABAS jobs (Tool32), Programming (later). Tool32, the API
 * documentation, My cars and the settings are secondary screens ([AppOverlay]) opened through
 * [LocalAppNavigator]. Without any car only the Profiles and Settings tabs are there
 * ([AppTab.needsCar]): a profile belongs to a car, so the car comes first.
 */
@Composable
fun AppRoot() {
    // what the app is used for, chosen on the home screen at each start
    var mode by rememberSaveable { mutableStateOf<AppMode?>(null) }
    // coding opened from another mode (an ECU's menu in Faults): back returns there
    var codingFrom by rememberSaveable { mutableStateOf<AppMode?>(null) }
    var tab by rememberSaveable { mutableStateOf(AppTab.Dashboard) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var overlay by rememberSaveable { mutableStateOf<AppOverlay?>(null) }
    var tool32Sgbd by rememberSaveable { mutableStateOf<String?>(null) }
    var codingSgbd by rememberSaveable { mutableStateOf<String?>(null) }
    val holder = rememberSaveableStateHolder()
    val navigator = remember {
        AppNavigator(
            openTool32 = { sgbd -> tool32Sgbd = sgbd; overlay = AppOverlay.Tool32 },
            openCoding = { sgbd -> codingSgbd = sgbd; overlay = null; codingFrom = mode; mode = AppMode.Coding },
            openApiDocs = { overlay = AppOverlay.ApiDocs },
            openCar = { overlay = null; tab = AppTab.Car; mode = AppMode.Logging },
            openDashboard = { overlay = null; tab = AppTab.Dashboard; mode = AppMode.Logging },
            openCars = { overlay = AppOverlay.Cars },
            openEvents = { overlay = AppOverlay.Events },
        )
    }
    // Leaving a mode: back to the mode coding was opened from, or to the home screen, which cuts the
    // communication with the car: asked first when connected (or connecting).
    val context0 = LocalContext.current
    val live = remember { io.github.jonathangtd.bimmerdata.live.LiveRepository.get(context0) }
    val connection by live.connection.collectAsStateWithLifecycle()
    val recording by remember { live.recorder.state }.collectAsStateWithLifecycle()
    var confirmHome by remember { mutableStateOf(false) }
    fun leaveMode() {
        val back = if (mode == AppMode.Coding) codingFrom else null
        codingFrom = null
        when {
            back != null -> mode = back
            connection is io.github.jonathangtd.bimmerdata.live.LiveConnection.Connected ||
                connection is io.github.jonathangtd.bimmerdata.live.LiveConnection.Connecting -> confirmHome = true
            else -> mode = null
        }
    }
    if (confirmHome) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmHome = false },
            containerColor = Cockpit.Card,
            title = { Text(stringResource(R.string.home_leave_title)) },
            text = {
                Text(
                    stringResource(R.string.home_leave_text) +
                        if (recording.recording) "\n" + stringResource(R.string.home_leave_recording) else "",
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { confirmHome = false; mode = null }) {
                    Text(stringResource(R.string.home_leave_ok), color = Cockpit.Danger)
                }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirmHome = false }) { Text(stringResource(R.string.home_leave_stay)) } },
        )
    }
    // Back: closes a secondary screen, else leaves the mode (see leaveMode)
    BackHandler(enabled = overlay == null && mode != null) { leaveMode() }
    BackHandler(enabled = overlay != null) { overlay = null }
    // Portrait everywhere, except the Graph tab which follows the phone (a wider time axis);
    // FULL_USER respects the system auto-rotate setting. In landscape the graph takes the whole screen.
    val activity = LocalActivity.current
    val graphShown = overlay == null && mode == AppMode.Logging && tab == AppTab.Graph
    SideEffect {
        val wanted = if (graphShown) ActivityInfo.SCREEN_ORIENTATION_FULL_USER else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        if (activity != null && activity.requestedOrientation != wanted) activity.requestedOrientation = wanted
    }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val barVisible = overlay == null && mode == AppMode.Logging && !(editing && tab == AppTab.Dashboard) && !(graphShown && landscape)
    // REST API server and USB auto-connect follow the settings for the whole process life.
    val context = LocalContext.current
    LaunchedEffect(Unit) { AppServices.start(context) }
    // home screen: no communication with the car; a mode: the automatic connections may start
    val inMode = mode != null && mode != AppMode.Programming
    LaunchedEffect(inMode) { if (inMode) AutoConnect.enterMode(context) else AutoConnect.leaveMode(context) }
    // No car: the tabs that show a car's profile or faults are hidden; the one shown goes to Profiles.
    val hasCar by remember { io.github.jonathangtd.bimmerdata.vehicle.VehicleRepository.get(context).state }
        .collectAsStateWithLifecycle().let { s -> remember { derivedStateOf { s.value.garage.vehicles.isNotEmpty() } } }
    val tabs = AppTab.entries.filter { hasCar || !it.needsCar }
    LaunchedEffect(hasCar) { if (tab !in tabs) tab = AppTab.Car }
    Column(Modifier.fillMaxSize().background(Cockpit.Background)) {
        // While the bottom bar is shown it owns the navigation bar inset.
        Box(Modifier.fillMaxWidth().weight(1f).then(if (barVisible) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier)) {
            CompositionLocalProvider(LocalAppNavigator provides navigator) {
                when (overlay) {
                    AppOverlay.Tool32 -> Tool32Screen(initialSgbd = tool32Sgbd, onBack = { overlay = null })
                    AppOverlay.ApiDocs -> ApiDocsScreen(onBack = { overlay = null })
                    // a car chosen: back to the Profiles tab when opened from it, else to the dashboard
                    AppOverlay.Events -> io.github.jonathangtd.bimmerdata.events.ui.EventsScreen(onBack = { overlay = null })
                    // a car chosen: back to the home screen, or to the dashboard (Profiles tab: stays there)
                    AppOverlay.Cars -> CarsScreen(onBack = { overlay = null }, onShown = { overlay = null; if (mode == AppMode.Logging && tab != AppTab.Car) tab = AppTab.Dashboard })
                    AppOverlay.Settings -> SettingsScreen()
                    null -> when (mode) {
                        null -> HomeScreen(
                            onMode = { m -> if (m == AppMode.Logging && !hasCar) tab = AppTab.Car; codingFrom = null; mode = m },
                            onSettings = { overlay = AppOverlay.Settings },
                            onCars = { overlay = AppOverlay.Cars },
                        )
                        AppMode.Faults -> FaultsScreen()
                        AppMode.Coding -> io.github.jonathangtd.bimmerdata.coding.CodingScreen(
                            initialSgbd = codingSgbd,
                            onBack = { leaveMode() },
                        )
                        AppMode.Expert -> Tool32Screen(onBack = { leaveMode() })
                        AppMode.Programming -> HomeScreen(onMode = { mode = it }, onSettings = { overlay = AppOverlay.Settings }, onCars = { overlay = AppOverlay.Cars })
                        AppMode.Logging -> holder.SaveableStateProvider(tab.name) {
                        when (tab) {
                            AppTab.Dashboard -> DashboardScreen(onEditingChange = { editing = it })
                            AppTab.Graph -> GraphScreen()
                            AppTab.Car -> CarTabScreen()
                            AppTab.Settings -> SettingsScreen()
                        }
                    }
                    }
                }
            }
        }
        AnimatedVisibility(visible = barVisible, enter = expandVertically(), exit = shrinkVertically()) {
            BottomBar(tab, tabs) { tab = it }
        }
    }
}

@Composable
internal fun BottomBar(selected: AppTab, tabs: List<AppTab> = AppTab.entries, onSelect: (AppTab) -> Unit) {
    Column(Modifier.fillMaxWidth().background(Cockpit.Background)) {
        HorizontalDivider(color = Cockpit.Card)
        Row(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).height(64.dp).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { t ->
                val isSel = t == selected
                Column(
                    Modifier
                        .weight(1f)
                        .height(56.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(role = Role.Tab) { onSelect(t) }
                        .semantics { this.selected = isSel },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        Modifier
                            .width(56.dp)
                            .height(28.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (isSel) Cockpit.Accent.copy(alpha = 0.16f) else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(t.icon), contentDescription = null, tint = if (isSel) Cockpit.Accent else Cockpit.Muted, modifier = Modifier.size(22.dp))
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        stringResource(t.label), color = if (isSel) Cockpit.Text else Cockpit.Muted,
                        fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1,
                        // five tabs: long labels ("Tableau de bord") shrink a little instead of being cut
                        autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 12.sp, stepSize = 0.5.sp),
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
            }
        }
    }
}
