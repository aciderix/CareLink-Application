package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.EventStore
import com.example.model.ThresholdDraft
import com.example.network.MonitorClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [34])
class ThresholdSyncTest {
    @Test fun roomScreenFollowsRemoteChangesUntilTheUserMovesTheSlider() {
        var draft = ThresholdDraft(55)
        draft = draft.live(70) // A monitor changed it while the room settings are open.
        assertEquals(70, draft.value)
        assertNull("Saving the name must not overwrite the remote threshold", draft.toSave)
        draft = draft.edit(60)
        draft = draft.live(75) // A later remote change does not move a slider the user is editing.
        assertEquals(60, draft.value)
        assertEquals(60, draft.toSave)
        draft = draft.saved(75)
        assertFalse(draft.edited)
        assertEquals(60, draft.value)
        assertEquals(ThresholdDraft.MAX, ThresholdDraft(55).edit(120).value)
    }
    @Test fun thresholdIsNotReportedAsSentToADisconnectedRoom() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = EventStore(context)
        val client = MonitorClient(context, store)
        try { assertFalse(client.sendThresholdUpdate("room-not-connected", 60)) }
        finally { client.disconnectAll(); store.close() }
    }
}
