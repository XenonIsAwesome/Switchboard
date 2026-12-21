package xenonisawesome.switchboard

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.NavType
import androidx.navigation.navArgument
import kotlinx.coroutines.launch
import xenonisawesome.switchboard.core.Availability
import xenonisawesome.switchboard.ui.*

class MainActivity : ComponentActivity() {
    private val app get() = SwitchboardApp.get()
    private var pendingRoute by mutableStateOf<String?>(null)

    private val remote = object : AvailabilityRemote {
        override suspend fun load(): Availability = app.api.availability(app.secrets.links.value.first())
        override suspend fun save(a: Availability): Availability = app.api.putAvailability(app.secrets.links.value.first(), a)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        routeFor(intent)
        setContent {
            SbTheme {
                val nav = rememberNavController()
                val availabilityVm: AvailabilityViewModel = viewModel(factory = object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = AvailabilityViewModel(remote) as T
                })
                val repliesVm: RepliesViewModel = viewModel(factory = object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = RepliesViewModel(app.settings) as T
                })
                LaunchedEffect(pendingRoute) { pendingRoute?.let { nav.navigate(it) { launchSingleTop = true }; pendingRoute = null } }
                NavHost(nav, startDestination = if (app.settings.onboardingDone) "home" else "onboarding") {
                    composable("home") { HomeScreen { nav.navigate(it) } }
                    composable("settings") { SettingsScreen({ nav.navigate(it) }) { nav.popBackStack() } }
                    composable("availability") { AvailabilityScreen({ nav.navigate(it) }, { nav.popBackStack() }, availabilityVm) }
                    composable("window/{i}", listOf(navArgument("i") { type = NavType.IntType })) { WindowEditorScreen(it.arguments!!.getInt("i"), availabilityVm) { nav.popBackStack() } }
                    composable("replies") { RepliesScreen({ nav.popBackStack() }, repliesVm) }
                    composable("devices") { DevicesScreen { nav.popBackStack() } }
                    composable("messages?open={id}", listOf(navArgument("id") { type = NavType.StringType; nullable = true; defaultValue = null })) { MessagesScreen(it.arguments?.getString("id")) { nav.popBackStack() } }
                    composable("pair") { PairScreen({ nav.popBackStack() }) { raw -> nav.navigate("pairConfirm/" + Uri.encode(raw)) } }
                    composable("pairConfirm/{raw}") { PairConfirmScreen(Uri.decode(it.arguments!!.getString("raw")!!), { nav.popBackStack("home", false) }) { nav.popBackStack("home", false) } }
                    composable("onboarding") { OnboardingScreen { if (!nav.popBackStack()) nav.navigate("home") { popUpTo("onboarding") { inclusive = true } } } }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); routeFor(intent) }

    /** Tapped pairing links (switchboard://pair or the server's HTTPS link) and notification taps. */
    private fun routeFor(i: Intent?) {
        when {
            i?.action == Intent.ACTION_VIEW && i.data != null -> pendingRoute = "pairConfirm/" + Uri.encode(i.data.toString())
            i?.action == "open_message" -> pendingRoute = "messages?open=" + Uri.encode(i.getStringExtra("messageId") ?: "")
            i?.action == "open_replies" -> pendingRoute = "replies"
        }
    }

    override fun onResume() {
        super.onResume()
        app.io.launch { app.inboxSync.sync(quiet = true) }
    }
}
