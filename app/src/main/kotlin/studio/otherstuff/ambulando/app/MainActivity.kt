package studio.otherstuff.ambulando.app

import android.os.Bundle
import androidx.compose.ui.graphics.luminance
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme

class MainActivity : ComponentActivity() {
    private var currentModel: AppModel? = null
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        currentModel?.pushTap(intent)
        currentModel?.quickCaptureIntent(intent)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val environment = AppEnvironment.select(applicationContext, intent)
        val model = (application as AmbulandoApplication).model(environment)
        currentModel = model
        model.pushTap(intent)
        model.quickCaptureIntent(intent)
        model.restoreNavigation = environment.restoresNavigation(intent)
        lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onStart(owner: androidx.lifecycle.LifecycleOwner) { model.foreground(true) }
            override fun onResume(owner: androidx.lifecycle.LifecycleOwner) {
                if (!BuildConfig.GRANDPARENT_CHAT) model.garmin.recoverListener(this@MainActivity)
            }
            override fun onStop(owner: androidx.lifecycle.LifecycleOwner) {
                model.foreground(false)
                if (!environment.isSample) studio.otherstuff.ambulando.app.background.BackgroundScheduler.requestFinishSending(applicationContext)
            }
        })
        setContent { AmbulandoTheme(model.appearance) {
            val light = studio.otherstuff.ambulando.app.ui.theme.Amb.colors.background.luminance() > 0.5f
            androidx.compose.runtime.SideEffect {
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = light
                    isAppearanceLightNavigationBars = light
                }
            }
            if (BuildConfig.GRANDPARENT_CHAT) GrandparentApp(model) else {
                if (BuildConfig.TEST_FORK) TestFork(model) else AmbulandoApp(model)
                studio.otherstuff.ambulando.app.garmin.GarminConfirmation(model)
            }
        } }
    }
}
