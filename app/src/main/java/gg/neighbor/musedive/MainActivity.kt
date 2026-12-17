package gg.neighbor.musedive

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import gg.neighbor.musedive.ui.screens.ClickTestScreen
import gg.neighbor.musedive.ui.screens.DetailsScreen
import gg.neighbor.musedive.ui.screens.HomeScreen
import gg.neighbor.musedive.ui.screens.MuseLinkScreen
import gg.neighbor.musedive.ui.screens.PlanEditorScreen
import gg.neighbor.musedive.ui.screens.SetupScreen
import gg.neighbor.musedive.ui.theme.MuseDiveTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val session = (application as MuseDiveApp).session
        setContent {
            MuseDiveTheme {
                val nav = rememberNavController()
                NavHost(navController = nav, startDestination = "home") {
                    composable("home") {
                        HomeScreen(
                            session = session,
                            onOpenSetup = { nav.navigate("setup") },
                            onOpenMuseLink = { nav.navigate("muse_link") },
                            onOpenDetails = { nav.navigate("details") },
                        )
                    }
                    composable("setup") {
                        SetupScreen(
                            session = session,
                            onOpenMuseLink = { nav.navigate("muse_link") },
                            onBack = { nav.popBackStack() },
                        )
                    }
                    composable("muse_link") {
                        MuseLinkScreen(
                            session = session,
                            onBack = { nav.popBackStack() },
                        )
                    }
                    composable("details") {
                        DetailsScreen(
                            session = session,
                            onOpenClickTest = { nav.navigate("click_test") },
                            onOpenPlanEditor = { nav.navigate("plan_editor") },
                            onBack = { nav.popBackStack() },
                        )
                    }
                    composable("click_test") {
                        ClickTestScreen(
                            session = session,
                            onBack = { nav.popBackStack() },
                        )
                    }
                    composable("plan_editor") {
                        PlanEditorScreen(
                            session = session,
                            onBack = { nav.popBackStack() },
                        )
                    }
                }
            }
        }
    }
}
