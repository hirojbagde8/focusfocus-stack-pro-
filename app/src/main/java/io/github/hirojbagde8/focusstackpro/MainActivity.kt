package io.github.hirojbagde8.focusstackpro

import android.os.Bundle
import android.view.KeyEvent
import android.view.OrientationEventListener
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hirojbagde8.focusstackpro.ui.AppTheme
import io.github.hirojbagde8.focusstackpro.ui.CameraScreen
import io.github.hirojbagde8.focusstackpro.ui.EditorScreen
import io.github.hirojbagde8.focusstackpro.ui.Ink
import io.github.hirojbagde8.focusstackpro.ui.LibraryScreen
import io.github.hirojbagde8.focusstackpro.ui.MessageHost
import io.github.hirojbagde8.focusstackpro.ui.ResultScreen

class MainActivity : ComponentActivity() {
    private val model: AppViewModel by viewModels()
    private lateinit var orientation: OrientationEventListener

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dark = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(dark, dark)
        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees != ORIENTATION_UNKNOWN) model.deviceRotation = (degrees + 45) / 90 * 90 % 360
            }
        }
        setContent {
            AppTheme {
                val screen by model.screen.collectAsStateWithLifecycle()
                Box(Modifier.fillMaxSize().background(Ink.Background)) {
                    when (screen) {
                        Screen.Camera -> CameraScreen(model)
                        Screen.Library -> LibraryScreen(model)
                        is Screen.Result -> ResultScreen(model)
                        Screen.Edit -> EditorScreen(model)
                    }
                    MessageHost(model)
                }
                BackHandler(enabled = screen != Screen.Camera && screen != Screen.Edit) { model.showCamera() }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        orientation.enable()
    }

    override fun onStop() {
        orientation.disable()
        super.onStop()
    }

    /** Volume keys release the shutter, which shakes the phone less than tapping the screen. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (model.screen.value == Screen.Camera &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)
        ) {
            if (event.repeatCount == 0) model.shutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
