package uk.nktnet.webviewkiosk.utils

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import uk.nktnet.webviewkiosk.config.SettingsStores
import uk.nktnet.webviewkiosk.ui.components.auth.RequireAuthWrapper

internal inline fun NavGraphBuilder.authComposable(
    route: String,
    navController: NavController,
    crossinline content: @Composable (NavBackStackEntry) -> Unit,
) {
    composable(route) { entry ->
        NonPredictiveNavigationBackHandler(navController, entry)
        RequireAuthWrapper(navController) {
            // Fields remember their edited values. Re-read them after rollback.
            val revision by
                SettingsStores.get(LocalContext.current)
                    .user
                    .rollbacks
                    .collectAsState()
            key(revision) { content(entry) }
        }
    }
}
