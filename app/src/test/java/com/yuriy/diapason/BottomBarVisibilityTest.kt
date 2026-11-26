package com.yuriy.diapason

import com.yuriy.diapason.ui.navigation.Screen
import com.yuriy.diapason.ui.screens.analyze.AnalyzeUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BottomBarVisibilityTest {

    @Test
    fun `hidden on Analyze while recording, so a tab tap can't discard the take`() {
        assertFalse(showBottomBar(Screen.Analyze.route, AnalyzeUiState.Recording()))
    }

    @Test
    fun `shown on Analyze when not recording`() {
        assertTrue(showBottomBar(Screen.Analyze.route, AnalyzeUiState.Idle))
        assertTrue(showBottomBar(Screen.Analyze.route, AnalyzeUiState.InsufficientData("too short")))
    }

    @Test
    fun `hidden on the full-screen routes whatever the Analyze state`() {
        assertFalse(showBottomBar(Screen.Results.route, AnalyzeUiState.Idle))
        assertFalse(showBottomBar(Screen.WarmUpComparison.route, AnalyzeUiState.Idle))
    }

    @Test
    fun `other tabs keep the bar`() {
        assertTrue(showBottomBar(Screen.Guide.route, AnalyzeUiState.Idle))
        assertTrue(showBottomBar(Screen.History.route, AnalyzeUiState.Idle))
    }
}
