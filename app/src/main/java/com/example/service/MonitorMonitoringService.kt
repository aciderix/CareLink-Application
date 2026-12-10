package com.example.service

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.*
import androidx.core.app.ServiceCompat
import com.example.data.*
import com.example.model.*
import com.example.network.*
import com.example.security.PairingStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.ConcurrentHashMap

class MonitorMonitoringService : Service() {
    data class MonitorServiceState(
        val isRunning: Boolean = false,
        val monitoredRooms: List<RoomUnitState> = emptyList(),
        val activeAlerts: List<RoomAlertEvent> = emptyList(),
        val history: List<RoomAlertEvent> = emptyList(),
        val mutedRoomIds: Set<String> = emptySet(),
        val activeAudioRoomIds: Set<String> = emptySet(),
        val isContinuousAudioActive: Boolean = false,
        val noiseHighlightedRoomIds: Set<String> = emptySet(),
        val isTransmittingVoice: Boolean = false,
        val diagnostic: String? = null,
        val pendingActions: Set<String> = emptySet(),
        val notificationWarnings: List<String> = emptyList(),
        val nearbyRooms: List<LanDiscoveryManager.DiscoveredRoomBeacon> = emptyList(),
        val discoveryDiagnostic: String = "Recherche réseau en cours…",
        val isPaused: Boolean = false
    )

