package com.example

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.example.model.*
import com.example.service.MonitorMonitoringService.MonitorServiceState
import com.example.service.RoomMonitoringService.RoomServiceState
import com.example.ui.*
import com.example.ui.theme.CareLinkTheme
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The room phone must show a threshold applied remotely by a monitor, on its home screen and in its settings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoomThresholdUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun screenshot(name: String) = compose.runOnIdle {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun roomHomeShowsAThresholdAppliedByAMonitor() {
        val state = mutableStateOf(RoomServiceState(isRunning = true, roomName = "Chambre 12", status = RoomStatus.CALM,
            isMicOperational = true, currentDecibels = 40, thresholdDb = 55, connectedMonitors = 1))
        compose.setContent { CareLinkTheme {
            CareLinkScaffold(DeviceRole.ROOM_UNIT, MonitorServiceState(), 0, true, navigate = {}) {
                RoomHomePanel(it.fillMaxSize(), state.value, "Chambre", {}, {}, {})
            }
        } }
        compose.onNodeWithTag("level_threshold").assertTextEquals("55")
        // What RoomMonitoringService publishes after a SET_THRESHOLD from a monitor.
        compose.runOnIdle { state.value = state.value.copy(thresholdDb = 70, remoteThresholdNote = "Seuil 70 réglé par un veilleur à 22:14") }
        compose.onNodeWithTag("level_threshold").assertTextEquals("70")
        compose.onNodeWithText("Seuil 70 réglé par un veilleur à 22:14").assertIsDisplayed()
        screenshot("room-remote-threshold")
    }

    @Test fun roomSettingsFollowRemoteChangesAndOnlySaveAUserEdit() {
        val live = mutableIntStateOf(55)
        val saved = mutableListOf<Int?>()
        compose.setContent { CareLinkTheme {
            RoomSettingsSection(live.intValue, null, "Chambre 12", 300) { _, threshold, _ -> saved.add(threshold) }
        } }
        compose.onNodeWithTag("room_threshold_value").assertTextEquals("55")
        compose.runOnIdle { live.intValue = 70 } // Applied remotely while the screen is open.
        compose.onNodeWithTag("room_threshold_value").assertTextEquals("70")
        compose.onNodeWithText("Enregistrer les réglages de la chambre").performClick()
        assertEquals("Saving without touching the slider keeps the remote value", listOf<Int?>(null), saved)

        compose.onNodeWithTag("room_threshold_slider").performTouchInput { swipeRight(startX = centerX, endX = right) }
        val edited = compose.onNodeWithTag("room_threshold_value").fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("").toInt()
        assertTrue(edited > 70)
        compose.runOnIdle { live.intValue = 40 } // A later remote change must not move a slider being edited.
        compose.onNodeWithTag("room_threshold_value").assertTextEquals(edited.toString())
        compose.onNodeWithText("Valeur en service : 40. Enregistrez pour appliquer $edited.").assertIsDisplayed()
        compose.onNodeWithText("Enregistrer les réglages de la chambre").performClick()
        assertEquals(edited, saved.last())
    }
}
