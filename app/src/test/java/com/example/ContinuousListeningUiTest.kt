package com.example

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.example.model.*
import com.example.service.MonitorMonitoringService.MonitorServiceState
import com.example.ui.CareLinkScaffold
import com.example.ui.MonitorDashboard
import com.example.ui.RoomDetailPanel
import com.example.ui.theme.CareLinkTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ContinuousListeningUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val room1 = RoomUnitState("room-1", "Chambre 101", "192.168.1.10", status = RoomStatus.CALM, isMicOperational = true, currentDecibels = 35)
    private val room2 = RoomUnitState("room-2", "Chambre 102", "192.168.1.11", status = RoomStatus.ACTIVITY, isMicOperational = true, currentDecibels = 62)
    private val room3 = RoomUnitState("room-3", "Chambre 103", "192.168.1.12", status = RoomStatus.DISCONNECTED, isMicOperational = false)

    @Test
    fun dashboardShowsContinuousAudioStatusNoiseHighlightSignalLossAndPerRoomMute() {
        val muted = mutableStateOf(emptySet<String>())
        val toggled = mutableListOf<String>()
        compose.setContent {
            val state = MonitorServiceState(
                isRunning = true,
                monitoredRooms = listOf(room1, room2, room3),
                mutedRoomIds = muted.value,
                activeAudioRoomIds = setOf("room-1", "room-2") - muted.value,
                isContinuousAudioActive = true,
                noiseHighlightedRoomIds = setOf("room-2")
            )
            CareLinkTheme {
                CareLinkScaffold(DeviceRole.MONITOR_UNIT, state, 0, true, navigate = {}) {
                    MonitorDashboard(
                        modifier = it.fillMaxSize(),
                        state = state,
                        add = {},
                        select = {},
                        eventAction = { _, _ -> },
                        resume = {},
                        toggleMute = { id ->
                            toggled.add(id)
                            muted.value = if (id in muted.value) muted.value - id else muted.value + id
                        }
                    )
                }
            }
        }

        compose.onNodeWithText("Écoute continue à volume égal · 2/3 chambre(s) active(s)").assertIsDisplayed()
        compose.onNodeWithText("Bruit détecté").assertIsDisplayed()
        compose.onNodeWithText("Signal perdu").assertIsDisplayed()

        compose.onNodeWithTag("mute_room_room-1").performClick()
        assertEquals(listOf("room-1"), toggled)
        compose.onNodeWithText("Muet").assertIsDisplayed()
        compose.onNodeWithText("Écoute continue à volume égal · 1/2 chambre(s) active(s)").assertIsDisplayed()
    }

    @Test
    fun detailPanelTogglesPerRoomMuteAndShowsContinuousStatus() {
        val muted = mutableStateOf(false)
        compose.setContent {
            val state = MonitorServiceState(
                isRunning = true,
                monitoredRooms = listOf(room1),
                mutedRoomIds = if (muted.value) setOf(room1.id) else emptySet(),
                activeAudioRoomIds = if (muted.value) emptySet() else setOf(room1.id),
                isContinuousAudioActive = !muted.value,
                noiseHighlightedRoomIds = setOf(room1.id)
            )
            CareLinkTheme {
                CareLinkScaffold(DeviceRole.MONITOR_UNIT, state, 0, true, back = {}, navigate = {}) {
                    RoomDetailPanel(
                        modifier = it.fillMaxSize(),
                        room = room1,
                        state = state,
                        listen = { muted.value = !muted.value },
                        talk = {},
                        reconnect = {},
                        eventAction = { _, _ -> },
                        threshold = {},
                        updateAddress = {},
                        pair = {},
                        forget = {}
                    )
                }
            }
        }

        compose.onNodeWithText("Bruit détecté récemment dans cette chambre.").assertIsDisplayed()
        compose.onNodeWithText("Écoute continue active à volume égal avec les autres chambres.").assertIsDisplayed()
        compose.onNodeWithTag("detail_mute_toggle").performClick()
        compose.onNodeWithText("Réactiver le son").assertIsDisplayed()
        compose.onNodeWithText("Chambre en muet sur ce poste. Les autres chambres restent en écoute continue.").assertIsDisplayed()
    }
}
