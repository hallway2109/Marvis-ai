package com.marvis.ai.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marvis.ai.ui.orb.OrbScreen

/** Entry point. The home screen is the golden orb; the full settings page opens from the hold-orb panel. */
@Composable
fun MarvisMainScreen(vm: MarvisViewModel, onOpenAccessibility: () -> Unit) {
    val s by vm.state.collectAsStateWithLifecycle()
    if (s.showSettings) {
        BackHandler { vm.closeSettings() }
        SettingsScreen(apiStatus = s.apiStatus, apiDetail = s.apiDetail, onTestKey = vm::testConnection, onClose = vm::closeSettings)
        return
    }
    OrbScreen(vm, s, onOpenAccessibility)
}
