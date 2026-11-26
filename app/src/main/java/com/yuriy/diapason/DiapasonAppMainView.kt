package com.yuriy.diapason

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.yuriy.diapason.analytics.AppAnalytics
import com.yuriy.diapason.comparison.WarmUpComparisonViewModel
import com.yuriy.diapason.consent.PrivacyConsentGate
import com.yuriy.diapason.ui.navigation.Screen
import com.yuriy.diapason.ui.navigation.bottomNavItems
import com.yuriy.diapason.ui.screens.about.AboutScreen
import com.yuriy.diapason.ui.screens.analyze.AnalyzeScreen
import com.yuriy.diapason.ui.screens.analyze.AnalyzeUiState
import com.yuriy.diapason.ui.screens.analyze.AnalyzeViewModel
import com.yuriy.diapason.ui.screens.comparison.WarmUpFlowScreen
import com.yuriy.diapason.ui.screens.guide.GuideScreen
import com.yuriy.diapason.ui.screens.history.HistoryScreen
import com.yuriy.diapason.ui.screens.history.HistoryViewModel
import com.yuriy.diapason.ui.screens.results.ResultsScreen
import com.yuriy.diapason.ui.screens.voicetypes.VoiceTypesScreen

/** savedStateHandle key carrying a Fach name resource for Voice Types to focus. */
private const val VOICE_TYPES_FOCUS_KEY = "voice_types_focus_fach"

/**
 * The bottom bar is hidden on the full-screen routes and while the Analyze screen is
 * recording: a tab tap there stops the screen and discards the take (about 150 range tests
 * on 2.7.2 ended in a tab opening within a second). Back still leaves, as before.
 */
internal fun showBottomBar(route: String?, analyzeState: AnalyzeUiState): Boolean = when (route) {
    Screen.Results.route, Screen.WarmUpComparison.route -> false
    Screen.Analyze.route -> analyzeState !is AnalyzeUiState.Recording
    else -> true
}

@Composable
fun DiapasonAppMainView() {

    // Renders a blocking dialog on first launch and nothing afterwards. Placed before
    // the rest of the tree so the modal scrim covers the whole screen underneath it.
    PrivacyConsentGate()

    val navController = rememberNavController()
    // Activity-scoped so ResultsScreen can pull lastResult from the same instance
    val analyzeViewModel: AnalyzeViewModel = viewModel()
    // Determine if the bottom bar should be visible
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val analyzeState by analyzeViewModel.uiState.collectAsStateWithLifecycle()
    val showBottomBar = showBottomBar(currentDestination?.route, analyzeState)

    // Firebase auto-tracks screen_view only for Activities, so every Compose nav
    // change goes silent in analytics unless we fire it ourselves. Re-keyed on
    // route so re-selecting the same tab is not double-counted.
    val currentRoute = currentDestination?.route
    LaunchedEffect(currentRoute) {
        currentRoute?.let { AppAnalytics.trackScreen(it) }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    bottomNavItems.forEach { item ->
                        val selected = currentDestination?.hierarchy
                            ?.any { it.route == item.screen.route } == true

                        NavigationBarItem(
                            selected = selected,
                            onClick = {
                                navController.navigate(item.screen.route) {
                                    // Pop up to start so back stack doesn't grow unboundedly
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                Icon(
                                    if (selected) {
                                        item.selectedIcon
                                    } else {
                                        item.unselectedIcon
                                    },
                                    contentDescription = stringResource(item.label)
                                )
                            },
                            label = {
                                Text(
                                    text = stringResource(item.label),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Screen.Analyze.route,
            modifier = Modifier.padding(innerPadding)
        ) {
            // ── Analyze ──────────────────────────────────────────────────────
            composable(Screen.Analyze.route) {
                AnalyzeScreen(
                    viewModel = analyzeViewModel,
                    onNavigateToResults = {
                        navController.navigate(Screen.Results.route)
                    },
                    onNavigateToComparison = {
                        navController.navigate(Screen.WarmUpComparison.route)
                    }
                )
            }

            // ── Guide ────────────────────────────────────────────────────────
            composable(Screen.Guide.route) {
                GuideScreen()
            }

            // ── Voice Types ──────────────────────────────────────────────────
            composable(Screen.VoiceTypes.route) { entry ->
                val focus by entry.savedStateHandle
                    .getStateFlow<Int?>(VOICE_TYPES_FOCUS_KEY, null)
                    .collectAsStateWithLifecycle()
                VoiceTypesScreen(
                    focusFachNameRes = focus,
                    onFocusConsumed = { entry.savedStateHandle[VOICE_TYPES_FOCUS_KEY] = null },
                )
            }

            // ── History ──────────────────────────────────────────────────────
            composable(Screen.History.route) {
                val historyViewModel: HistoryViewModel = viewModel()
                HistoryScreen(viewModel = historyViewModel)
            }

            // ── About ────────────────────────────────────────────────────────
            composable(Screen.About.route) {
                AboutScreen()
            }

            // ── Warm-up comparison (full-screen, no bottom bar) ──────────────
            composable(Screen.WarmUpComparison.route) {
                val comparisonViewModel: WarmUpComparisonViewModel = viewModel()
                WarmUpFlowScreen(
                    viewModel = comparisonViewModel,
                    onExit = { navController.popBackStack() }
                )
            }

            // ── Results (full-screen, no bottom bar) ─────────────────────────
            composable(Screen.Results.route) {
                val result = analyzeViewModel.lastResult

                if (result == null) {
                    // Guard: no data — silently go back rather than crash
                    navController.popBackStack()
                    return@composable
                }

                val combinedProfile by analyzeViewModel.combinedProfile.collectAsStateWithLifecycle()
                val savedSessionCount by analyzeViewModel.savedSessionCount.collectAsStateWithLifecycle()

                // Leaving Results for another tab: reset first so AnalyzeScreen doesn't see
                // ResultReady and bounce straight back here, then navigate like the bottom bar.
                fun leaveResultsForTab(route: String) {
                    analyzeViewModel.resetToIdle()
                    navController.navigate(route) {
                        popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                }

                ResultsScreen(
                    profile = result.profile,
                    matches = result.matches,
                    combinedProfile = combinedProfile,
                    savedSessionCount = savedSessionCount,
                    onOpenVoiceType = { fachNameRes ->
                        leaveResultsForTab(Screen.VoiceTypes.route)
                        // After navigate(): the Voice Types entry (new or restored) is current.
                        navController.currentBackStackEntry?.savedStateHandle?.set(VOICE_TYPES_FOCUS_KEY, fachNameRes)
                    },
                    onOpenHistory = { leaveResultsForTab(Screen.History.route) },
                    onOpenWarmUp = {
                        analyzeViewModel.resetToIdle()
                        // Over Analyze, so exiting the warm-up flow lands there, not on Results.
                        navController.navigate(Screen.WarmUpComparison.route) {
                            popUpTo(Screen.Analyze.route)
                        }
                    },
                    onBack = {
                        // Reset state BEFORE popping so AnalyzeScreen's LaunchedEffect
                        // does not see ResultReady and immediately re-navigate to Results.
                        analyzeViewModel.resetToIdle()
                        navController.popBackStack()
                    },
                    onAnalyzeAgain = {
                        analyzeViewModel.resetToIdle()
                        navController.navigate(Screen.Analyze.route) {
                            popUpTo(Screen.Analyze.route) { inclusive = true }
                        }
                    }
                )
            }
        }
    }
}
