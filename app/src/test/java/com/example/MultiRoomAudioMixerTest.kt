package com.example

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.audio.MultiRoomAudioMixer
import com.example.data.PreferencesManager
import com.example.model.AlertEventType
import com.example.model.AlertGroup
import com.example.model.RoomAlertEvent
import com.example.service.CareLinkNotificationHelper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MultiRoomAudioMixerTest {

    @Test
    fun singleRoomPassesThroughAtUnityGainWithoutAttenuation() {
        val input = shortArrayOf(0, 1200, -1200, 14500, -14500, 27500)
        val mixedBytes = MultiRoomAudioMixer.mixPcm16(listOf(input), input.size)
        val decoded = MultiRoomAudioMixer.decodePcm16(mixedBytes)
        assertArrayEquals(input, decoded)
    }

    @Test
    fun multipleRoomsSumAtEqualVolumeAndSoftLimitPreventsWrapAround() {
        val room1 = shortArrayOf(3000, -4000, 22000, -22000)
        val room2 = shortArrayOf(5000, -6000, 22000, -22000)
        val decoded = MultiRoomAudioMixer.decodePcm16(MultiRoomAudioMixer.mixPcm16(listOf(room1, room2), 4))

        // Normal levels sum cleanly without dividing volume by room count.
        assertEquals(8000.toShort(), decoded[0])
        assertEquals((-10000).toShort(), decoded[1])

        // Combined peak (44,000) is softly limited inside 16-bit signed range without wrapping negative.
        assertTrue(decoded[2] in 28000..Short.MAX_VALUE)
        assertTrue(decoded[3] in Short.MIN_VALUE..-28000)
    }

    @Test
    fun mutedRoomIdsPersistAcrossPreferencesInstances() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs1 = PreferencesManager(context)
        prefs1.mutedRoomIds = emptySet()
        prefs1.setRoomMuted("room-a", true)
        prefs1.setRoomMuted("room-b", true)
        prefs1.setRoomMuted("room-a", false)

        val prefs2 = PreferencesManager(context)
        assertEquals(setOf("room-b"), prefs2.mutedRoomIds)
        assertFalse(prefs2.isRoomMuted("room-a"))
        assertTrue(prefs2.isRoomMuted("room-b"))
        prefs2.mutedRoomIds = emptySet()
    }

    @Test
    fun notificationHelperPostsNormalNotificationForSignalLossOnlyAndNeverForSoundAlert() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        CareLinkNotificationHelper.createNotificationChannels(context)

        val noiseGroup = AlertGroup.active(
            listOf(RoomAlertEvent(roomId = "r1", roomName = "Chambre 1", eventType = AlertEventType.SOUND_ALERT))
        ).single()
        val lossGroup = AlertGroup.active(
            listOf(RoomAlertEvent(roomId = "r2", roomName = "Chambre 2", eventType = AlertEventType.DISCONNECTION))
        ).single()

        CareLinkNotificationHelper.postGroup(context, noiseGroup)
        CareLinkNotificationHelper.postGroup(context, lossGroup)

        val active = nm.activeNotifications.filter { it.id == 2000 }
        assertEquals(1, active.size)
        assertEquals(CareLinkNotificationHelper.groupTag("r2", AlertEventType.DISCONNECTION), active.single().tag)
        assertEquals(CareLinkNotificationHelper.ALERTS, active.single().notification.channelId)
        nm.cancelAll()
    }
}
