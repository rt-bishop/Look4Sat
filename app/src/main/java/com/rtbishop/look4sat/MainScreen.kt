/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2019-2026 Arty Bishop and contributors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.rtbishop.look4sat

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.rtbishop.look4sat.core.domain.repository.IContainerProvider
import com.rtbishop.look4sat.core.presentation.R
import com.rtbishop.look4sat.core.domain.repository.RadioTrackingState
import com.rtbishop.look4sat.core.presentation.DeeplinkResolver
import com.rtbishop.look4sat.core.presentation.ElevationThresholds
import com.rtbishop.look4sat.core.presentation.LocalElevationThresholds
import com.rtbishop.look4sat.core.presentation.RadarDestination
import com.rtbishop.look4sat.core.presentation.Screen
import com.rtbishop.look4sat.core.presentation.hasEnoughHeight
import com.rtbishop.look4sat.core.presentation.hasEnoughWidth
import com.rtbishop.look4sat.feature.map.MapDestination
import com.rtbishop.look4sat.feature.passes.PassesDestination
import com.rtbishop.look4sat.feature.radar.RadarDestination
import com.rtbishop.look4sat.feature.satellites.SatellitesDestination
import com.rtbishop.look4sat.feature.settings.SettingsDestination
import com.rtbishop.look4sat.feature.status.SatStatusDestination

@Composable
fun NavRoot(deeplink: String? = null) {
    val rootBackStack = rememberNavBackStack(Screen.Passes)
    val deeplinkResolver = DeeplinkResolver()
    LaunchedEffect(deeplink) {
        deeplink?.let { rootBackStack.add(deeplinkResolver.resolve(it)) }
    }
    val navigateBack: () -> Unit = {
        if (rootBackStack.size > 1) rootBackStack.removeLastOrNull()
    }
    val navigateToRadar: () -> Unit = { rootBackStack.add(RadarDestination) }
    // Incoming screen slides in from the right, outgoing drifts left at 1/3 speed (API35+ style)
    val pushTransition = slideInHorizontally(tween(300)) { it } togetherWith
        slideOutHorizontally(tween(300)) { -it / 3 }
    // Reverse: outgoing slides out to the right, incoming drifts in from the left
    val popTransition = slideInHorizontally(tween(300)) { -it / 3 } togetherWith
        slideOutHorizontally(tween(300)) { it }
    // Elevation color thresholds must be provided at the root level so that BOTH
    // the tab content (MainScreen) and the root-level RadarDestination see the
    // user's custom thresholds. RadarDestination is a sibling entry of MainScreen
    // in this NavDisplay, so a provider inside MainScreen never reaches it.
    val context = LocalContext.current
    val container = (context.applicationContext as IContainerProvider).getMainContainer()
    val otherSettings by container.settingsRepo.otherSettings.collectAsStateWithLifecycle()
    CompositionLocalProvider(
        LocalElevationThresholds provides ElevationThresholds(
            low = otherSettings.lowElevation,
            high = otherSettings.highElevation
        )
    ) {
        NavDisplay(
            modifier = Modifier.fillMaxSize(),
            backStack = rootBackStack,
            onBack = navigateBack,
            transitionSpec = { pushTransition },
            popTransitionSpec = { popTransition },
            predictivePopTransitionSpec = { popTransition },
            entryDecorators = listOf(
                rememberSaveableStateHolderNavEntryDecorator(),
                rememberViewModelStoreNavEntryDecorator()
            ),
            entryProvider = entryProvider {
                entry<Screen.Passes> { MainScreen(navigateToRadar = navigateToRadar) }
                entry<RadarDestination> {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        RadarDestination(navigateUp = navigateBack)
                    }
                }
            }
        )
    }
}