    companion object {
        const val NOISE_HIGHLIGHT_HOLD_MS = 6_000L
        const val ACTION_START = "monitor.START"; const val ACTION_REFRESH = "monitor.REFRESH"
        const val ACTION_ACKNOWLEDGE = "monitor.ACK"; const val ACTION_RESOLVE = "monitor.RESOLVE"
        const val ACTION_TOGGLE_ROOM_MUTE = "monitor.MUTE"; const val ACTION_START_TALK = "monitor.TALK"
        const val ACTION_STOP_TALK = "monitor.STOP_TALK"; const val ACTION_SET_THRESHOLD = "monitor.THRESHOLD"
        const val ACTION_FORGET = "monitor.FORGET"
        const val ACTION_RECONNECT = "monitor.RECONNECT"
        const val ACTION_SET_PAUSED = "monitor.SET_PAUSED"
        private val _state = MutableStateFlow(MonitorServiceState())
        val serviceState = _state.asStateFlow()
        private fun command(c: Context, action: String, id: String? = null, value: Int? = null) {
            c.startService(Intent(c, MonitorMonitoringService::class.java).setAction(action).apply {
                id?.let { putExtra("id", it) }; value?.let { putExtra("value", it) }
            })
        }
        fun startService(c: Context) {
            val i = Intent(c, MonitorMonitoringService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
        }
        fun stopService(c: Context) { c.stopService(Intent(c, MonitorMonitoringService::class.java)) }
        fun refresh(c: Context) = command(c, ACTION_REFRESH)
        fun eventAction(c: Context, id: String, resolve: Boolean) = command(c, if (resolve) ACTION_RESOLVE else ACTION_ACKNOWLEDGE, id)
        fun eventActions(c: Context, ids: List<String>, resolve: Boolean) {
            // The snapshot excludes events arriving after the user's tap; bounded Binder payloads.
            ids.distinct().chunked(256).forEach { batch ->
                c.startService(Intent(c, MonitorMonitoringService::class.java)
                    .setAction(if (resolve) ACTION_RESOLVE else ACTION_ACKNOWLEDGE)
                    .putStringArrayListExtra("events", ArrayList(batch)))
            }
        }
        fun toggleRoomMute(c: Context, id: String) = command(c, ACTION_TOGGLE_ROOM_MUTE, id)
        fun startTalkBack(c: Context, id: String) = command(c, ACTION_START_TALK, id)
        fun stopTalkBack(c: Context) { if (_state.value.isRunning) command(c, ACTION_STOP_TALK) }
        fun sendRemoteThreshold(c: Context, id: String, threshold: Int) = command(c, ACTION_SET_THRESHOLD, id, threshold)
        fun forget(c: Context, id: String) = command(c, ACTION_FORGET, id)
        fun reconnect(c: Context, id: String) = command(c, ACTION_RECONNECT, id)
        fun setMonitoringPaused(c: Context, paused: Boolean) {
            val intent = Intent(c, MonitorMonitoringService::class.java).setAction(ACTION_SET_PAUSED).putExtra("paused", paused)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(intent) else c.startService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: PreferencesManager
    private lateinit var store: EventStore
    private var alerts: AlertManager? = null
    private var client: MonitorClient? = null
    private var discovery: LanDiscoveryManager? = null
    private var wake: PowerManager.WakeLock? = null
    private var networkLocks: LocalNetworkLocks? = null
    private val rooms = ConcurrentHashMap<String, RoomUnitState>()
    private val lastTelemetry = ConcurrentHashMap<String, Long>()
    private val noiseHighlightUntil = ConcurrentHashMap<String, Long>()
    /** Thresholds sent to a room and not yet confirmed by its SETTINGS_APPLIED reply. */
    private val pendingThresholds = ConcurrentHashMap<String, Int>()
    private val nearby = ConcurrentHashMap<String, Pair<LanDiscoveryManager.DiscoveredRoomBeacon, Long>>()
    private var talkDeadline: Job? = null
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate(); prefs = PreferencesManager(this); store = EventStore(this)
        CareLinkNotificationHelper.createNotificationChannels(this)
    }

    private fun foreground(microphone: Boolean = false) {
        var type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        if (microphone && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        ServiceCompat.startForeground(this, 1002, statusNotification(), type)
    }

    private fun statusNotification(): Notification {
        val state = _state.value
        val paused = prefs.isMonitoringPaused
        val offline = state.monitoredRooms.count { it.status == RoomStatus.DISCONNECTED }
        val activeAudio = state.activeAudioRoomIds.size
        val summary = when {
            paused -> "Notifications de perte de signal suspendues"
            offline > 0 -> "Écoute continue · $activeAudio/${state.monitoredRooms.size} chambres · $offline hors ligne"
            else -> "Écoute continue · $activeAudio/${state.monitoredRooms.size} chambres actives"
        }
        return CareLinkNotificationHelper.ongoing(
            this,
            if (paused) "CareLink · Veilleur en pause" else "CareLink · Veilleur",
            summary
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SET_PAUSED && intent.hasExtra("paused")) {
            try {
                val paused = intent.getBooleanExtra("paused", false)
                alerts?.setMonitoringPaused(paused) ?: CareLinkNotificationHelper.setMonitoringPaused(this, paused)
            } catch (_: Exception) { _state.update { it.copy(diagnostic = "Impossible d’enregistrer la pause. Vérifiez l’état du poste.") } }
        }
        _state.update { it.copy(isPaused = prefs.isMonitoringPaused, mutedRoomIds = prefs.mutedRoomIds) }
        if (!running) {
            try { foreground() } catch (_: Exception) {
                _state.value = MonitorServiceState(isPaused = prefs.isMonitoringPaused, mutedRoomIds = prefs.mutedRoomIds,
                    diagnostic = "Démarrage refusé par Android. Ouvrez l’application pour reprendre.")
                stopSelf(); return START_NOT_STICKY
            }
            running = true; _state.update { it.copy(isRunning = true) }
            initialize()
        } else if (intent?.action == ACTION_SET_PAUSED) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(1002, statusNotification())
        }
        val id = intent?.getStringExtra("id")
        scope.launch {
            try {
                when (intent?.action) {
                    ACTION_REFRESH -> refreshRooms()
                    ACTION_RECONNECT -> if (id != null) { client?.forget(id); refreshRooms() }
                    ACTION_ACKNOWLEDGE, ACTION_RESOLVE -> {
                        val snapshot = intent.getStringArrayListExtra("events")?.take(256) ?: listOfNotNull(id)
                        alerts?.transitionMany(snapshot, intent.action == ACTION_RESOLVE)
                        _state.update { it.copy(pendingActions = store.pendingCommandIds()) }
                    }
                    ACTION_TOGGLE_ROOM_MUTE -> if (id != null) {
                        val nextMuted = prefs.setRoomMuted(id, !prefs.isRoomMuted(id))
                        client?.setMutedRooms(nextMuted)
                        _state.update { it.copy(mutedRoomIds = nextMuted) }
                    }
                    ACTION_START_TALK -> if (id != null) {
                        withContext(Dispatchers.Main) { foreground(true) }
                        client?.startSpeaking(id)
                        talkDeadline?.cancel()
                        talkDeadline = scope.launch { delay(30000); client?.stopSpeaking(); withContext(Dispatchers.Main) { foreground() } }
                    }
                    ACTION_STOP_TALK -> { talkDeadline?.cancel(); client?.stopSpeaking(); withContext(Dispatchers.Main) { foreground() } }
                    ACTION_SET_THRESHOLD -> if (id != null) {
                        val value = intent.getIntExtra("value", 55).coerceIn(35, 85)
                        val name = rooms[id]?.name ?: "la chambre"
                        if (client?.sendThresholdUpdate(id, value) == true) {
                            pendingThresholds[id] = value
                            _state.update { it.copy(diagnostic = "Seuil $value envoyé à $name · attente de confirmation…") }
                            scope.launch {
                                delay(8000)
                                if (pendingThresholds.remove(id, value))
                                    _state.update { it.copy(diagnostic = "Seuil $value non confirmé par $name. Vérifiez la connexion puis réessayez.") }
                            }
                        } else _state.update { it.copy(diagnostic = "$name n’est pas connectée : seuil $value non envoyé. Réessayez après reconnexion.") }
                    }
                    ACTION_FORGET -> if (id != null) {
                        client?.forget(id); PairingStore(this@MonitorMonitoringService).forget(id)
                        val nextMuted = prefs.setRoomMuted(id, false)
                        client?.setMutedRooms(nextMuted)
                        rooms.remove(id); noiseHighlightUntil.remove(id)
                        _state.update { it.copy(mutedRoomIds = nextMuted) }
                        publish()
                    }
                }
            } catch (_: Exception) { _state.update { it.copy(diagnostic = "Action impossible. Vérifiez la connexion et les autorisations.") } }
        }
        return START_STICKY
    }

    private fun currentHighlightedRoomIds(now: Long = SystemClock.elapsedRealtime()): Set<String> {
        noiseHighlightUntil.entries.removeAll { it.value <= now }
        return noiseHighlightUntil.keys.toSet()
    }

    private fun markNoiseHighlight(roomId: String) {
        val now = SystemClock.elapsedRealtime()
        noiseHighlightUntil[roomId] = now + NOISE_HIGHLIGHT_HOLD_MS
        _state.update { it.copy(noiseHighlightedRoomIds = currentHighlightedRoomIds(now)) }
    }

    private fun initialize() = scope.launch {
        try {
            store.prune()
            val manager = AlertManager(this@MonitorMonitoringService, store); alerts = manager
            manager.refreshNotifications()
            launch { manager.history.collect { events -> _state.update { it.copy(history = events, activeAlerts = events.filterNot { e -> e.resolved }) } } }
            val network = MonitorClient(this@MonitorMonitoringService, store); client = network
            val initialMuted = prefs.mutedRoomIds
            network.setMutedRooms(initialMuted)
            _state.update { it.copy(mutedRoomIds = initialMuted) }
            network.onRoomAlertReceived = { event ->
                if (running) {
                    manager.triggerAlert(event)
                    if (event.eventType == AlertEventType.SOUND_ALERT && !event.resolved) {
                        markNoiseHighlight(event.roomId)
                    }
                }
            }
            network.onRoomTelemetryReceived = { room -> if (running) receive(room) }
            network.onRoomDisconnected = { id, message -> if (running) disconnect(id, message) }
            network.onRoomConnected = { id, address ->
                if (running) {
                    rooms.computeIfPresent(id) { _, room -> room.copy(ipAddress = address, enrollmentPending = false,
                        diagnostic = "Connexion authentifiée. Attente des données de capture…", status = RoomStatus.VERIFYING).also {
                            if (room.enrollmentPending) lastTelemetry[id] = SystemClock.elapsedRealtime()
                        } }
                    publish()
                }
            }
            network.onAudioStateChanged = { activeIds, playing, error ->
                _state.update {
                    it.copy(
                        activeAudioRoomIds = activeIds,
                        isContinuousAudioActive = playing || activeIds.isNotEmpty(),
                        diagnostic = error ?: it.diagnostic
                    )
                }
            }
            network.onSettingsApplied = { roomId, value ->
                pendingThresholds.remove(roomId)
                _state.update { it.copy(diagnostic = "Seuil $value appliqué par ${rooms[roomId]?.name ?: "la chambre"}") }
            }
            network.talkBackTransmitter.onStatusChanged = { active -> _state.update { it.copy(isTransmittingVoice = active) } }
            network.talkBackTransmitter.onError = { message -> _state.update { it.copy(isTransmittingVoice = false, diagnostic = message) } }
            refreshRooms()
            discovery = LanDiscoveryManager(this@MonitorMonitoringService).also { d ->
                d.addBeaconListener { b ->
                    if (running) {
                        if (nearby.size < 128 || nearby.containsKey(b.id)) nearby[b.id] = b to SystemClock.elapsedRealtime()
                        if (rooms.containsKey(b.id)) network.connectToRoom(b.id, b.ipAddress)
                    }
                }
                d.onDiagnostic = { text -> _state.update { it.copy(discoveryDiagnostic = text) } }
                d.startListening()
            }
            networkLocks = LocalNetworkLocks(this@MonitorMonitoringService).also { it.acquire() }
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CareLink:Monitor")
                .apply { setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L) }
            var lastPruned = SystemClock.elapsedRealtime()
            var lastWakeRenewed = lastPruned
            while (isActive) {
                if (SystemClock.elapsedRealtime() - lastPruned > 3600000) { store.prune(); manager.publish(); lastPruned = SystemClock.elapsedRealtime() }
                if (wake?.isHeld == false || SystemClock.elapsedRealtime() - lastWakeRenewed >= 6 * 60 * 60 * 1000L) {
                    wake?.acquire(12 * 60 * 60 * 1000L); lastWakeRenewed = SystemClock.elapsedRealtime()
                }
                val now = SystemClock.elapsedRealtime()
                for ((id, room) in rooms) {
                    if (now - (lastTelemetry[id] ?: now) > 7500 && !room.enrollmentPending)
                        disconnect(id, if (room.status == RoomStatus.DISCONNECTED) room.diagnostic else "Aucune télémétrie récente. Surveillance interrompue.")
                }
                nearby.entries.removeAll { now - it.value.second > 15000 }
                network.checkDeadlines()
                _state.update {
                    it.copy(
                        nearbyRooms = nearby.values.map { entry -> entry.first }.sortedBy { entry -> entry.id },
                        noiseHighlightedRoomIds = currentHighlightedRoomIds(now),
                        pendingActions = store.pendingCommandIds(),
                        notificationWarnings = CareLinkNotificationHelper.readiness(this@MonitorMonitoringService)
                    )
                }
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(1002, statusNotification())
                delay(1000)
            }
        } catch (e: Exception) {
            if (e !is CancellationException) {
                _state.update { it.copy(diagnostic = "Surveillance interrompue : journal ou service indisponible", isRunning = false,
                    isContinuousAudioActive = false, activeAudioRoomIds = emptySet(),
                    monitoredRooms = rooms.values.map { r -> r.copy(status = RoomStatus.DISCONNECTED, isMicOperational = false) }) }
                client?.disconnectAll(); discovery?.release()
                CareLinkNotificationHelper.restartReminder(this@MonitorMonitoringService)
                stopSelf()
            }
        }
    }

    private fun refreshRooms() {
        for (room in PairingStore(this).rooms()) {
            val pending = room.enrolling
            val initial = RoomUnitState(room.id, room.name, room.address, enrollmentPending = pending,
                diagnostic = if (pending) "Appairage en attente de confirmation. Gardez le QR ouvert sur la chambre." else "Connexion à la chambre en cours…")
            rooms.compute(room.id) { _, old -> if (old == null || pending) initial else old }
            if (pending) alerts?.recoverIncident(room.id, AlertEventType.DISCONNECTION)
            lastTelemetry.putIfAbsent(room.id, SystemClock.elapsedRealtime())
            client?.connectToRoom(room.id, room.address)
        }
        client?.syncAllAudioStreams()
        publish()
    }

    @Synchronized private fun receive(room: RoomUnitState) {
        lastTelemetry[room.id] = SystemClock.elapsedRealtime(); rooms[room.id] = room
        if (room.status == RoomStatus.ALERT || (room.isMicOperational && room.currentDecibels >= room.noiseThresholdDb)) {
            markNoiseHighlight(room.id)
        }
        publish()
        alerts?.recoverIncident(room.id, AlertEventType.DISCONNECTION)
        if (room.isMicOperational) alerts?.recoverIncident(room.id, AlertEventType.MIC_ERROR)
        if (!room.isMicOperational && room.status != RoomStatus.VERIFYING) alerts?.incident(room, AlertEventType.MIC_ERROR, room.diagnostic.ifBlank { "Capture non vérifiée" })
        if (room.batteryPercent in 0..14 && !room.isCharging) alerts?.incident(room, AlertEventType.LOW_BATTERY, "Batterie ${room.batteryPercent}% · brancher la chambre")
        if (room.isCharging || room.batteryPercent >= 20) alerts?.recoverIncident(room.id, AlertEventType.LOW_BATTERY)
        if ((room.temperatureC ?: 0f) >= 45f) alerts?.incident(room, AlertEventType.SERVICE_INTERRUPTED, "Température batterie élevée : ${room.temperatureC} °C")
        if (room.temperatureC != null && room.temperatureC < 42f) alerts?.recoverIncident(room.id, AlertEventType.SERVICE_INTERRUPTED)
    }

    @Synchronized private fun disconnect(id: String, message: String) {
        val room = rooms[id] ?: return
        val pending = PairingStore(this).rooms().firstOrNull { it.id == id }?.enrolling == true
        rooms[id] = room.copy(status = if (pending) RoomStatus.VERIFYING else RoomStatus.DISCONNECTED,
            isMicOperational = false, diagnostic = message, enrollmentPending = pending)
        noiseHighlightUntil.remove(id)
        publish()
        if (!pending && SystemClock.elapsedRealtime() - (lastTelemetry[id] ?: 0) > 7500)
            alerts?.incident(room, AlertEventType.DISCONNECTION, message)
    }

    private fun publish() {
        _state.update {
            it.copy(
                monitoredRooms = rooms.values.sortedBy { r -> r.name },
                noiseHighlightedRoomIds = currentHighlightedRoomIds()
            )
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) { CareLinkNotificationHelper.restartReminder(this); stopSelf() }

    override fun onDestroy() {
        running = false; scope.cancel(); discovery?.release(); client?.disconnectAll(); alerts?.release()
        networkLocks?.close()
        runCatching { if (wake?.isHeld == true) wake?.release() }
        _state.value = MonitorServiceState(
            isPaused = prefs.isMonitoringPaused,
            mutedRoomIds = prefs.mutedRoomIds,
            diagnostic = _state.value.diagnostic,
            monitoredRooms = rooms.values.map { it.copy(status = RoomStatus.DISCONNECTED, isMicOperational = false) }
        )
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE); super.onDestroy()
    }
}
