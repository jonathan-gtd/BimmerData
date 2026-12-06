/*
 * BimmerData - Copyright (C) 2026 Jonathan GATARD - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.ui

import androidx.compose.runtime.staticCompositionLocalOf

/** Secondary screens shown over the tabs (the bottom bar is hidden; system back closes them). */
enum class AppOverlay { Tool32, ApiDocs, Cars, Events, Coding }

/** Opens secondary screens, or switches tab, from anywhere in the tab screens. */
class AppNavigator(
    /** Tool32 (EDIABAS jobs), with [sgbd] (an SGBD name) already selected when given. */
    val openTool32: (sgbd: String?) -> Unit = {},
    /** Coding (NCS Expert data), with the ECU running on [sgbd] selected when given. */
    val openCoding: (sgbd: String?) -> Unit = {},
    /** Swagger UI of the local REST API. */
    val openApiDocs: () -> Unit = {},
    /** The Profiles tab: the car shown, its ECUs and its profiles (manage profiles). */
    val openCar: () -> Unit = {},
    /** The Dashboard tab. */
    val openDashboard: () -> Unit = {},
    /** My cars: every car (change, add, delete one). */
    val openCars: () -> Unit = {},
    /** The driver events (« Événement » button): list, values around each one. */
    val openEvents: () -> Unit = {},
)

val LocalAppNavigator = staticCompositionLocalOf { AppNavigator() }