@Composable
private fun MainScreen(navigateToRadar: () -> Unit = {}) {
    val context = LocalContext.current
    val container = (context.applicationContext as IContainerProvider).getMainContainer()
    val trackingState by container.radioTrackingService.state.collectAsStateWithLifecycle()

    val backStack = rememberNavBackStack(Screen.Passes)
    val currentKey = backStack.lastOrNull()
    val navigateBack: () -> Unit = {
        if (backStack.size > 1) backStack.removeLastOrNull()
    }
    val fadeTransition = fadeIn(animationSpec = tween(300)) togetherWith
        fadeOut(animationSpec = tween(300))
    val navItems =
        listOf(Screen.Satellites, Screen.Passes, Screen.Status, Screen.Map, Screen.Settings)

    NavigationSuiteScaffold(
        navigationSuiteItems = {
            navItems.forEach { screen ->
                val isSelected = when (currentKey) {
                    is Screen.Satellites -> screen is Screen.Satellites
                    is Screen.Passes -> screen is Screen.Passes
                    is Screen.Status -> screen is Screen.Status
                    is Screen.Map -> screen is Screen.Map
                    is Screen.Settings -> screen is Screen.Settings
                    else -> false
                }
                item(
                    icon = {
                        Icon(
                            painter = painterResource(screen.iconResId),
                            contentDescription = stringResource(screen.titleResId)
                        )
                    },
                    label = { Text(stringResource(screen.titleResId)) },
                    selected = isSelected,
                    onClick = {
                        if (isSelected) return@item
                        while (backStack.size > 1) backStack.removeAt(backStack.size - 1)
                        if (screen !is Screen.Passes) backStack.add(screen)
                    }
                )
            }
        },
        navigationSuiteColors = NavigationSuiteDefaults.colors(
            navigationRailContainerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        layoutType = when {
            !hasEnoughHeight() && hasEnoughWidth() -> NavigationSuiteType.NavigationRail
            !hasEnoughWidth() -> NavigationSuiteType.ShortNavigationBarCompact
            else -> NavigationSuiteType.ShortNavigationBarMedium
        }
    ) {
        Column {
            NavDisplay(
                backStack = backStack,
                modifier = Modifier.weight(1f),
                onBack = navigateBack,
                transitionSpec = { fadeTransition },
                popTransitionSpec = { fadeTransition },
                predictivePopTransitionSpec = { fadeTransition },
                entryDecorators = listOf(
                    rememberSaveableStateHolderNavEntryDecorator(),
                    rememberViewModelStoreNavEntryDecorator()
                ),
                entryProvider = entryProvider {
                    entry<Screen.Satellites> {
                        SatellitesDestination(navigateUp = navigateBack)
                    }
                    entry<Screen.Passes> {
                        PassesDestination { catNum, aosTime ->
                            container.satelliteRepo.selectPass(catNum, aosTime)
                            navigateToRadar()
                        }
                    }
                    entry<Screen.Status> { SatStatusDestination() }
                    entry<Screen.Map> { MapDestination() }
                    entry<Screen.Settings> { SettingsDestination() }
                }
            )
            if (trackingState.isActive) {
                TrackingBanner(
                    state = trackingState,
                    onClick = {
                        val pass = trackingState.currentPass
                        if (pass != null) {
                            container.satelliteRepo.selectPass(pass.catNum, pass.aosTime)
                            navigateToRadar()
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun TrackingBanner(state: RadioTrackingState, onClick: () -> Unit) {
    val infiniteTransition = rememberInfiniteTransition(label = "trackingPulse")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.4f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = LinearEasing), repeatMode = RepeatMode.Reverse
        ),
        label = "pulseAlpha"
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(Color(0xFF4CAF50).copy(alpha = alpha))
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.tracking_format, state.currentPass?.name ?: ""),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.weight(1f)
        )
        val connections = listOfNotNull(
            "TX".takeIf { state.txConnected }, "RX".takeIf { state.rxConnected }
        )
        Text(
            text = connections.joinToString("/"),
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onPrimaryContainer
        )
    }
}
