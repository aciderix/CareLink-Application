package com.example.network

import android.content.Context
import com.example.audio.MultiRoomAudioMixer
import com.example.audio.TalkBackTransmitter
import com.example.data.EventStore
import com.example.model.*
import com.example.security.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class MonitorClient(private val context: Context, private val store: EventStore) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pairing = PairingStore(context)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val addresses = ConcurrentHashMap<String, RoomAddresses>()
    private val connections = ConcurrentHashMap<String, SecureSession>()
    private val audioJobs = ConcurrentHashMap<String, Job>()
    private val audioSessions = ConcurrentHashMap<String, SecureSession>()
    private val activeAudioRooms = ConcurrentHashMap.newKeySet<String>()
    private val mixer = MultiRoomAudioMixer(context)
    @Volatile private var mutedRooms: Set<String> = emptySet()
    @Volatile private var talkBackSuspended = false
    @Volatile private var mixerPlaying = false
    @Volatile private var audioError: String? = null
    val talkBackTransmitter = TalkBackTransmitter(context)
    var onRoomTelemetryReceived: ((RoomUnitState) -> Unit)? = null
    var onRoomAlertReceived: ((RoomAlertEvent) -> Unit)? = null
    var onRoomDisconnected: ((String, String) -> Unit)? = null
    var onRoomConnected: ((String, String) -> Unit)? = null
    var onAudioStateChanged: ((Set<String>, Boolean, String?) -> Unit)? = null
    var onSettingsApplied: ((String, Int) -> Unit)? = null

    init {
        mixer.onStatusChanged = { playing, error ->
            mixerPlaying = playing
            audioError = error
            notifyAudioState()
        }
        mixer.start()
    }

    private fun notifyAudioState() {
        onAudioStateChanged?.invoke(activeAudioRooms.toSet(), mixerPlaying, audioError)
    }

    @Synchronized fun connectToRoom(roomId: String, ipAddress: String, controlPort: Int = 9877) {
        if (pairing.rooms().none { it.id == roomId }) return
        if (connections.containsKey(roomId)) return // An unauthenticated beacon cannot redirect an established session.
        addresses.getOrPut(roomId) { RoomAddresses() }.offer(ipAddress)
        if (jobs[roomId]?.isActive == true) return
        jobs[roomId] = scope.launch {
            var backoff = 1000L
            while (isActive && pairing.rooms().any { it.id == roomId }) {
                var session: SecureSession? = null
                val saved = pairing.rooms().firstOrNull { it.id == roomId } ?: break
                val room = saved.copy(address = addresses[roomId]?.next() ?: saved.address)
                try {
                    session = SecureTransport(context).connect(room, "control", controlPort)
                    pairing.updateAddress(roomId, room.address)
                    connections[roomId] = session; backoff = 1000
                    onRoomConnected?.invoke(roomId, room.address)
                    syncAudioStreamForRoom(roomId)
                    coroutineScope {
                        val activeSession = session
                        val sender = launch {
                            try {
                                while (isActive) {
                                    activeSession.send(JSONObject().put("cmd", "PING"))
                                    for ((id, action) in store.commands(roomId)) activeSession.send(JSONObject().put("cmd", action).put("eventId", id))
                                    delay(2000)
                                }
                            } catch (_: Exception) { activeSession.close() }
                        }
                        try {
                            while (isActive) {
                                val j = activeSession.receiveJson()
                                when (j.getString("type")) {
                                    "PONG" -> Unit // PONG does not establish capture health.
                                    "EVENT" -> {
                                        val event = RoomAlertEvent.fromJson(j).copy(remote = true)
                                        require(event.roomId == roomId)
                                        onRoomAlertReceived?.invoke(event) // Persists before the receipt is sent.
                                        activeSession.send(JSONObject().put("cmd", "RECEIVED").put("eventId", event.eventId).put("revision", event.revision))
                                    }
                                    "SETTINGS_APPLIED" -> onSettingsApplied?.invoke(roomId, j.getInt("threshold"))
                                    "ROOM_TELEMETRY" -> {
                                        require(j.getInt("version") == 2 && j.getString("id") == roomId)
                                        val age = j.getLong("captureAgeMs")
                                        val operational = j.getBoolean("isMicOperational") && age < 2000
                                        val reported = RoomStatus.valueOf(j.getString("status"))
                                        val status = if (!operational && reported !in listOf(RoomStatus.DEGRADED, RoomStatus.VERIFYING)) RoomStatus.MIC_ERROR else reported
                                        onRoomTelemetryReceived?.invoke(RoomUnitState(id = roomId, name = j.getString("name").take(80),
                                            ipAddress = room.address, status = status, currentDecibels = j.getInt("decibels"),
                                            noiseThresholdDb = j.getInt("threshold"), batteryPercent = j.getInt("battery"),
                                            isCharging = j.getBoolean("isCharging"), isMicOperational = operational,
                                            lastSeenTimestamp = System.currentTimeMillis(), captureAgeMs = age,
                                            samplesCaptured = j.getLong("samples"), diagnostic = j.optString("diagnostic"),
                                            temperatureC = if (j.has("temperatureC")) j.getDouble("temperatureC").toFloat() else null))
                                    }
                                    else -> throw IllegalArgumentException("Protocole incompatible")
                                }
                            }
                        } finally { sender.cancel(); activeSession.close() }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { onRoomDisconnected?.invoke(roomId, ConnectionDiagnostic.describe(e, room.address, room.enrolling)) }
                finally {
                    session?.let { connections.remove(roomId, it); it.close() }
                    stopAudioStream(roomId)
                }
                delay(backoff); backoff = (backoff * 2).coerceAtMost(15000)
            }
        }
    }

    @Synchronized fun setMutedRooms(muted: Set<String>) {
        mutedRooms = muted.toSet()
        syncAllAudioStreams()
    }

    @Synchronized fun syncAllAudioStreams() {
        val pairedIds = pairing.rooms().map { it.id }.toSet()
        for (existing in audioJobs.keys.toList()) {
            if (existing !in pairedIds) stopAudioStream(existing)
        }
        for (id in pairedIds) syncAudioStreamForRoom(id)
    }

    @Synchronized private fun syncAudioStreamForRoom(roomId: String) {
        val room = pairing.rooms().firstOrNull { it.id == roomId }
        val shouldStream = room != null && !room.enrolling && roomId !in mutedRooms && !talkBackSuspended && connections.containsKey(roomId)
        if (!shouldStream) {
            stopAudioStream(roomId)
            return
        }
        if (audioJobs[roomId]?.isActive == true) return
        audioJobs[roomId] = scope.launch {
            var backoff = 1000L
            while (isActive && roomId !in mutedRooms && !talkBackSuspended && connections.containsKey(roomId)) {
                val current = pairing.rooms().firstOrNull { it.id == roomId } ?: break
                if (current.enrolling) break
                var local: SecureSession? = null
                try {
                    local = SecureTransport(context).connect(current, "audio", 9878)
                    audioSessions[roomId] = local
                    backoff = 1000L
                    var first = true
                    while (isActive && roomId !in mutedRooms && !talkBackSuspended) {
                        val packet = local.receive()
                        mixer.pushPacket(roomId, packet)
                        if (first) {
                            first = false
                            activeAudioRooms.add(roomId)
                            notifyAudioState()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Other room audio streams continue unaffected while this room retries.
                } finally {
                    local?.let { audioSessions.remove(roomId, it); it.close() }
                    activeAudioRooms.remove(roomId)
                    mixer.removeRoom(roomId)
                    notifyAudioState()
                }
                if (roomId in mutedRooms || talkBackSuspended || !connections.containsKey(roomId)) break
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(8000L)
            }
        }
    }

    @Synchronized private fun stopAudioStream(roomId: String) {
        audioJobs.remove(roomId)?.cancel()
        audioSessions.remove(roomId)?.close()
        activeAudioRooms.remove(roomId)
        mixer.removeRoom(roomId)
        notifyAudioState()
    }

    /** Sends the threshold on the authenticated control channel; false when the room is not connected or the write failed. */
    fun sendThresholdUpdate(roomId: String, thresholdDb: Int): Boolean {
        require(thresholdDb in 35..85)
        val session = connections[roomId] ?: return false
        return runCatching { session.send(JSONObject().put("cmd", "SET_THRESHOLD").put("value", thresholdDb)) }.isSuccess
    }

    @Synchronized fun startSpeaking(roomId: String) {
        talkBackSuspended = true
        mixer.setPaused(true)
        syncAllAudioStreams()
        val room = pairing.rooms().first { it.id == roomId }
        talkBackTransmitter.startTransmitting(room)
    }

    @Synchronized fun stopSpeaking() {
        talkBackTransmitter.stopTransmitting()
        talkBackSuspended = false
        mixer.setPaused(false)
        syncAllAudioStreams()
    }

    fun refresh() { pairing.rooms().forEach { connectToRoom(it.id, it.address) }; syncAllAudioStreams() }
    fun checkDeadlines() {
        connections.values.forEach { it.checkWriteDeadline() }; talkBackTransmitter.checkDeadline()
    }
    @Synchronized fun forget(id: String) {
        jobs.remove(id)?.cancel(); connections.remove(id)?.close(); addresses.remove(id)
        stopAudioStream(id)
    }
    @Synchronized fun disconnectAll() {
        audioJobs.keys.toList().forEach { stopAudioStream(it) }
        mixer.release()
        talkBackTransmitter.release()
        connections.values.forEach { it.close() }
        connections.clear()
        scope.cancel()
        jobs.clear()
    }
}
