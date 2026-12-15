package io.github.csn8079.gnssbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.data.PairingUri
import io.github.csn8079.gnssbridge.receiver.ReceiverPhase
import io.github.csn8079.gnssbridge.receiver.ReceiverRuntime

/** Width at which the two-column value rows of the role screens still read as pairs. */
private val CONTENT_MAX_WIDTH = 760.dp

/** Bottom navigation with one screen per destination, plus the pairing prompt. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen() {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val receiver by ReceiverRuntime.state.collectAsStateWithLifecycle()
    // Choosing the tab that is already showing scrolls that page back to its top.
    val reselections = remember { mutableStateMapOf<String, Int>() }

    Scaffold(
        bottomBar = {
            NavigationBar {
                for (destination in Destination.entries) {
                    NavigationBarItem(
                        selected = currentRoute == destination.route,
                        onClick = {
                            if (currentRoute == destination.route) {
                                reselections[destination.route] = (reselections[destination.route] ?: 0) + 1
                            } else {
                                navController.navigate(destination.route) {
                                    popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        },
                        icon = { Icon(destination.icon, contentDescription = null) },
                        label = { Text(stringResource(destination.labelRes), maxLines = 1) },
                    )
                }
            }
        },
    ) { innerPadding ->
        // A tablet in landscape is far wider than a column of cards reads well, so the content
        // stays centred at a comfortable width; on a phone this changes nothing.
        Box(Modifier.padding(innerPadding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            NavHost(
                navController = navController,
                startDestination = Destination.HOME.route,
                modifier = Modifier.widthIn(max = CONTENT_MAX_WIDTH).fillMaxHeight(),
            ) {
                composable(Destination.HOME.route) { HomeScreen(onOpen = navController::navigate, reselections = reselections[Destination.HOME.route] ?: 0) }
                composable(Destination.SENDER.route) { SenderScreen(reselections = reselections[Destination.SENDER.route] ?: 0) }
                composable(Destination.RECEIVER.route) { ReceiverScreen(reselections = reselections[Destination.RECEIVER.route] ?: 0) }
                composable(Destination.SETTINGS.route) { SettingsScreen(reselections = reselections[Destination.SETTINGS.route] ?: 0) }
                composable(Destination.DIAGNOSTICS.route) { DiagnosticsScreen(reselections = reselections[Destination.DIAGNOSTICS.route] ?: 0) }
            }
        }
    }

    if (receiver.phase == ReceiverPhase.NEED_PIN) {
        PinDialog(
            attempt = receiver.pinAttempt,
            onSubmit = { ReceiverRuntime.submitPin(it) },
            onCancel = { ReceiverRuntime.submitPin(null) },
        )
    }
}

/** Asks for the six-digit code shown on the phone. */
@Composable
fun PinDialog(attempt: Int, onSubmit: (String) -> Unit, onCancel: () -> Unit) {
    var text by rememberSaveable(attempt) { mutableStateOf("") }
    val digits = PairingUri.normalizePin(text).take(PairingUri.PIN_LENGTH)
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.pin_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.pin_message))
                if (attempt > 0) {
                    Text(stringResource(R.string.pin_wrong), color = MaterialTheme.colorScheme.error)
                }
                OutlinedTextField(
                    value = digits,
                    onValueChange = { text = PairingUri.normalizePin(it).take(PairingUri.PIN_LENGTH) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.pin_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    textStyle = MaterialTheme.typography.headlineSmall.copy(letterSpacing = 6.sp, textAlign = TextAlign.Center),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(digits) }, enabled = digits.length == PairingUri.PIN_LENGTH) {
                Text(stringResource(R.string.pin_submit))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.pin_cancel)) }
        },
    )
}
