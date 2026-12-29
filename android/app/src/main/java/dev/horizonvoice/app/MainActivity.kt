package dev.horizonvoice.app

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.os.LocaleListCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen

class MainActivity : AppCompatActivity() {
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTabIntent(intent)
    }

    private fun handleTabIntent(intent: android.content.Intent?) {
        val t = intent?.getIntExtra(EXTRA_TAB, -1) ?: -1
        if (t >= 0) VoiceHub.openTab.value = t
    }

    companion object {
        const val EXTRA_TAB = "tab"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        handleTabIntent(intent)
        setContent {
            HorizonTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    AppRoot()
                }
            }
        }
    }
}

enum class Stage { INTRO, LANGUAGE, PERMISSIONS, NAME, MODE, SERVER, WORLD, MAIN }

private fun nextStage(p: Prefs): Stage = when {
    !p.languageChosen -> Stage.LANGUAGE
    !p.permissionsDone -> Stage.PERMISSIONS
    p.userName.isBlank() -> Stage.NAME
    !p.hasServer -> Stage.MODE
    else -> Stage.MAIN
}

@Composable
fun AppRoot() {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    var stage by rememberSaveable { mutableStateOf(Stage.INTRO) }

    when (stage) {
        Stage.INTRO -> IntroScreen(short = prefs.introSeen) {
            prefs.introSeen = true
            stage = nextStage(prefs)
        }
        Stage.LANGUAGE -> LanguageScreen { tag ->
            prefs.languageChosen = true
            prefs.languageTag = tag
            // Move on first: changing the locale recreates the activity and restores this stage.
            stage = nextStage(prefs)
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
        }
        Stage.PERMISSIONS -> PermissionsScreen {
            prefs.permissionsDone = true
            stage = nextStage(prefs)
        }
        Stage.NAME -> NameScreen(prefs) { stage = nextStage(prefs) }
        Stage.MODE -> ModeScreen(
            onServer = { stage = Stage.SERVER },
            onWorld = { stage = Stage.WORLD },
        )
        Stage.SERVER -> ServerScreen(prefs, onBack = { stage = Stage.MODE }) {
            prefs.mode = "server"
            stage = Stage.MAIN
        }
        Stage.WORLD -> WorldScreen(prefs, onBack = { stage = Stage.MODE }) {
            prefs.mode = "world"
            stage = Stage.MAIN
        }
        Stage.MAIN -> MainScreen(prefs, onChangeServer = {
            VoiceService.stop(ctx)
            prefs.resetTarget()
            stage = Stage.MODE
        })
    }
}
