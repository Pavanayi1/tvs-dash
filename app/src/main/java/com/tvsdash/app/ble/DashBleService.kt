package com.tvsdash.app.ble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.tvsdash.app.R
import com.tvsdash.app.logging.AppLogger
import com.tvsdash.app.settings.AppSettings
import com.tvsdash.app.ui.AppForegroundState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.ArrayDeque

/**
 * Owns the BLE connection to the TVS Apache SmartXonnect cluster: the plaintext
 * handshake, telemetry notifications, and the navigation / caller / message /
 * music writes. Runs as a foreground service so it survives while the app is
 * backgrounded (e.g. while a maps app is in front).
 */
@SuppressLint("MissingPermission") // permissions are checked before starting this service
class DashBleService : LifecycleService() {

    enum class ConnectionState { DISCONNECTED, CONNECTING, AUTHENTICATED }

    data class NotificationSent(val text: String, val icon: DashProtocol.NotificationIcon)

    companion object {
        private const val CHANNEL_ID = "dash_connection"
        private const val NOTIFICATION_ID = 1
        /** Separate, alerting channel: the rider must actually notice these, unlike the ongoing status one. */
        private const val ALERT_CHANNEL_ID = "dash_alerts"
        private const val NOTIFICATION_CLEAR_DELAY_MS = 5000L
        /** The dash's bottom banner shows at most 16 characters. */
        // The protocol accepts 16 chars but the Gen-3 banner's viewport clips at
        // ~13 (R38 ruler photos: "1234567890123" of a 16-char send) - so 13 is
        // the width that decides static-vs-marquee and sizes each marquee frame.
        private const val NOTIFICATION_BANNER_CHARS = 13
        /** TVS 'I' text line: visible width before the marquee kicks in (tune on the bike). */
        private const val TVS_BANNER_CHARS = 12
        /** A queued GATT op that never gets its callback is released after this. */
        private const val GATT_OP_TIMEOUT_MS = 1_500L
        /** Gap after each frame to the TVS cluster (official app: 100 ms). */
        private const val TVS_WRITE_GAP_MS = 80L
        /** Smart-button repeats while held arrive ~0.5-0.65 s apart; a longer gap ends the press. */
        private const val BTN_GAP_MS = 800L
        /** A press whose repeats span this long is a long press (hang up / reject). */
        private const val BTN_LONG_MS = 900L
        /** How long one word-wrapped message page stays on the TVS dash. */
        private const val TVS_PAGE_MS = 1_800L
        /** Music pages flip faster (song titles are glanced, not read). */
        private const val TVS_MUSIC_PAGE_MS = 900L
        /** Inside this distance to the next turn, only the call screen may interrupt navigation. */
        private const val NAV_QUIET_METERS = 400
        /** How long "You Arrived" stays on the dash after the route ends. */
        private const val ARRIVED_HOLD_MS = 12_000L
        /** Per-character marquee step; ~3 chars/sec reads comfortably at a glance. */
        private const val MARQUEE_STEP_MS = 320L
        /** How many times a long message scrolls fully before the banner clears. */
        private const val MARQUEE_CYCLES = 2
        /** Separates the end of one marquee pass from the start of the next. */
        private const val MARQUEE_GAP = "   "
        /** Grace period before a removed nav notification blanks the center guidance. */
        private const val GUIDANCE_CLEAR_DELAY_MS = 4000L
        /** How long the "Hi <name>!" connect greeting stays on the center display before clearing. */
        private const val GREETING_MS = 6000L
        /**
         * If a handshake doesn't reach AUTHENTICATED within this long, drop the
         * link and re-scan. Armed at LINK-UP (not on m1): a reused/zombie ACL
         * never re-sends m1, so an m1-armed timer can leave a silent connection
         * unguarded forever (field log 20260709_173524, 19:17:15). A bonded dash
         * finishes the whole handshake in ~3s and kicks unauthenticated links
         * itself at ~15s, so 25s means "dead or dash still booting - recycle".
         * A genuine first pairing includes the rider physically confirming the
         * "add device" prompt on the dash (~30s in field logs), so it gets a
         * much longer budget. We never clear the pairing here (see the
         * cmd=HELLO handler: the dash owns the prompt decision, not us).
         */
        private const val HANDSHAKE_TIMEOUT_KNOWN_MS = 25_000L
        private const val HANDSHAKE_TIMEOUT_FIRST_PAIR_MS = 75_000L
        /**
         * Grace between SEEING the bike advertise and actually connecting. The
         * dash's radio wakes well before its pairing manager after ignition-on;
         * connecting into that gap stalls the handshake and - hammered
         * repeatedly - can push the dash into re-showing its "add device"
         * prompt (R21 field report). Ten seconds of settling lets the dash
         * finish waking before our first attempt.
         */
        private const val CONNECT_SETTLE_MS = 10_000L
        /** Cooldown before rescanning after a stalled handshake: one quickish retry, then hang back. */
        private const val RETRY_COOLDOWN_FIRST_MS = 15_000L
        private const val RETRY_COOLDOWN_LATER_MS = 45_000L
        /** Hold at least this long for a LONG press (from live calibration: taps were <210ms, holds seconds). */
        private const val LONG_PRESS_MS = 400L
        /** After a short release, wait this long for a second click before deciding it was a SINGLE. */
        private const val DOUBLE_CLICK_WINDOW_MS = 350L
        /**
         * Last-resort cap on a push-to-talk hold from the handlebar. The intercom's
         * own 30 s floor watchdog deliberately exempts push-to-talk, so a stuck
         * button would otherwise keep the rider's mic open and the pillion's
         * channel jammed for the rest of the call. Nobody holds a bike button for a
         * full minute to speak.
         */
        private const val BIKE_PTT_MAX_HOLD_MS = 60_000L
        /** How often the reconnect watchdog checks that we're linked (or retries). */
        private const val RECONNECT_WATCHDOG_MS = 20_000L
        /** A foreground (direct) connect attempt stuck this long is recycled and retried. */
        private const val STUCK_CONNECTING_MS = 45_000L
        /**
         * A background (autoConnect=true) attempt stuck this long is recycled once
         * as a rare safety net for the "autoConnect silently never fires" quirk.
         * Kept LONG (10 min): field logs proved autoConnect DOES relink on its own
         * the instant the dash powers back on (ignition-on → reconnected in ~3 s),
         * so recycling every 90 s just churned the radio with failed connects while
         * the bike was simply off (dash BLE powers down with the ignition). Leaving
         * the low-power autoConnect pending is both correct and battery-friendly.
         */
        private const val STUCK_BACKGROUND_MS = 600_000L
        const val EXTRA_DEVICE_ADDRESS = "device_address"

        private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
        val connectionState: StateFlow<ConnectionState> = _connectionState



        private val _navNotificationText = MutableStateFlow<String?>(null)
        val navNotificationText: StateFlow<String?> = _navNotificationText

        /** Human-readable name of the bike we're connected/connecting to (e.g. "KTM3638"). */
        private val _deviceName = MutableStateFlow<String?>(null)
        val deviceName: StateFlow<String?> = _deviceName

        /** Live signal strength in dBm while authenticated, polled every few seconds; null when unknown. */
        private val _signalRssi = MutableStateFlow<Int?>(null)
        val signalRssi: StateFlow<Int?> = _signalRssi



        /** Live TVS cluster telemetry (speed/RPM/gear/odo/fuel) - drives the Live Dash + ride recorder. */
        private val _tvsTelemetry = MutableStateFlow(TvsProtocol.Telemetry())
        val tvsTelemetry: StateFlow<TvsProtocol.Telemetry> = _tvsTelemetry

        /** Raw smart-button frames ('Y' value) for the Developer screen / calibration. */
        private val _smartButton = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val smartButton: SharedFlow<String> = _smartButton

        /** True while the connected dash is a TVS apache112 cluster. */
        val isTvs: Boolean get() = runningInstance?.let { it.tvsReady || it.entorqVariant != null } == true

        /** Show an incoming caller's name on the dash (from the dialer's call notification). */
        fun sendCallerIfRunning(name: String) {
            runningInstance?.sendCaller(name)
        }

        /** Direct TVS nav push for the Symbol Test screen: picto code, metres, line text. */
        fun sendTvsNavIfRunning(picto: Int, meters: Int, text: String) {
            runningInstance?.tvsTestNav(picto, meters, text)
        }

        fun start(context: Context, deviceAddress: String) {
            val intent = Intent(context, DashBleService::class.java)
                .putExtra(EXTRA_DEVICE_ADDRESS, deviceAddress)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DashBleService::class.java))
        }

        // Simple same-process bridge so other components (notification listener,
        // controller state machine) can reach the running service instance
        // without binder/messenger plumbing. Null when the service isn't running.
        private var runningInstance: DashBleService? = null

        /** True while the connection service is alive (its own process component, not just the app). */
        val isRunning: Boolean get() = runningInstance != null

        private var lastEnsureMs = 0L

        /**
         * Bring the service up if it isn't already, from wherever we are.
         *
         * The reason this exists: every dash-bound call below is an
         * `...IfRunning` no-op when the service is dead, and the service CAN be
         * dead while the app process is very much alive - the notification
         * listener is bound by the system independently, so turn beeps keep
         * playing (they're local audio) while nothing at all reaches the bike.
         * That's the exact "I hear beeps but the dash is blank until I open the
         * app" symptom: opening MainActivity was the only thing that restarted
         * the service.
         *
         * Starting a foreground service from the background is restricted on
         * Android 12+; we qualify via the battery-optimization exemption and
         * SYSTEM_ALERT_WINDOW, but a refusal must never take down the caller
         * (the notification listener especially), so it's caught and logged.
         * Throttled so a burst of nav notifications can't retry-storm.
         */
        fun ensureRunning(context: Context) {
            if (runningInstance != null) return
            // Throttle FIRST so the bail reasons below are logged at most once
            // per window - guidance calls this about once a second.
            val now = System.currentTimeMillis()
            if (now - lastEnsureMs < ENSURE_THROTTLE_MS) return
            lastEnsureMs = now
            val settings = AppSettings(context)
            // Every one of these used to be a silent return, which made the
            // commonest field report - "the beeps play but the dash stays
            // blank" - impossible to diagnose from a log: the listener fires,
            // nothing reaches the bike, and nothing says why.
            if (settings.userQuit) {
                AppLogger.log("BLE", "ensureRunning: SKIPPED - the rider pressed Stop. Open the app, or switch the ignition on, to clear it.")
                return
            }
            val address = settings.bondedDeviceAddress
            if (address == null) {
                AppLogger.log("BLE", "ensureRunning: SKIPPED - no bonded bike saved (pair one first)")
                return
            }
            AppLogger.log("BLE", "ensureRunning: service is down - restarting it for $address")
            try {
                start(context, address)
            } catch (e: Exception) {
                AppLogger.log("BLE", "!! ensureRunning: background start refused: $e")
            }
        }

        private const val ENSURE_THROTTLE_MS = 20_000L

        /** Idempotent: the alert channel must exist before anything posts to it, service up or not. */
        private fun ensureAlertChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    ALERT_CHANNEL_ID, "Alerts", NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Something the rider needs to fix, like the handlebar remote going dead."
                }
            )
        }

        fun sendNotificationIfRunning(text: String, icon: DashProtocol.NotificationIcon) {
            runningInstance?.sendNotification(text, icon)
        }

        /**
         * How long the service will sit unconnected before shutting itself
         * down. The app is started by the bike's Bluetooth connecting and by
         * boot, so without this it can end up running all day in a pocket on a
         * day the rider never rides.
         */
        const val NO_VEHICLE_TIMEOUT_MS = 10 * 60 * 1000L

        /**
         * Guidance seen more recently than this counts as "actively navigating"
         * and holds the idle shutdown off. Google Maps repeats its notification
         * every few seconds while a route is running, so a couple of minutes is
         * generous even through a tunnel or a long straight.
         */
        private const val NAV_ACTIVE_WINDOW_MS = 2 * 60 * 1000L

        /** Broadcast the Activity listens for, so the UI closes with the service. */
        const val ACTION_IDLE_SHUTDOWN = "com.tvsdash.app.IDLE_SHUTDOWN"

        /** Low-priority live status (overspeed readout): yields to any message currently on the banner. */
        fun sendSpeedBannerIfRunning(text: String) {
            runningInstance?.sendSpeedBanner(text)
        }

        /** Rides screen Record button. Null = service not running; false = no location permission. */
        fun startManualRecordingIfRunning(): Boolean? = runningInstance?.routeRecorder?.startManual()

        /** Rides screen Stop button. */
        fun stopRecordingIfRunning() {
            runningInstance?.routeRecorder?.stopManual()
        }

        /** Re-check the route-recording gate (setting toggled from the UI). */
        fun reevaluateRouteRecordingIfRunning() {
            runningInstance?.routeRecorder?.reevaluate()
        }

        /** Re-check location permission-dependent features (permission granted / app foregrounded). */
        fun reevaluateLocationIfRunning() {
            runningInstance?.reevaluateLocationFeatures()
        }

        /** Engine-vibration detection was toggled or recalibrated: restart it with fresh thresholds. */
        fun reevaluateEngineDetectIfRunning() {
            runningInstance?.vibrationMonitor?.reevaluate()
        }

        /** Notification action: fully quit - stop the service, drop notifications, close the app task. */
        const val ACTION_EXIT = "com.tvsdash.app.action.EXIT"
        /** Broadcast the running MainActivity listens for to finish its task on notification-exit. */
        const val ACTION_FINISH_ACTIVITY = "com.tvsdash.app.action.FINISH_ACTIVITY"

        fun sendTurnIconIfRunning(icon: DashProtocol.TurnIcon) {
            runningInstance?.sendTurnIcon(icon)
        }

        /** Updates the dash's center guidance view (distance/road/ETA/remaining distance), not the bottom notification banner. */
        fun sendGuidanceIfRunning(distanceText: String?, roadText: String?, etaText: String? = null, remainingDistanceText: String? = null) {
            runningInstance?.sendGuidance(distanceText, roadText, etaText, remainingDistanceText)
        }

        /**
         * Clear the dash's center guidance view when navigation ends (the nav
         * app's notification was removed). Debounced inside the service so a
         * transient remove+repost (which Google Maps does routinely while
         * navigating) doesn't blank the display for a frame.
         */
        fun clearGuidanceIfRunning() {
            runningInstance?.scheduleGuidanceClear()
        }

        /** Developer/idle-screen access to every center text slot (null = leave untouched, "" = blank). */
        fun sendDashTextIfRunning(
            distance: String? = null,
            info: String? = null,
            road: String? = null,
            eta: String? = null,
            remaining: String? = null,
        ) {
            runningInstance?.sendDashText(distance, info, road, eta, remaining)
        }

        /** Immediately blank the whole dash (center slots + bottom banner) - no debounce. */
        fun clearAllDashTextIfRunning() {
            runningInstance?.clearAllDashText()
        }
    }

    private var gatt: BluetoothGatt? = null
    private var currentDeviceAddress: String? = null
    private var lastRcmMask: Int = 0
    private var clearJob: Job? = null
    private var marqueeJob: Job? = null
    /**
     * Scrollers for the dash's CENTER text slots (the bottom banner has its own
     * in [marqueeJob]). Key = slot UUID, value = the text that slot is
     * currently scrolling, plus its job.
     *
     * Keeping the text is the whole trick: Maps reposts its guidance roughly
     * once a second, and restarting the scroll on each repost would leave every
     * long label frozen on its first frame forever. Same text = leave the
     * running scroll alone.
     */
    private val slotScrolls = java.util.concurrent.ConcurrentHashMap<java.util.UUID, Pair<String, Job>>()
    /** Edge-trigger so the arrival banner fires once per route, not on every repost. */
    @Volatile private var arrivalAnnounced = false
    private var guidanceClearJob: Job? = null
    private var lastNotificationIcon: DashProtocol.NotificationIcon = DashProtocol.NotificationIcon.NOTIFICATION_WAYPOINT
    private var rssiJob: Job? = null
    private var reconnectWatchdogJob: Job? = null
    private var handshakeTimeoutJob: Job? = null
    private var handshakeRecoveries: Int = 0
    /** Pending scan-found -> connect delay (dash boot grace); active means "we will connect shortly". */
    private var settleJob: Job? = null
    private var scanCallback: android.bluetooth.le.ScanCallback? = null
    @Volatile private var scanning: Boolean = false
    @Volatile private var scanTargetAddress: String? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // Guarded by gattQueueLock: ops are enqueued/finished on BLE binder threads
    // while teardown paths (adapter-off receiver, watchdog, handshake recovery)
    // clear the queue from the main thread - ArrayDeque is not thread-safe.
    // coalesceKey: non-null marks a "latest value wins" write (guidance labels,
    // marquee frames, banner) - enqueueing drops any still-pending write with
    // the same key, so a degraded link can never build an unbounded backlog of
    // stale frames. Control-plane ops (auth, CCCD, PRPC requests) keep null.
    private class GattOp(val coalesceKey: java.util.UUID?, val run: () -> Unit)
    private val gattQueueLock = Any()
    private val gattQueue = ArrayDeque<GattOp>()
    private var gattBusy = false
    /** Sequence number of the op in flight, so the stall watchdog only frees the op it armed for. */
    private var gattOpSeq = 0L
    private val gattHandler = android.os.Handler(android.os.Looper.getMainLooper())
    /** Link health counters for the TVS dash, logged once a minute while connected. */
    private var statWrites = 0; private var statRejected = 0; private var statTimeouts = 0; private var statCoalesced = 0

    private var connectingSinceMs: Long = 0L
    private var pendingAutoConnect: Boolean = false

    // ---------------- TVS ENTORQ (binary) cluster session ----------------
    /** Non-null once a newer binary ("ENTORQ") cluster is streaming; holds its byte-layout. */
    @Volatile private var entorqVariant: TvsBinaryProtocol.Variant? = null
    private var entorqCyclicJob: Job? = null
    /** Call state the binary keep-alive frame reports to the dash (ringing/accepted/ended/idle). */
    @Volatile private var entorqCallStatus: Int = TvsBinaryProtocol.CALL_IDLE
    /** True while a newer binary cluster is the active session. */
    private fun entorqActive(): Boolean = entorqVariant != null
    /** Either verified cluster is live and ready for content writes. */
    private fun dashReady(): Boolean = tvsReady || entorqActive()
    /** Verbose per-frame logging for the experimental binary path (RX/TX hex). */
    private fun binLog(msg: String) = AppLogger.log("TVSbin", msg)

    // ---------------- TVS apache112 cluster session ----------------
    /** True once the TVS handshake ran and the cluster is streaming - the TVS "authenticated". */
    @Volatile private var tvsReady = false
    private var tvsCyclicJob: Job? = null
    private var tvsNavJob: Job? = null
    /** Re-sends the caller frame every 400 ms while a call is ringing/active (as the official app does). */
    private var tvsCallJob: Job? = null
    @Volatile private var callerText = ""
    @Volatile private var callerSetMs = 0L
    /** Debug: keep the call screen up until this time even with no real call. */
    @Volatile private var callTestUntilMs = 0L
    /** Last time anything other than the keep-alive went to the dash. */
    @Volatile private var lastContentWriteMs = 0L
    /** Current guidance as the TVS N-frame sees it. picto null = no maneuver yet. */
    @Volatile private var navPicto: Int? = null
    @Volatile private var navMeters: Int = 0
    @Volatile private var navLine1: String = ""
    @Volatile private var navLine2: String = ""
    private var navScroll = 0
    private var navLastUpdateMs = 0L
    private val tvsNavKey = java.util.UUID.nameUUIDFromBytes("tvs-nav".toByteArray())
    private val tvsNavOKey = java.util.UUID.nameUUIDFromBytes("tvs-nav-o".toByteArray())
    private val tvsTextKey = java.util.UUID.nameUUIDFromBytes("tvs-text".toByteArray())
    private val tvsCallKey = java.util.UUID.nameUUIDFromBytes("tvs-call".toByteArray())
    /** Smart-button burst tracking (press = one or more 'Y' frames). */
    private var btnBurstStartMs = 0L
    private var btnBurstLastMs = 0L
    private var btnBurstValue = 0
    @Volatile private var btnIgnoreUntilMs = 0L
    private var btnDecideJob: Job? = null
    private var lastWeatherBannerMs = 0L
    private val MSG_MESSAGE = 0
    private val MSG_MUSIC = 1
    private val MSG_STATUS = 2

    private fun tvsWrite(frame: ByteArray, coalesceKey: java.util.UUID? = null, keepAlive: Boolean = false) {
        if (!keepAlive) lastContentWriteMs = System.currentTimeMillis()
        writeCharacteristic(TvsProtocol.CHAR_WRITE, frame, coalesceKey = coalesceKey, noResponse = true, quiet = coalesceKey != null)
    }

    /**
     * Is something on the dash that a keep-alive would knock off? The 'L'
     * (lean) and 'H' (clock) frames return the apache112 to its home screen
     * (battery + BT), which blanked the call and nav screens ~2 s after they
     * appeared. The official app never sends 'L' while its map screen is open,
     * and re-sends the caller name every 400 ms; we only keep the link alive
     * when the dash is idle, and nothing else has been sent for a while.
     */
    private fun dashBusy(): Boolean {
        val now = System.currentTimeMillis()
        return navActive() || callActive() || tvsCallJob?.isActive == true || now < bannerUntilMs ||
            marqueeJob?.isActive == true || now - lastContentWriteMs < TvsProtocol.CYCLIC_MS
    }

    /** Subscribe to 5501, replay the official app's start sequence, then go live. */
    private fun startTvsSession(g: BluetoothGatt) {
        AppLogger.log("TVS", "apache112 cluster detected - subscribing 5501 + START handshake on 5502")
        // A mid-ride link drop must not zero the trip: only a long absence starts a new ride.
        if (System.currentTimeMillis() - _tvsTelemetry.value.lastRxMs > 10 * 60_000L) com.tvsdash.app.analytics.LiveRideStats.reset()
        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        enableNotification(TvsProtocol.CHAR_NOTIFY)
        val s = AppSettings(this)
        val phone = (Build.MODEL ?: "Phone").take(16)
        val rider = s.userName?.trim()?.takeIf { it.isNotBlank() } ?: "Rider"
        lifecycleScope.launch {
            delay(300)
            for (f in TvsProtocol.handshake(phone, rider)) { tvsWrite(f); delay(80) }
            tvsReady = true
            handshakeTimeoutJob?.cancel(); handshakeTimeoutJob = null
            handshakeRecoveries = 0
            stopBleScan()
            _connectionState.value = ConnectionState.AUTHENTICATED
            AppLogger.log("TVS", ">>> CONNECTED (streaming) <<<")
            currentDeviceAddress?.let {
                s.markPairedBefore(it)
                val liveName = gatt?.device?.name?.takeIf { n -> n.isNotBlank() }
                if (liveName != null && liveName != s.bondedDeviceName) { s.bondedDeviceName = liveName; _deviceName.value = liveName }
            }
            updateForegroundNotification("Connected")
            startRssiPolling()
            tvsCyclicJob?.cancel()
            tvsCyclicJob = lifecycleScope.launch {
                var n = 0
                var clockDue = false
                while (isActive) {
                    delay(TvsProtocol.CYCLIC_MS)
                    // Keep the dash clock right (once a minute) - but only on the home screen.
                    if (++n % 30 == 0) clockDue = true
                    if (n % 30 == 0) {
                        AppLogger.log("TVS", "link: $statWrites writes, $statRejected busy/retried, $statTimeouts stalls freed, " +
                            "$statCoalesced superseded, queue=${synchronized(gattQueueLock) { gattQueue.size }}")
                    }
                    if (dashBusy()) continue
                    tvsWrite(TvsProtocol.CYCLIC, coalesceKey = java.util.UUID.nameUUIDFromBytes("tvs-l".toByteArray()), keepAlive = true)
                    if (clockDue) {
                        clockDue = false
                        tvsWrite(TvsProtocol.timeFrame(), coalesceKey = java.util.UUID.nameUUIDFromBytes("tvs-h".toByteArray()), keepAlive = true)
                    }
                }
            }
            sendGreeting()
        }
    }

    private fun stopTvsSession() {
        tvsReady = false
        tvsCyclicJob?.cancel(); tvsCyclicJob = null
        tvsNavJob?.cancel(); tvsNavJob = null
        tvsCallJob?.cancel(); tvsCallJob = null
        btnDecideJob?.cancel(); btnDecideJob = null
        navPicto = null
        stopEntorqSession()
    }

    /**
     * Subscribe to the newer unified "ENTORQ" binary cluster and stream its
     * telemetry. This dialect (service 5456534D-…, notify 5354 / write 5352,
     * 0x5A/0x5B binary frames) is used by newer-firmware Ntorq/Jupiter/Raider/
     * iQube/TVS X/Apache clusters — NOT the N112 this app was verified on.
     * UNVERIFIED: no such cluster to test against; best-effort.
     */
    private fun startEntorqSession(g: BluetoothGatt) {
        val model = AppSettings(this).bikeModel
        entorqVariant = model.clusterSupport().variant ?: TvsBinaryProtocol.Variant.APACHE
        AppLogger.log("TVS", "ENTORQ binary cluster detected (${model.label}, variant=$entorqVariant) — subscribing 5354 + binary handshake on 5352")
        if (System.currentTimeMillis() - _tvsTelemetry.value.lastRxMs > 10 * 60_000L) com.tvsdash.app.analytics.LiveRideStats.reset()
        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        enableNotification(TvsBinaryProtocol.CHAR_NOTIFY)
        entorqCallStatus = TvsBinaryProtocol.CALL_IDLE
        lifecycleScope.launch {
            delay(300)
            for (f in TvsBinaryProtocol.handshake()) { binLog("TX handshake ${TvsBinaryProtocol.hex(f)}"); entorqWrite(f); delay(80) }
            handshakeTimeoutJob?.cancel(); handshakeTimeoutJob = null
            handshakeRecoveries = 0
            stopBleScan()
            _connectionState.value = ConnectionState.AUTHENTICATED
            AppLogger.log("TVS", ">>> CONNECTED (ENTORQ binary, streaming) <<<  [experimental]")
            binLog("session up: variant=$entorqVariant notify=${TvsBinaryProtocol.CHAR_NOTIFY} write=${TvsBinaryProtocol.CHAR_WRITE} — logging every RX/TX frame for testing")
            currentDeviceAddress?.let { AppSettings(this@DashBleService).markPairedBefore(it) }
            updateForegroundNotification("Connected (experimental)")
            startRssiPolling()
            entorqCyclicJob?.cancel()
            entorqCyclicJob = lifecycleScope.launch {
                while (isActive) {
                    delay(TvsBinaryProtocol.CYCLIC_MS)
                    if (dashBusy()) continue
                    val f = TvsBinaryProtocol.mobileDataFrame(entorqCallStatus)
                    binLog("TX keepalive(5B4A) call=${entorqCallStatus} ${TvsBinaryProtocol.hex(f)}")
                    entorqWrite(f, coalesceKey = java.util.UUID.nameUUIDFromBytes("entorq-4a".toByteArray()), keepAlive = true)
                }
            }
        }
    }

    private fun stopEntorqSession() {
        entorqVariant = null
        entorqCallStatus = TvsBinaryProtocol.CALL_IDLE
        entorqCyclicJob?.cancel(); entorqCyclicJob = null
    }

    /** Write a frame to the ENTORQ cluster (write-WITH-response, as the official app does). */
    private fun entorqWrite(frame: ByteArray, coalesceKey: java.util.UUID? = null, keepAlive: Boolean = false) {
        if (!keepAlive) lastContentWriteMs = System.currentTimeMillis()
        writeCharacteristic(TvsBinaryProtocol.CHAR_WRITE, frame, coalesceKey = coalesceKey, noResponse = false, quiet = coalesceKey != null)
    }

    private fun handleEntorqNotify(value: ByteArray) {
        val variant = entorqVariant ?: return
        val now = System.currentTimeMillis()
        val before = _tvsTelemetry.value
        val t = TvsBinaryProtocol.decode(value, variant, before, now)
        val id = if (value.size > 1) "%02X".format(value[1].toInt() and 0xFF) else "??"
        val changed = t != before
        binLog("RX id=0x$id len=${value.size} ${TvsBinaryProtocol.hex(value)}" +
            if (changed) "  -> spd=${t.speedKmh} rpm=${t.rpm} gear=${t.gear} odo=${t.odometerKm} fuel/soc=${t.fuelRaw}" else "  (no field change)")
        _tvsTelemetry.value = t
        t.speedKmh?.let { com.tvsdash.app.location.RouteRecorder.bikeSpeedKmh = it }
        t.rpm?.let { com.tvsdash.app.location.RouteRecorder.bikeRpm = it }
        t.gear?.let { com.tvsdash.app.location.RouteRecorder.bikeGear = it }
        com.tvsdash.app.analytics.LiveRideStats.onTelemetry(t.speedKmh, t.rpm, t.odometerKm, now)
        t.rpm?.let { com.tvsdash.app.audio.TurnBeeper.engineOn = it > 300 }
    }

    private fun handleTvsNotify(value: ByteArray) {
        val now = System.currentTimeMillis()
        val (t, btn) = TvsProtocol.decode(value, _tvsTelemetry.value, now)
        _tvsTelemetry.value = t
        t.speedKmh?.let { com.tvsdash.app.location.RouteRecorder.bikeSpeedKmh = it }
        t.rpm?.let { com.tvsdash.app.location.RouteRecorder.bikeRpm = it }
        t.gear?.let { com.tvsdash.app.location.RouteRecorder.bikeGear = it }
        com.tvsdash.app.analytics.LiveRideStats.onTelemetry(
            t.speedKmh, t.rpm, t.odometerKm, now,
            mileageKmL = t.mileageKmL, dteKm = t.dteKm, fuelBars = t.fuelRaw,
        )
        // Bike RPM is the truth for "engine running" (beats the phone's vibration guess).
        t.rpm?.let { com.tvsdash.app.audio.TurnBeeper.engineOn = it > 300 }
        if (btn != null) onSmartButtonFrame(btn, value)
    }

    /**
     * Smart button ('Y' frames). The cluster only reports the button while the
     * call screen is up - which is why it stopped working once that screen
     * blanked; the call latch now keeps it up for the whole call.
     *
     * The official app's whole handling is: 'Y' with value 01 = hang up /
     * reject; any other value is ignored. We keep that, plus answer:
     *  - ringing: short press = answer, long press = reject. A held button
     *    repeats '59 01' every ~0.5-0.65 s (captured 26 Nov: 53.85, 54.48,
     *    54.98, 55.60 s), so frames < 800 ms apart are one press, and a press
     *    whose frames span >= 900 ms (3+ repeats) is a long press;
     *  - in a call: long press = hang up; a short tap is ignored, so a bump
     *    on the switchgear doesn't end the call;
     *  - after acting, presses are ignored for 1.5 s so trailing frames from
     *    the same press can't answer-then-hang-up.
     */
    private fun onSmartButtonFrame(e: TvsProtocol.ButtonEvent, raw: ByteArray) {
        AppLogger.log("TVS", "smart button frame ${TvsProtocol.hex(raw)} (value=${e.value})")
        _smartButton.tryEmit(TvsProtocol.hex(raw))
        if (e.value != 0x01) return          // official app: only 01 is a press
        if (e.atMs < btnIgnoreUntilMs) return
        if (e.atMs - btnBurstLastMs > BTN_GAP_MS) btnBurstStartMs = e.atMs
        btnBurstLastMs = e.atMs
        btnDecideJob?.cancel()
        btnDecideJob = lifecycleScope.launch {
            delay(BTN_GAP_MS)            // wait out the repeat interval: still held?
            val span = btnBurstLastMs - btnBurstStartMs
            val long = span >= BTN_LONG_MS
            AppLogger.log("TVS", "smart button ${if (long) "LONG" else "SHORT"} press (span=${span}ms)")
            btnIgnoreUntilMs = System.currentTimeMillis() + 1_500
            handleCallButton(long)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleCallButton(long: Boolean) {
        val tm = getSystemService(android.telecom.TelecomManager::class.java) ?: return
        val telephony = getSystemService(android.telephony.TelephonyManager::class.java)
        @Suppress("DEPRECATION")
        val state = runCatching { telephony?.callState }.getOrNull()
        try {
            when (state) {
                android.telephony.TelephonyManager.CALL_STATE_RINGING ->
                    if (!long) {
                        AppLogger.log("Call", "Smart button SHORT while ringing -> answer")
                        tm.acceptRingingCall()
                    } else {
                        AppLogger.log("Call", "Smart button LONG while ringing -> reject")
                        @Suppress("DEPRECATION")
                        val ended = if (Build.VERSION.SDK_INT >= 28) tm.endCall() else false
                        if (!ended) { AppLogger.log("Call", "!! endCall refused - silencing the ringer instead"); tm.silenceRinger() }
                    }
                android.telephony.TelephonyManager.CALL_STATE_OFFHOOK -> if (!long) {
                    AppLogger.log("Call", "Smart button SHORT in a call - ignored (hold to hang up)")
                } else {
                    AppLogger.log("Call", "Smart button LONG in a call -> hang up")
                    @Suppress("DEPRECATION")
                    val ended = if (Build.VERSION.SDK_INT >= 28) tm.endCall() else false
                    if (!ended) AppLogger.log("Call", "!! endCall refused by the phone")
                }
                else -> AppLogger.log("Call", "Smart button ${if (long) "LONG" else "SHORT"} with no call (state=$state) - " +
                    if (System.currentTimeMillis() < callTestUntilMs) "CALLTEST: would ${if (long) "reject" else "answer"}" else "ignored")
            }
        } catch (e: SecurityException) {
            AppLogger.log("Call", "!! call control needs the Phone/Answer-calls permission: ${e.message}")
        }
    }

    fun sendCaller(name: String) {
        if (!dashReady()) return
        val text = asciiClean(name).ifBlank { "Incoming call" }
        callerSetMs = System.currentTimeMillis()
        if (text != callerText || tvsCallJob?.isActive != true) AppLogger.log("TVS", "caller -> dash: \"$text\"")
        callerText = text
        if (tvsCallJob?.isActive == true) return
        // The cluster drops the call screen unless it keeps hearing the caller
        // frame: the official app re-sends it every 400 ms until the call ends.
        tvsCallJob = lifecycleScope.launch {
            var sawCall = false
            var frames = 0
            if (entorqActive()) entorqCallStatus = TvsBinaryProtocol.CALL_RINGING
            while (isActive && dashReady()) {
                val now = System.currentTimeMillis()
                val live = callActive() || now < callTestUntilMs
                if (live) sawCall = true
                // Stop once the call is over (or if the notification never became a call).
                if (!live && (sawCall || now - callerSetMs > 5_000)) break
                if (entorqActive()) {
                    val cf = TvsBinaryProtocol.callerFrame(callerText)
                    binLog("TX caller(5B43) \"$callerText\" ${TvsBinaryProtocol.hex(cf)}")
                    entorqWrite(cf, coalesceKey = tvsCallKey)
                } else {
                    tvsWrite(TvsProtocol.callerFrame(callerText), coalesceKey = tvsCallKey)
                }
                frames++
                delay(400)
            }
            AppLogger.log("TVS", "call screen released after $frames frames")
            if (dashReady()) {
                // As the official app does when a call ends: clear the caller screen.
                if (entorqActive()) {
                    entorqCallStatus = TvsBinaryProtocol.CALL_ENDED
                    val cf = TvsBinaryProtocol.mobileDataFrame(TvsBinaryProtocol.CALL_ENDED)
                    binLog("TX call-ended(5B4A) ${TvsBinaryProtocol.hex(cf)}")
                    entorqWrite(cf, coalesceKey = tvsCallKey)
                    entorqCallStatus = TvsBinaryProtocol.CALL_IDLE
                } else {
                    tvsWrite(TvsProtocol.CLEAR_CALLER, coalesceKey = tvsCallKey)
                }
                if (navActive()) touchNav()
            }
        }
    }

    fun tvsTestNav(picto: Int, meters: Int, text: String) {
        if (!dashReady()) return
        navPicto = picto; navMeters = meters; navLine1 = text; navLine2 = ""
        touchNav()
    }

    /** Guidance changed: (re)start the latch loop that re-sends the N frame every 0.8 s. */
    private fun touchNav() {
        navLastUpdateMs = System.currentTimeMillis()
        guidanceClearJob?.cancel()
        if (tvsNavJob?.isActive == true) return
        navScroll = 0
        tvsNavJob = lifecycleScope.launch {
            // One Maps update writes distance, road and icon back to back; let
            // them all land before the first frame so it isn't a half-built one.
            delay(200)
            while (isActive && dashReady()) {
                val p = navPicto
                // One display area: a message page or the call screen owns it
                // for now - don't stamp the nav frame over it.
                if (p != null && (System.currentTimeMillis() < bannerUntilMs || callActive() || tvsCallJob?.isActive == true)) {
                    delay(300)
                    continue
                }
                // Binary ("ENTORQ") cluster: two-frame nav (5A 4E control + 5B 4F text).
                // Picto ids are best-effort and logged so a real-bike tester can map them.
                if (p != null && entorqActive()) {
                    val road = TvsProtocol.roadOnly(navLine1).ifBlank { navLine1 }.ifBlank { navLine2 }
                    val picto = TvsBinaryProtocol.clusterPicto(p)
                    val total = if (navRemainingM == Int.MAX_VALUE) 0 else navRemainingM
                    val ctrl = TvsBinaryProtocol.navControlFrame(navMeters, 0, total, picto, road.length, active = true)
                    val txt = TvsBinaryProtocol.navTextFrame(road)
                    val sig = "$picto/$navMeters/$road"
                    if (sig != lastNavSig) {
                        lastNavSig = sig
                        binLog("TX nav ctrl(5A4E) picto=$picto(n112=$p) ${navMeters}m total=${total}m ${TvsBinaryProtocol.hex(ctrl)}")
                        binLog("TX nav text(5B4F) \"$road\" ${TvsBinaryProtocol.hex(txt)}")
                    }
                    entorqWrite(ctrl, coalesceKey = tvsNavKey)
                    delay(80)
                    entorqWrite(txt, coalesceKey = tvsNavOKey)
                    delay(TvsProtocol.NAV_RESEND_MS)
                    continue
                }
                if (p != null) {
                    var l1 = navLine1
                    val scroll = l1.length > TvsProtocol.NAV_TEXT_MAX && AppSettings(this@DashBleService).marqueeEnabled
                    if (scroll) {
                        val loop = l1 + MARQUEE_GAP
                        l1 = (loop + loop).substring(navScroll % loop.length, navScroll % loop.length + TvsProtocol.NAV_TEXT_MAX)
                        navScroll++
                    }
                    var l2 = navLine2
                    var pic = p
                    // Over 1 km the official app always sends straight + "Continue"
                    // (km unit) - the cluster blanked the next turn when we sent a
                    // turn arrow with the km unit. Road name rides on line 2.
                    if (navMeters > 1000 && p != TvsProtocol.P_DESTINATION && p != TvsProtocol.P_REROUTE) {
                        l2 = TvsProtocol.roadOnly(navLine1).takeIf { it.isNotBlank() && !it.equals(navLine1, true) } ?: "Straight"
                        l1 = "Continue"; pic = TvsProtocol.P_STRAIGHT
                    }
                    val frame = TvsProtocol.navFrame(pic, navMeters, l1, if (l2.isBlank()) 1 else 2)
                    val sig = "$pic/$navMeters/$l1/$l2"
                    if (sig != lastNavSig && !scroll) { lastNavSig = sig; AppLogger.log("TVS", "NAV -> ${TvsProtocol.hex(frame)}  (picto=$pic ${navMeters}m \"$l1\" / \"$l2\")") }
                    tvsWrite(frame, coalesceKey = tvsNavKey)
                    if (l2.isNotBlank()) { delay(100); tvsWrite(TvsProtocol.navLine2(TvsProtocol.roadOnly(l2)), coalesceKey = tvsNavOKey) }
                    delay(if (scroll) 400 else TvsProtocol.NAV_RESEND_MS)
                } else delay(TvsProtocol.NAV_RESEND_MS)
            }
        }
    }

    /**
     * Route a KTM center-slot write onto the TVS nav frame fields. Navigation
     * must never depend on the icon classifier alone: if no recognised icon
     * arrived recently, the maneuver is read from the instruction text
     * ("Turn left onto…", "Slight right", "2nd exit"), and failing that the
     * frame still goes out as straight-ahead with the distance + road.
     */
    private fun tvsSetSlot(uuid: java.util.UUID, raw: String) {
        val text = asciiClean(raw)
        val now = System.currentTimeMillis()
        when (uuid) {
            DashProtocol.TURN_DISTANCE -> TvsProtocol.parseMeters(text)?.let { navMeters = it }
            DashProtocol.TURN_ROAD -> {
                navLine1 = TvsProtocol.roadOnly(text)
                val fromText = TvsProtocol.pictoFromText(text)
                // "Arrive at …" / "destination" always wins: the icon classifier
                // rarely recognises Maps' chequered flag.
                if (fromText == TvsProtocol.P_DESTINATION) { navPicto = fromText; markArrivalApproach() }
                else if (now - lastIconMs > 3_000) fromText?.let { navPicto = it }
            }
            DashProtocol.TURN_INFO -> navLine2 = text
            DashProtocol.REMAINING_DISTANCE -> { TvsProtocol.parseMeters(text)?.let { navRemainingM = it }; return }
            else -> return
        }
        if (navPicto == null && text.isNotBlank() && (uuid == DashProtocol.TURN_DISTANCE || uuid == DashProtocol.TURN_ROAD)) {
            navPicto = TvsProtocol.P_STRAIGHT
            AppLogger.log("Dash", "TVS nav: no icon yet - starting with straight + text")
        }
        // Inside the quiet zone the turn owns the dash: cut any message short.
        if (navMeters < NAV_QUIET_METERS && marqueeJob?.isActive == true) {
            marqueeJob?.cancel(); clearJob?.cancel(); bannerUntilMs = 0L
        }
        if (navPicto != null) touchNav()
        // Turn passed and the next one is far: play the track we held back.
        val held = pendingMusic
        if (held != null && navMeters >= NAV_QUIET_METERS && marqueeJob?.isActive != true && !callActive()) {
            pendingMusic = null
            lifecycleScope.launch { delay(1_500); if (navMeters >= NAV_QUIET_METERS) tvsMessage(held, MSG_MUSIC) }
        }
    }

    /** Route distance left (Maps sub-text), used to recognise arrival when the route ends. */
    @Volatile private var navRemainingM: Int = Int.MAX_VALUE
    @Volatile private var arrivalSeenMs = 0L
    private fun markArrivalApproach() { arrivalSeenMs = System.currentTimeMillis() }

    /** Hold "You Arrived" (picto 8, like the official app) on the dash for a few seconds. */
    private fun showArrived() {
        AppLogger.log("Dash", "TVS: destination reached")
        navPicto = TvsProtocol.P_DESTINATION; navMeters = 0; navLine1 = "You Arrived"; navLine2 = ""
        touchNav()
        guidanceClearJob?.cancel()
        guidanceClearJob = lifecycleScope.launch { delay(ARRIVED_HOLD_MS); stopNavLatch() }
    }

    private fun stopNavLatch() {
        tvsNavJob?.cancel(); tvsNavJob = null
        // Binary cluster: tell the dash navigation has stopped (onOff = 0x00).
        if (entorqActive() && lastNavSig.isNotEmpty()) {
            val off = TvsBinaryProtocol.navControlFrame(0, 0, 0, 0, 0, active = false)
            binLog("TX nav off(5A4E) ${TvsBinaryProtocol.hex(off)}")
            entorqWrite(off, coalesceKey = tvsNavKey)
        }
        navPicto = null; navLine1 = ""; navLine2 = ""; navMeters = 0; navRemainingM = Int.MAX_VALUE; arrivalSeenMs = 0L
        lastNavSig = ""
    }

    /** A track change that arrived inside the 400 m quiet zone, shown once it's clear. */
    @Volatile private var pendingMusic: String? = null

    private var lastNavSig = ""

    /**
     * Debug hook so the dash can be tested live over Wi-Fi ADB without a route:
     *   adb shell am broadcast -p com.tvsdash.app -a com.tvsdash.app.NAVTEST --ei picto 0 --ei dist 500 --es t "MG ROAD"
     *   adb shell am broadcast -p com.tvsdash.app -a com.tvsdash.app.TEXTTEST --es t "Hello from Navigator"
     *   adb shell am broadcast -p com.tvsdash.app -a com.tvsdash.app.NAVSTOP
     *   adb shell am broadcast -p com.tvsdash.app -a com.tvsdash.app.CALLTEST --es t "Test caller" --ei secs 20
     */
    private fun registerTvsDebugReceiver() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                when (i?.action) {
                    "com.tvsdash.app.NAVTEST" -> {
                        val picto = i.getIntExtra("picto", 0); val dist = i.getIntExtra("dist", 500)
                        val t = i.getStringExtra("t") ?: "TEST"
                        AppLogger.log("TVS", "NAVTEST picto=$picto dist=$dist t=$t (ready=$tvsReady)")
                        tvsTestNav(picto, dist, t)
                    }
                    "com.tvsdash.app.TEXTTEST" -> tvsMessage(i.getStringExtra("t") ?: "Hello", MSG_MESSAGE)
                    "com.tvsdash.app.TELETEST" -> {
                        // Inject sample telemetry so the live dash can be shown/filmed
                        // without a bike on the other end (debug builds only).
                        val now = System.currentTimeMillis()
                        _tvsTelemetry.value = TvsProtocol.Telemetry(
                            speedKmh = i.getIntExtra("speed", 68),
                            rpm = i.getIntExtra("rpm", 6200),
                            gear = i.getIntExtra("gear", 4),
                            odometerKm = i.getIntExtra("odo", 12348),
                            fuelRaw = i.getIntExtra("fuel", 6),
                            mileageKmLx10 = i.getIntExtra("mileage", 420),   // 42.0 km/L
                            dteKm = i.getIntExtra("dte", 180),
                            lastRxMs = now,
                        )
                        com.tvsdash.app.analytics.LiveRideStats.onTelemetry(
                            i.getIntExtra("speed", 68), i.getIntExtra("rpm", 6200), i.getIntExtra("odo", 12348), now,
                            mileageKmL = i.getIntExtra("mileage", 420) / 10.0, dteKm = i.getIntExtra("dte", 180),
                            fuelBars = i.getIntExtra("fuel", 6))
                        if (i.getBooleanExtra("online", true)) _connectionState.value = ConnectionState.AUTHENTICATED
                        AppLogger.log("TVS", "TELETEST injected speed=${_tvsTelemetry.value.speedKmh} rpm=${_tvsTelemetry.value.rpm}")
                    }
                    "com.tvsdash.app.NAVSTOP" -> clearGuidance()
                    "com.tvsdash.app.CALLTEST" -> {
                        callTestUntilMs = System.currentTimeMillis() + i.getIntExtra("secs", 20) * 1000L
                        sendCaller(i.getStringExtra("t") ?: "Test caller")
                    }
                }
            }
        }
        val f = android.content.IntentFilter().apply {
            addAction("com.tvsdash.app.NAVTEST"); addAction("com.tvsdash.app.TEXTTEST"); addAction("com.tvsdash.app.NAVSTOP")
            addAction("com.tvsdash.app.CALLTEST"); addAction("com.tvsdash.app.TELETEST")
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(r, f)
    }

    /** Last time the classifier gave us a usable icon (text fallback waits for it to go stale). */
    @Volatile private var lastIconMs = 0L
    /** While now < this, a message page owns the dash and the nav latch holds off. */
    @Volatile private var bannerUntilMs = 0L

    private fun navActive(): Boolean =
        navPicto != null && System.currentTimeMillis() - navLastUpdateMs < 180_000

    @Suppress("DEPRECATION")
    private fun callActive(): Boolean = runCatching {
        getSystemService(android.telephony.TelephonyManager::class.java)?.callState !=
            android.telephony.TelephonyManager.CALL_STATE_IDLE
    }.getOrDefault(false)

    /**
     * The single gate for text on the TVS dash (it has ONE display area, unlike
     * the KTM's separate banner + center view). Navigation comes first:
     *  - while navigating, only messages (WhatsApp/SMS) may interrupt, never
     *    music/weather/status - and only while the next turn is >= 400 m away;
     *  - under 400 m nothing but the call screen reaches the dash;
     *  - text is shown as a few word-wrapped pages (not a per-char marquee),
     *    then the nav frame is restored immediately.
     */
    private fun tvsMessage(raw: String, kind: Int) {
        val text = asciiClean(raw)
        if (text.isBlank()) return
        // The call screen is what lets the smart button answer/hang up - never cover it.
        if (callActive()) {
            if (kind == MSG_MUSIC) pendingMusic = text
            AppLogger.log("Dash", "TVS: held (call on the dash): \"$text\"")
            return
        }
        val nav = navActive()
        // Rider's rule: under 400 m to the turn, nothing but a call. Above it,
        // messages and music may take the dash briefly; status/weather wait
        // for the route to end. A held track is replayed once the turn is past.
        if (nav && (kind == MSG_STATUS || navMeters < NAV_QUIET_METERS)) {
            if (kind == MSG_MUSIC) pendingMusic = text
            AppLogger.log("Dash", "TVS: held (navigation focus, ${navMeters} m): \"$text\"")
            return
        }
        if (kind == MSG_MUSIC) pendingMusic = null
        clearJob?.cancel(); marqueeJob?.cancel()
        bannerOwnedByMessage = true
        val pages = TvsProtocol.pages(text, bannerChars(), if (nav) 4 else 5)
        AppLogger.log("Dash", "TVS message ${pages.size} page(s): \"$text\"")
        // Music flips faster than messages: a song title is glanced, not read.
        val pageMs = if (kind == MSG_MUSIC) TVS_MUSIC_PAGE_MS else TVS_PAGE_MS
        marqueeJob = lifecycleScope.launch {
            var rounds = 0
            // Music with no route: keep cycling the track title while it plays.
            // A one-shot write lasted only until the dash fell back to its home
            // screen, so "now playing" vanished a couple of seconds after showing.
            do {
                for (pg in pages) {
                    bannerUntilMs = System.currentTimeMillis() + pageMs + 400
                    writeNotificationFrame(pg, DashProtocol.NotificationIcon.INFORMATION, DashProtocol.Visibility.FULL)
                    delay(pageMs)
                    if (navActive() && navMeters < NAV_QUIET_METERS) break
                }
                rounds++
            } while (kind == MSG_MUSIC && musicHold())
            if (kind == MSG_MUSIC && rounds > 1) AppLogger.log("Dash", "TVS: now-playing released after $rounds rounds")
            bannerUntilMs = 0L
            clearNotificationDisplay()
            // A message interrupted the music: put the track back once it's read.
            if (kind != MSG_MUSIC) lastTrackText?.let { t -> if (musicHold()) tvsMessage(t, MSG_MUSIC) }
        }
    }

    /** Current track, for re-showing after a message. */
    @Volatile private var lastTrackText: String? = null

    /** Keep the now-playing title on the dash: playing, no route, no call. */
    private fun musicHold(): Boolean = tvsReady && !navActive() && !callActive() && tvsCallJob?.isActive != true &&
        com.tvsdash.app.audio.NowPlayingRepository.state.value?.isPlaying == true

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundWithTypes("Connecting...")
        runningInstance = this
        startReconnectWatchdog()
        registerAdapterStateReceiver()
        speedMonitor = com.tvsdash.app.location.SpeedMonitor(this).also { it.start() }
        routeRecorder = com.tvsdash.app.location.RouteRecorder(this).also { it.start() }
        vibrationMonitor = com.tvsdash.app.sensors.VibrationMonitor(this).also { it.start() }
        // Show the current track on the dash banner (scroll once) whenever it
        // changes and we're connected. Uses the media-session metadata directly.
        // Idle info rotation (clock/music/weather on the dash while not
        // navigating). Created BEFORE the track monitor: start() below emits the
        // current track synchronously and the idle music card must not miss it.
        idleDashboard = com.tvsdash.app.dash.IdleDashboard(this, lifecycleScope).also { it.start() }
        mediaTrackMonitor = com.tvsdash.app.audio.MediaTrackMonitor(this) { track ->
            com.tvsdash.app.notifications.NotificationRepository.updateTrack(track)
            if (_connectionState.value == ConnectionState.AUTHENTICATED) sendTrackBanner(track)
        }.also { it.start() }
        // Keep the live movement signals flowing to their consumers continuously,
        // not just when a guidance update happens to arrive: the beeper's
        // stationary duck and the GPX engine trace both read these.
        lifecycleScope.launch {
            com.tvsdash.app.location.SpeedMonitor.speedKmh.collect { kmh ->
                vibrationMonitor?.currentSpeedKmh = kmh
                com.tvsdash.app.audio.TurnBeeper.gpsSpeedKmh = kmh
            }
        }
        lifecycleScope.launch {
            com.tvsdash.app.sensors.VibrationMonitor.engineOn.collect { on ->
                com.tvsdash.app.audio.TurnBeeper.engineOn = on
                routeRecorder?.onEngineState(on)
            }
        }
        // Route recording is gated on the bike actually being connected (not
        // just "phone is charging") - re-check the moment that changes so a
        // ride starts right at authentication and stops right at disconnect.
        lifecycleScope.launch {
            connectionState.collect { routeRecorder?.reevaluate() }
        }
        startNoVehicleWatchdog()
        if (com.tvsdash.app.BuildConfig.DEBUG) registerTvsDebugReceiver()
    }

    private var adapterStateReceiver: android.content.BroadcastReceiver? = null
    private var speedMonitor: com.tvsdash.app.location.SpeedMonitor? = null
    private var routeRecorder: com.tvsdash.app.location.RouteRecorder? = null
    var vibrationMonitor: com.tvsdash.app.sensors.VibrationMonitor? = null
        private set
    private var mediaTrackMonitor: com.tvsdash.app.audio.MediaTrackMonitor? = null
    private var idleDashboard: com.tvsdash.app.dash.IdleDashboard? = null

    /**
     * Explicit FGS types (API 34 enforces them): connectedDevice always;
     * location only when the permission is actually granted AND we're eligible
     * to use it (app visible, or "allow all the time" granted) - defaulting to
     * the manifest types would throw SecurityException on a fresh install where
     * the boot/ACL receiver starts us before the rider grants location.
     * Safe to call again later to UPGRADE the type once permissions arrive.
     */
    private fun startForegroundWithTypes(status: String) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var t = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            val fine = androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val background = androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (fine && (background || AppForegroundState.isForeground)) {
                t = t or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            t
        } else 0
        androidx.core.app.ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildForegroundNotification(status), fgsType
        )
    }

    /**
     * Re-check location-dependent features: called when the app comes to the
     * foreground or a permission was just granted. Location permission is often
     * granted AFTER this long-lived service started (the permission dialog is
     * async), which used to leave the speed monitor dead and the FGS without
     * the location type until the next reboot.
     */
    private fun reevaluateLocationFeatures() {
        runCatching { startForegroundWithTypes(statusText) }
        speedMonitor?.start()
        routeRecorder?.reevaluate()
    }

    private var statusText: String = "Connecting..."

    /**
     * Android does NOT reliably deliver onConnectionStateChange when the LOCAL
     * adapter is switched off (unlike an out-of-range drop) - field log
     * navigator_log_20260709_004422 showed the app stuck on "Connected" forever
     * after the rider toggled Bluetooth off. Observe the adapter state directly:
     * on OFF force-disconnect and show it; on ON resume the scan-to-reconnect
     * path immediately (the manifest AutoConnectReceiver also covers the case
     * where this service isn't running).
     */
    private fun registerAdapterStateReceiver() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                when (i?.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                        AppLogger.log("BLE", "Bluetooth adapter turned OFF - forcing disconnect state")
                        stopBleScan()
                        settleJob?.cancel(); settleJob = null
                        try { gatt?.disconnect(); gatt?.close() } catch (e: Exception) { /* stack is going down anyway */ }
                        gatt = null
                        rssiJob?.cancel(); rssiJob = null
                        handshakeTimeoutJob?.cancel(); handshakeTimeoutJob = null
                        stopTvsSession()
                        clearGattQueue()
                        _signalRssi.value = null
                        _connectionState.value = ConnectionState.DISCONNECTED
                        updateForegroundNotification("Bluetooth is off")
                    }
                    BluetoothAdapter.STATE_ON -> {
                        AppLogger.log("BLE", "Bluetooth adapter turned ON - resuming reconnect scan")
                        updateForegroundNotification("Reconnecting…")
                        val addr = AppSettings(this@DashBleService).bondedDeviceAddress
                        if (addr != null && gatt == null) startBleScan(addr)
                    }
                }
            }
        }
        registerReceiver(r, android.content.IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        adapterStateReceiver = r
    }

    /**
     * Belt-and-suspenders auto-connect. `connectGatt(autoConnect=true)` usually
     * relinks on its own, but it can silently never fire (a known Android BLE
     * quirk), and the initial connect is deferred when Bluetooth is off. This
     * loop re-issues a connect when we're not linked and no GATT client is in
     * flight, and force-recycles a connection that's been stuck "connecting"
     * far too long.
     */
    private fun startReconnectWatchdog() {
        reconnectWatchdogJob?.cancel()
        reconnectWatchdogJob = lifecycleScope.launch {
            while (true) {
                delay(RECONNECT_WATCHDOG_MS)
                try {
                    val address = AppSettings(this@DashBleService).bondedDeviceAddress ?: continue
                    if (_connectionState.value == ConnectionState.AUTHENTICATED) continue
                    val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                    if (adapter == null || !adapter.isEnabled) continue
                    if (gatt == null) {
                        // Not linked and nothing in flight: make sure we're scanning
                        // for the bike so we grab it the moment it advertises. A
                        // pending settle delay or retry cooldown counts as in
                        // flight - restarting the scan would cut the pacing short.
                        if (!scanning && settleJob?.isActive != true && handshakeTimeoutJob?.isActive != true) {
                            AppLogger.log("BLE", "Watchdog: not connected - (re)starting scan")
                            startBleScan(address)
                        }
                    } else if (_connectionState.value == ConnectionState.CONNECTING &&
                        System.currentTimeMillis() - connectingSinceMs > STUCK_CONNECTING_MS
                    ) {
                        if (false) {
                            // A FIRST-pair handshake is genuinely in progress (m1
                            // arrived) - the rider may be confirming the "add
                            // device" prompt on the dash, which takes >45s. The
                            // long first-pair handshake timeout owns that recovery;
                            // recycling here would tear the link mid-confirm. A
                            // KNOWN bike never legitimately waits this long (its
                            // 25s handshake timer fires first), so it falls through.
                            continue
                        }
                        // A direct connect that's been hung too long is dead - recycle
                        // the GATT and fall back to scanning (which reconnects when the
                        // dash is actually reachable, avoiding the status-255 churn).
                        // Clear the op queue and any leftover crypto too: a lost
                        // in-flight op would otherwise leave gattBusy stuck true and
                        // stall every op on the NEXT connection forever.
                        AppLogger.log("BLE", "Watchdog: connect stuck >${STUCK_CONNECTING_MS}ms - recycling + scanning")
                        try { gatt?.disconnect(); gatt?.close() } catch (e: Exception) { /* ignore */ }
                        gatt = null
                        clearGattQueue()
                        handshakeTimeoutJob?.cancel(); handshakeTimeoutJob = null
                        startBleScan(address)
                    }
                } catch (e: Exception) {
                    AppLogger.log("BLE", "!! Watchdog iteration threw: $e")
                }
            }
        }
    }

    /**
     * Actively scan for the bonded bike and connect the instant it advertises.
     * More reliable than connectGatt(autoConnect=true), which was observed to
     * silently never relink on real phones. Matches the target by MAC (the same
     * device the phone is already bonded/paired with for media), so it also
     * covers "the bike is already saved on my phone". Low-power scan; stops as
     * soon as the device is found or we authenticate.
     */
    @SuppressLint("MissingPermission")
    private fun startBleScan(address: String) {
        if (scanning) return
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            AppLogger.log("BLE", "Scan: adapter/scanner unavailable, deferring")
            return
        }
        val target = address.uppercase()
        val cb = object : android.bluetooth.le.ScanCallback() {
            override fun onScanResult(callbackType: Int, result: android.bluetooth.le.ScanResult) {
                val dev = result.device ?: return
                if (dev.address?.uppercase() != target) return
                // The 10 s grace is for the KTM dash's slow pairing manager; the
                // TVS cluster streams as soon as it advertises, so reconnect fast.
                val settle = if (AppSettings(this@DashBleService).bondedDeviceName?.startsWith("TVS", true) == true) 1_000L else CONNECT_SETTLE_MS
                AppLogger.log("BLE", "Scan: found bike ${dev.address} (rssi=${result.rssi}) - connecting in ${settle}ms")
                stopBleScan()
                if (gatt != null || settleJob?.isActive == true) return
                settleJob = lifecycleScope.launch {
                    delay(settle)
                    if (gatt == null) connect(target, autoConnect = false)
                }
            }
            override fun onScanFailed(errorCode: Int) {
                AppLogger.log("BLE", "!! Scan failed: $errorCode")
                scanning = false
            }
        }
        val filters = listOf(
            android.bluetooth.le.ScanFilter.Builder().setDeviceAddress(address).build()
        )
        val settings = android.bluetooth.le.ScanSettings.Builder()
            .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(filters, settings, cb)
            scanCallback = cb
            scanTargetAddress = target
            scanning = true
            _connectionState.value = ConnectionState.CONNECTING
            AppLogger.log("BLE", "Scanning for bike $address to reconnect")
        } catch (e: Exception) {
            AppLogger.log("BLE", "!! startScan threw: $e")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        if (!scanning) return
        scanning = false
        scanTargetAddress = null
        try {
            val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            scanCallback?.let { adapter?.bluetoothLeScanner?.stopScan(it) }
        } catch (e: Exception) { /* ignore */ }
        scanCallback = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_EXIT) {
            AppLogger.log("BLE", "Exit requested from the notification - shutting down")
            AppSettings(this).userQuit = true
            // Ask the (possibly backgrounded) activity to remove its task, drop
            // every notification we own, and stop - onDestroy tears the rest down.
            sendBroadcast(Intent(ACTION_FINISH_ACTIVITY).setPackage(packageName))
            runCatching { getSystemService(NotificationManager::class.java).cancelAll() }
            androidx.core.app.ServiceCompat.stopForeground(this, androidx.core.app.ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val address = intent?.getStringExtra(EXTRA_DEVICE_ADDRESS) ?: AppSettings(this).bondedDeviceAddress
        if (address != null) {
            connect(address)
        }
        return START_STICKY
    }

    /**
     * @param autoConnect false for the initial (fast, foreground) attempt;
     * true for reconnects, so Android holds a background connection request and
     * links up on its own the moment the bike is back in range - far more
     * reliable and battery-friendly than us polling connectGatt() on a timer.
     */
    private fun connect(address: String, autoConnect: Boolean = false) {
        if (gatt != null) return
        // Already scanning for this same bike (e.g. the in-service adapter-ON
        // handler races AutoConnectReceiver's onStartCommand): let the scan win.
        // A blind direct connect while the bike is off just churns status-255
        // failures - the scan-first design exists precisely to avoid that.
        if (scanning && address.equals(scanTargetAddress, ignoreCase = true)) {
            AppLogger.log("BLE", "connect($address) skipped - scan already hunting for it")
            return
        }
        if (scanning) stopBleScan()
        AppLogger.log("BLE", "Connecting to $address (autoConnect=$autoConnect)")
        currentDeviceAddress = address
        _connectionState.value = ConnectionState.CONNECTING
        connectingSinceMs = System.currentTimeMillis()
        pendingAutoConnect = autoConnect
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            ?: BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) {
            // Bluetooth is off; stay CONNECTING and let the AutoConnectReceiver's
            // adapter-on broadcast (or the next onStartCommand) retry.
            AppLogger.log("BLE", "Bluetooth adapter unavailable/off, deferring connect")
            return
        }
        val device = adapter.getRemoteDevice(address)
        _deviceName.value = AppSettings(this).bondedDeviceName ?: device.name
        gatt = device.connectGatt(this, autoConnect, callback, BluetoothDevice.TRANSPORT_LE)
    }

    override fun onDestroy() {
        AppLogger.log("BLE", "Service destroyed")
        adapterStateReceiver?.let { runCatching { unregisterReceiver(it) } }
        adapterStateReceiver = null
        speedMonitor?.stop(); speedMonitor = null
        routeRecorder?.stop(); routeRecorder = null
        vibrationMonitor?.destroy(); vibrationMonitor = null
        mediaTrackMonitor?.stop(); mediaTrackMonitor = null
        stopBleScan()
        settleJob?.cancel(); settleJob = null
        reconnectWatchdogJob?.cancel(); reconnectWatchdogJob = null
        stopTvsSession()
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        _connectionState.value = ConnectionState.DISCONNECTED
        if (runningInstance === this) runningInstance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    // --- Foreground notification plumbing ---

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID, "Bike connection", NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
        ensureAlertChannel(this)
    }

    private fun buildForegroundNotification(status: String): Notification {
        val pendingIntent = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        // A real way out from the notification: stops this service (removing
        // the ongoing notification) and closes the app task - the R20 field
        // request was an exit that actually exits, not just opens the app.
        val exitIntent = PendingIntent.getService(
            this, 1,
            Intent(this, DashBleService::class.java).setAction(ACTION_EXIT),
            PendingIntent.FLAG_IMMUTABLE
        )
        val bike = _deviceName.value ?: AppSettings(this).bondedDeviceName ?: "your bike"
        val (title, text) = when {
            status == "Connected" -> "Connected to $bike" to "Directions and alerts are going to your dash"
            status == "Bluetooth is off" -> "Bluetooth is off" to "Turn Bluetooth on to connect to $bike"
            status.startsWith("Connecting") || status.startsWith("Reconnecting") ->
                "Looking for $bike" to (searchHint ?: "Switch the ignition on to connect. Tap Stop to quit.")
            else -> "Navigator" to status
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .addAction(0, "Stop", exitIntent)
            .build()
    }

    /**
     * Second line of the "Looking for your bike" notification: why we're still
     * searching, or how long until we give up. Set by the no-vehicle watchdog.
     */
    private var searchHint: String? = null

    private fun setSearchHint(hint: String) {
        if (hint == searchHint) return
        searchHint = hint
        if (_connectionState.value != ConnectionState.AUTHENTICATED &&
            (statusText.startsWith("Connecting") || statusText.startsWith("Reconnecting"))
        ) {
            runCatching { updateForegroundNotification(statusText) }
        }
    }

    private fun updateForegroundNotification(status: String) {
        statusText = status
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildForegroundNotification(status))
    }

    // --- Serial GATT operation queue (Android allows only one outstanding op at a time) ---

    private fun enqueueGattOp(coalesceKey: java.util.UUID? = null, op: () -> Unit) {
        synchronized(gattQueueLock) {
            if (coalesceKey != null) {
                if (gattQueue.removeAll { it.coalesceKey == coalesceKey }) statCoalesced++
            }
            gattQueue.addLast(GattOp(coalesceKey, op))
        }
        runNextGattOp()
    }

    private fun runNextGattOp() {
        var seq = 0L
        val next = synchronized(gattQueueLock) {
            if (gattBusy) return
            val op = gattQueue.pollFirst() ?: return
            gattBusy = true
            seq = ++gattOpSeq
            op
        }
        // Stall watchdog: a lost callback used to freeze the queue (and with it
        // every dash update) until the next reconnect.
        gattHandler.postDelayed({
            val stuck = synchronized(gattQueueLock) { gattBusy && gattOpSeq == seq }
            if (stuck) {
                statTimeouts++
                AppLogger.log("BLE", "!! GATT op #$seq got no callback in ${GATT_OP_TIMEOUT_MS} ms - releasing the queue")
                gattOpFinished()
            }
        }, GATT_OP_TIMEOUT_MS)
        next.run()
    }

    private fun queueHasKey(key: java.util.UUID): Boolean =
        synchronized(gattQueueLock) { gattQueue.any { it.coalesceKey == key } }

    private fun gattOpFinished() {
        synchronized(gattQueueLock) { gattBusy = false }
        runNextGattOp()
    }

    private fun clearGattQueue() {
        synchronized(gattQueueLock) {
            gattQueue.clear()
            gattBusy = false
        }
    }

    /**
     * Every override here runs try/catch-wrapped. BLE stack callbacks are a
     * classic place for a rare/edge-case exception (stale GATT reference,
     * unexpected characteristic state after a fast disconnect/reconnect) to
     * otherwise kill the whole app process - we'd rather log it and keep
     * running than crash the foreground service mid-ride.
     */
    private val callback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            try {
                AppLogger.log("BLE", "onConnectionStateChange status=$status newState=$newState")
                // A late callback from a client we already recycled (adapter-off
                // teardown, stuck-connect recycle, handshake recovery) must not
                // clobber the CURRENT connection's state - just release it.
                if (g !== gatt) {
                    AppLogger.log("BLE", "Ignoring state change from a stale GATT client")
                    try { g.close() } catch (e: Exception) { /* already gone */ }
                    return
                }
                if (newState == BluetoothGatt.STATE_CONNECTED) {
                    // Arm the handshake watchdog NOW, not when m1 arrives: a link
                    // where the BCCU never restarts auth (reused ACL) would
                    // otherwise sit silent with no timer guarding it at all.
                    startHandshakeTimeout()
                    g.discoverServices()
                } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                    // An AUTHENTICATED session ending (ignition off, out of
                    // range) closes this boot cycle - the next one deserves a
                    // fresh retry budget, not leftovers from the last stall.
                    if (_connectionState.value == ConnectionState.AUTHENTICATED) handshakeRecoveries = 0
                    stopTvsSession()
                    _connectionState.value = ConnectionState.DISCONNECTED
                    _signalRssi.value = null
                    rssiJob?.cancel(); rssiJob = null
                    handshakeTimeoutJob?.cancel(); handshakeTimeoutJob = null
                    clearGattQueue()
                    // Release the old GATT client fully before requesting a new
                    // one - reusing a disconnected BluetoothGatt is a known source
                    // of silent reconnect failures (status 133).
                    try { g.close() } catch (e: Exception) { /* already gone */ }
                    gatt = null
                    updateForegroundNotification("Reconnecting…")
                    // Reconnect by actively SCANNING for the bike and connecting the
                    // moment it advertises again. Field logs showed connectGatt(
                    // autoConnect=true) silently never relinks on some phones, and a
                    // blind direct connect to the address fails with status 255 while
                    // the bike is off - even though classic/media BT reconnects fine.
                    // Scanning is the reliable signal that the dash is actually back.
                    lifecycleScope.launch {
                        delay(1500)
                        val addr = AppSettings(this@DashBleService).bondedDeviceAddress
                        if (addr != null && gatt == null) startBleScan(addr)
                    }
                }
            } catch (e: Exception) {
                AppLogger.log("BLE", "!! onConnectionStateChange threw: $e")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            try {
                AppLogger.log("BLE", "onServicesDiscovered status=$status, ${g.services.size} services")
                if (g.getService(TvsProtocol.SERVICE) != null) {
                    startTvsSession(g)
                    return
                }
                // Newer unified "ENTORQ" binary cluster (Ntorq/Jupiter/Raider/iQube/
                // TVS X / newer Apache). Different service + binary framing from N112.
                if (g.getService(TvsBinaryProtocol.SERVICE) != null || g.getService(TvsBinaryProtocol.SERVICE_U388) != null) {
                    startEntorqSession(g)
                    return
                }
                // Say *why*, based on the bike the rider picked: the legacy TFT
                // clusters encrypt their link, the 2018 Ntorq is classic-SPP, and
                // the plaintext legacy clusters need a one-time GATT capture.
                val support = AppSettings(this@DashBleService).bikeModel.clusterSupport()
                AppLogger.log("BLE", "!! No known TVS service on this dash. ${AppSettings(this@DashBleService).bikeModel.label}: ${support.level} — ${support.note}")
                val status = when (support.level) {
                    SupportLevel.NEEDS_KEY -> "Cluster encrypts its link — not supported"
                    SupportLevel.NEEDS_CLASSIC_BT -> "Needs classic Bluetooth — not supported"
                    else -> "Unknown cluster — export Logs to add it"
                }
                updateForegroundNotification(status)
            } catch (e: Exception) {
                AppLogger.log("BLE", "!! onServicesDiscovered threw: $e")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            try {
                AppLogger.log("BLE", "onMtuChanged mtu=$mtu status=$status")
            } catch (e: Exception) {
                AppLogger.log("BLE", "!! onMtuChanged threw: $e")
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            try {
                val statusName = if (status == BluetoothGatt.GATT_SUCCESS) "SUCCESS" else "FAILED($status)"
                AppLogger.log("BLE", "onDescriptorWrite ${d.characteristic?.uuid} -> $statusName")
                gattOpFinished()
            } catch (e: Exception) {
                AppLogger.log("BLE", "!! onDescriptorWrite threw: $e")
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            try {
                val statusName = if (status == BluetoothGatt.GATT_SUCCESS) "SUCCESS" else "FAILED($status)"
                if (c.uuid != TvsProtocol.CHAR_WRITE || status != BluetoothGatt.GATT_SUCCESS)
                    AppLogger.log("BLE", "onCharacteristicWrite ${c.uuid} -> $statusName")
                // Pace writes to the TVS cluster like the official app (it waits
                // 100 ms after every frame): back-to-back write-without-response
                // frames can be dropped by the cluster's radio.
                if (c.uuid == TvsProtocol.CHAR_WRITE || c.uuid == TvsBinaryProtocol.CHAR_WRITE)
                    gattHandler.postDelayed({ gattOpFinished() }, TVS_WRITE_GAP_MS)
                else gattOpFinished()
            } catch (e: Exception) {
                AppLogger.log("BLE", "!! onCharacteristicWrite threw: $e")
            }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            try {
                handleIncoming(c.uuid, c.value ?: ByteArray(0))
            } catch (e: Exception) {
                AppLogger.log("BLE", "!! onCharacteristicChanged (legacy) threw: $e")
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            try {
                handleIncoming(c.uuid, value)
            } catch (e: Exception) {
                AppLogger.log("BLE", "!! onCharacteristicChanged threw: $e")
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) _signalRssi.value = rssi
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            try {
                // TVS: reads aren't used (telemetry arrives via notify).
            } catch (e: Exception) {
                AppLogger.log("Probe", "!! onCharacteristicRead threw: $e")
            } finally {
                gattOpFinished()
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            try {
                // TVS: reads aren't used (telemetry arrives via notify).
            } catch (e: Exception) {
                AppLogger.log("Probe", "!! onCharacteristicRead threw: $e")
            } finally {
                gattOpFinished()
            }
        }
    }

    /** Poll RSSI every 3s while the session is up so the Grid banner can show live signal strength. */
    private fun startRssiPolling() {
        rssiJob?.cancel()
        rssiJob = lifecycleScope.launch {
            while (true) {
                gatt?.readRemoteRssi()
                delay(3000)
            }
        }
    }

    private fun handleIncoming(uuid: java.util.UUID, value: ByteArray) {
        if (uuid == TvsBinaryProtocol.CHAR_NOTIFY) { handleEntorqNotify(value); return }
        if (uuid == TvsProtocol.CHAR_NOTIFY) handleTvsNotify(value)
    }

    private fun readLabel(c: BluetoothGattCharacteristic, status: Int): String {
        val ok = if (status == BluetoothGatt.GATT_SUCCESS) "" else " (status=$status)"
        return "READ ${c.service?.uuid}/${c.uuid}$ok"
    }

    /**
     * If a just-read characteristic belongs to the standard Device Information
     * service (model number / firmware / hardware / manufacturer), fold its
     * UTF-8 string into the live [vehicleProfile] so the detected model refines
     * from "BCCU dash" to the real model string as the reads complete.
     */
    private fun printableAscii(data: ByteArray): String =
        data.map { b -> val c = b.toInt() and 0xFF; if (c in 32..126) c.toChar() else '.' }.joinToString("")

    /**
     * Log a probed characteristic value as hex plus its printable-ASCII
     * rendering, followed by session-crypto decrypt attempts. AES-CBC/NoPadding
     * "succeeds" on any block-aligned input, so both renderings are candidates,
     * not confirmations - whichever line reads as sane text/values in the log
     * is the real framing. Attempted with the active session key (data plane)
     * and, failing that, the handshake temp secret, in both framed and raw modes.
     */
    private fun startHandshakeTimeout() {
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = lifecycleScope.launch {
            val addr = currentDeviceAddress ?: return@launch
            val known = AppSettings(this@DashBleService).hasPairedBefore(addr)
            val budget = if (known) HANDSHAKE_TIMEOUT_KNOWN_MS else HANDSHAKE_TIMEOUT_FIRST_PAIR_MS
            delay(budget)
            if (_connectionState.value == ConnectionState.AUTHENTICATED) return@launch
            handshakeRecoveries++
            // Back off instead of looping: one quickish retry, then long
            // cooldowns. Rapid drop/reconnect cycles against a booting dash
            // were suspected of re-triggering its "add device" prompt (R21
            // field report) - giving it time to finish waking beats hammering.
            val cooldown = if (handshakeRecoveries <= 1) RETRY_COOLDOWN_FIRST_MS else RETRY_COOLDOWN_LATER_MS
            AppLogger.log("Auth", "Handshake didn't complete in ${budget}ms - dropping the link, retrying in ${cooldown / 1000}s (attempt $handshakeRecoveries; pairing kept)")
            try { gatt?.disconnect(); gatt?.close() } catch (e: Exception) { /* ignore */ }
            gatt = null
            // Drop any op stranded in flight on the dead link - otherwise
            // gattBusy stays true and every op on the next connection stalls
            // behind it forever (the stale-GATT guard means the late
            // DISCONNECTED callback no longer clears the queue for us).
            clearGattQueue()
            _connectionState.value = ConnectionState.DISCONNECTED
            delay(cooldown)
            if (gatt == null) startBleScan(addr)
        }
    }

    private fun startNoVehicleWatchdog() {
        lifecycleScope.launch {
            var unconnectedSinceMs = android.os.SystemClock.elapsedRealtime()
            while (true) {
                delay(30_000)
                if (_connectionState.value == ConnectionState.AUTHENTICATED) {
                    unconnectedSinceMs = android.os.SystemClock.elapsedRealtime()
                    continue
                }
                // The rider asked for a persistent session: never time out, no
                // matter how long the bike stays off. Their explicit choice
                // outranks the battery heuristic, and Stop still works.
                if (AppSettings(this@DashBleService).keepSessionAlive) {
                    unconnectedSinceMs = android.os.SystemClock.elapsedRealtime()
                    setSearchHint("Keeping the session alive. Tap Stop to quit.")
                    continue
                }
                if (routeRecorder?.isRecording == true) {
                    unconnectedSinceMs = android.os.SystemClock.elapsedRealtime()
                    setSearchHint("Still looking while a ride is being recorded. Tap Stop to quit.")
                    continue
                }
                // Turn-by-turn guidance is flowing: the rider is mid-route, so
                // they're riding whether or not the dash link is up yet. Shutting
                // down here is exactly what left the dash blank for the rest of a
                // trip - once we're gone, nothing but reopening the app or a
                // fresh ACL_CONNECTED brings us back.
                // On the charger: that's the bike mount, not a pocket. The
                // timeout exists to stop us running all day on a day the rider
                // never rides - a phone that's plugged in is the opposite case,
                // and shutting down there is how the dash stayed dead for a
                // whole ride that started more than ten minutes after the phone
                // powered up.
                if (runCatching {
                        (getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager).isCharging
                    }.getOrDefault(false)
                ) {
                    unconnectedSinceMs = android.os.SystemClock.elapsedRealtime()
                    setSearchHint("Still looking while the phone is charging. Tap Stop to quit.")
                    continue
                }
                val navAgeMs = com.tvsdash.app.notifications.NotificationRepository
                    .lastNavGuidanceElapsedMs
                    .takeIf { it > 0L }
                    ?.let { android.os.SystemClock.elapsedRealtime() - it }
                if (navAgeMs != null && navAgeMs < NAV_ACTIVE_WINDOW_MS) {
                    unconnectedSinceMs = android.os.SystemClock.elapsedRealtime()
                    setSearchHint("Still looking while you're navigating. Tap Stop to quit.")
                    continue
                }
                val idleMs = android.os.SystemClock.elapsedRealtime() - unconnectedSinceMs
                val minsLeft = ((NO_VEHICLE_TIMEOUT_MS - idleMs + 59_999) / 60_000).coerceAtLeast(1)
                setSearchHint("Switch the ignition on to connect. Stops looking in $minsLeft min.")
                if (idleMs >= NO_VEHICLE_TIMEOUT_MS) {
                    AppLogger.log(
                        "Idle",
                        "No vehicle for ${idleMs / 60_000} min - shutting down service and app",
                    )
                    // Tell the Activity first: once stopSelf lands, this scope is
                    // cancelled and nothing else here will run.
                    runCatching {
                        sendBroadcast(Intent(ACTION_IDLE_SHUTDOWN).setPackage(packageName))
                    }
                    stopSelf()
                    return@launch
                }
            }
        }
    }

    @Volatile private var navFrameCodec: String? = null

    fun sendTurnIcon(icon: DashProtocol.TurnIcon, visibility: DashProtocol.Visibility = DashProtocol.Visibility.FULL) {
        if (!dashReady() || visibility == DashProtocol.Visibility.OFF) return
        val p = TvsProtocol.pictoFor(icon) ?: return
        if (p != navPicto) AppLogger.log("Dash", "TVS picto ${icon.name} -> $p")
        navPicto = p
        lastIconMs = System.currentTimeMillis()
        touchNav()
        announceArrival(icon, visibility)
    }

    /**
     * Say "you're there" in words on the bottom banner the first time a route
     * reaches its destination. The chequered icon alone is a small tile at the
     * edge of the rider's vision; the banner is the part they actually read.
     *
     * Edge-triggered on purpose: Maps reposts its notification about once a
     * second, so firing per-update would re-start the banner forever. The flag
     * resets on any other maneuver and in [clearGuidance], so the next route
     * announces again.
     */
    private fun announceArrival(icon: DashProtocol.TurnIcon, visibility: DashProtocol.Visibility) {
        // On connect, nudge the currently-playing track onto the dash (no greeting text).
        if (com.tvsdash.app.audio.NowPlayingRepository.state.value?.isPlaying == true) {
            com.tvsdash.app.notifications.NotificationRepository.currentTrack.value?.let { track ->
                lifecycleScope.launch { delay(1_500); tvsMessage(track, MSG_MUSIC) }
            }
        }
    }

    fun sendNotification(rawText: String, icon: DashProtocol.NotificationIcon) {
        if (!dashReady()) return
        if (icon == DashProtocol.NotificationIcon.NOTIFICATION_REROUTING) {
            navPicto = TvsProtocol.P_REROUTE; touchNav(); return
        }
        // Binary ("ENTORQ") cluster: nav + calls are wired; message/notification
        // banners and music are a follow-up, so stop here.
        if (entorqActive()) return
        tvsMessage(rawText, if (icon == DashProtocol.NotificationIcon.INFORMATION || icon == DashProtocol.NotificationIcon.TARGET_REACHED) MSG_STATUS else MSG_MESSAGE)
    }

    /**
     * Scroll [text] across the dash's 16-char banner one character per step.
     * The window slides right-to-left (start index advances), so the text
     * appears to scroll leftwards - the effect the user asked for. A gap of a
     * few spaces separates the end of one pass from the start of the next; the
     * whole message is scrolled [MARQUEE_CYCLES] times, then the banner clears.
     */
    private fun asciiClean(s: String): String =
        buildString(s.length) { for (c in s) append(if (c.code in 32..126) c else ' ') }
            .replace(Regex("\\s+"), " ")
            .trim()

    /**
     * Show the currently-playing track on the dash's bottom banner, scrolled
     * ONCE then cleared (rider's spec: "Adventure of a life time by Coldplay").
     * Called on track change by [MediaTrackMonitor]; text is already ASCII-cleaned.
     */
    fun sendTrackBanner(rawText: String) {
        if (!tvsReady) return
        lastTrackText = rawText
        if (com.tvsdash.app.audio.NowPlayingRepository.state.value?.isPlaying != false) tvsMessage(rawText, MSG_MUSIC)
        else AppLogger.log("Dash", "TVS: track change while paused - not shown")
    }

    // True while a mirrored message (not a status readout) is on the banner.
    // The overspeed readout must never steal the banner mid-message: without
    // this, speed refreshes every second cancelled the message marquee and the
    // two texts ping-ponged unreadably (R19 review finding).
    @Volatile private var bannerOwnedByMessage = false

    /**
     * Live overspeed readout for the bottom banner. Lower priority than
     * messages: skipped while a message is still displaying; auto-clears a few
     * seconds after the last update (i.e. once the rider slows back down).
     */
    fun sendSpeedBanner(text: String) {
        // TVS: the dash shows only navigation, calls, WhatsApp and music.
    }

    /** Visible width of the bottom banner: TVS text line vs KTM's 13. */
    private fun bannerChars(): Int = TVS_BANNER_CHARS

    private fun writeNotificationFrame(text: String, icon: DashProtocol.NotificationIcon, visibility: DashProtocol.Visibility) {
        tvsWrite(TvsProtocol.textFrame(text.ifEmpty { " " }), coalesceKey = tvsTextKey)
    }

    /**
     * Clear the banner the way BikeConnect does (confirmed from its decompiled
     * `h9.b`): keep the last valid icon byte and flip visibility to OFF (the
     * enum's byte value 1 = NONE), rather than sending icon UNKNOWN(0). The old
     * clear used UNKNOWN(0), which the hardware calibration pass found does NOT
     * render - a very likely reason earlier clear attempts left the banner
     * stuck on screen. Text is blanked too for good measure.
     */
    private fun clearNotificationDisplay() {
        bannerOwnedByMessage = false
        // Never write a blank text frame: on this cluster it blanks the whole
        // info area. Releasing the dash lets the nav latch resume.
        bannerUntilMs = 0L
    }

    /**
     * Friendly greeting shown on the dash's center display the moment we connect
     * & authenticate: the START/"begin your ride" turn icon plus "Hi <name>!" on
     * the road line. Auto-clears after [GREETING_MS], or the instant real
     * navigation guidance arrives (sendGuidance cancels the same clear job). The
     * dash can only render its own built-in glyphs, so the icon is the START code
     * (the app's own connect banner shows the walking-person icon).
     */
    private fun sendGreeting() {
        if (!tvsReady) return
        // No "Hi <name>" on the dash. Only the current song, and only if playing.
        if (com.tvsdash.app.audio.NowPlayingRepository.state.value?.isPlaying == true) {
            com.tvsdash.app.notifications.NotificationRepository.currentTrack.value?.let { track ->
                lifecycleScope.launch { delay(1_500); tvsMessage(track, MSG_MUSIC) }
            }
        }
    }

    fun sendNavigationState(guidanceOn: Boolean, gpsIconOn: Boolean, volume: Int = 255) {
        // TVS: no separate navigation-state characteristic.
    }

    private fun stopSlotScroll(uuid: java.util.UUID) {
        slotScrolls.remove(uuid)?.second?.cancel()
    }

    /** Stop every center-slot scroller - guidance ended, or the dash is being blanked. */
    private fun stopAllSlotScrolls() {
        slotScrolls.keys.toList().forEach { stopSlotScroll(it) }
    }

    private fun writeLabelSlot(uuid: java.util.UUID, raw: String, maxLen: Int) {
        tvsSetSlot(uuid, raw)
    }

    /**
     * Updates the dash's center guidance view - TURN_DISTANCE, TURN_ROAD, ETA,
     * and REMAINING_DISTANCE, confirmed from the official app's NavableBleImpl
     * (see BCCU_BLE_PROTOCOL.md). This is a different display region than
     * sendNotification()'s bottom banner. Any field can be null to leave that
     * characteristic unchanged.
     */
    fun sendGuidance(distanceText: String?, roadText: String?, etaText: String? = null, remainingDistanceText: String? = null) {
        if (!dashReady()) return
        guidanceClearJob?.cancel()
        if (distanceText != null) writeLabelSlot(DashProtocol.TURN_DISTANCE, distanceText, DashProtocol.TURN_DISTANCE_MAX)
        if (roadText != null) writeLabelSlot(DashProtocol.TURN_ROAD, roadText, DashProtocol.TURN_ROAD_MAX)
        if (etaText != null) writeLabelSlot(DashProtocol.ETA, etaText, DashProtocol.ETA_MAX)
        if (remainingDistanceText != null) writeLabelSlot(DashProtocol.REMAINING_DISTANCE, remainingDistanceText, DashProtocol.REMAINING_DISTANCE_MAX)
    }

    /**
     * Free-form write to the dash's center text slots, used by the Developer
     * screen and the idle dashboard (never during navigation - guidance owns
     * the display then). Unlike [sendGuidance] it also covers TURN_INFO.
     * Per field: null = leave the slot untouched, "" = blank it (visibility
     * OFF), anything else = show it (ASCII-cleaned, protocol-truncated).
     */
    fun sendDashText(
        distance: String? = null,
        info: String? = null,
        road: String? = null,
        eta: String? = null,
        remaining: String? = null,
    ) {
        if (!tvsReady) return
        guidanceClearJob?.cancel()
        distance?.let { writeLabelSlot(DashProtocol.TURN_DISTANCE, it, DashProtocol.TURN_DISTANCE_MAX) }
        info?.let { writeLabelSlot(DashProtocol.TURN_INFO, it, DashProtocol.TURN_INFO_MAX) }
        road?.let { writeLabelSlot(DashProtocol.TURN_ROAD, it, DashProtocol.TURN_ROAD_MAX) }
        eta?.let { writeLabelSlot(DashProtocol.ETA, it, DashProtocol.ETA_MAX) }
        remaining?.let { writeLabelSlot(DashProtocol.REMAINING_DISTANCE, it, DashProtocol.REMAINING_DISTANCE_MAX) }
    }

    /** Seconds left in the currently-playing track, for the idle music card. */
    fun trackRemainingSec(): Long? = mediaTrackMonitor?.nowPlayingRemainingSec()

    /** One idle card = every center slot + the turn icon, so cards can't leave stale fields behind. */
    fun sendDashCard(card: com.tvsdash.app.dash.IdleDashboard.Card) {
        // TVS: no idle cards / weather on the dash (WhatsApp + music only).
    }

    /** Blank everything NOW (center slots + banner) - the Developer screen's "clear all". */
    fun clearAllDashText() {
        guidanceClearJob?.cancel()
        stopAllSlotScrolls()
        marqueeJob?.cancel()
        clearJob?.cancel()
        clearGuidance()
        clearNotificationDisplay()
    }

    /**
     * Debounced clear of the center guidance view. Google Maps briefly removes
     * and re-posts its notification during a route, so we wait a moment and let
     * a subsequent guidance update cancel this - only a genuine end-of-nav (no
     * update for GUIDANCE_CLEAR_DELAY_MS) actually blanks the display.
     */
    private fun scheduleGuidanceClear() {
        guidanceClearJob?.cancel()
        guidanceClearJob = lifecycleScope.launch {
            delay(GUIDANCE_CLEAR_DELAY_MS)
            clearGuidance()
        }
    }

    /**
     * Blank the dash's center guidance view, the way the official app's
     * `disableGuidanceAndNotificationWidgets()` does: every label characteristic
     * to empty text + visibility OFF, and the turn icon to UNDEFINED + OFF.
     * Without this, the last turn ("1st Cross Rd / 0 m") stayed on the dash
     * forever after the rider exited Maps.
     */
    private fun clearGuidance() {
        com.tvsdash.app.audio.TurnBeeper.reset()
        stopAllSlotScrolls()
        arrivalAnnounced = false
        val arrived = navPicto == TvsProtocol.P_DESTINATION ||
            System.currentTimeMillis() - arrivalSeenMs < 120_000 || navRemainingM < 300
        AppLogger.log("Dash", "TVS: navigation ended (arrived=$arrived, remaining=${navRemainingM}m)")
        if (arrived) showArrived() else stopNavLatch()
    }

    // --- Telemetry (PRPC) ---

    private fun findCharacteristic(g: BluetoothGatt, uuid: java.util.UUID): BluetoothGattCharacteristic? {
        for (service in g.services) {
            val c = service.getCharacteristic(uuid)
            if (c != null) return c
        }
        return null
    }

    private fun enableIndication(uuid: java.util.UUID) = enableCccd(uuid, indication = true)
    private fun enableNotification(uuid: java.util.UUID) = enableCccd(uuid, indication = false)

    private fun enableCccd(uuid: java.util.UUID, indication: Boolean) {
        enqueueGattOp {
            val g = gatt
            val characteristic = g?.let { findCharacteristic(it, uuid) }
            if (g == null || characteristic == null) {
                AppLogger.log("BLE", "!! Cannot enable ${if (indication) "indication" else "notification"} on $uuid - characteristic not found")
                gattOpFinished()
                return@enqueueGattOp
            }
            g.setCharacteristicNotification(characteristic, true)
            val descriptor = characteristic.getDescriptor(DashProtocol.CCCD)
            if (descriptor == null) {
                AppLogger.log("BLE", "!! Cannot enable ${if (indication) "indication" else "notification"} on $uuid - no CCCD descriptor")
                gattOpFinished()
                return@enqueueGattOp
            }
            val value = if (indication)
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            else
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            val accepted = g.writeDescriptor(descriptor)
            AppLogger.log("BLE", "writeDescriptor CCCD for $uuid (${if (indication) "indication" else "notification"}) queued=$accepted")
            if (!accepted) {
                gattOpFinished()
            }
        }
    }

    /** Queue a read of a single characteristic (result surfaces in onCharacteristicRead -> logProbeValue). */
    private fun readCharacteristic(uuid: java.util.UUID) {
        enqueueGattOp {
            val g = gatt
            val characteristic = g?.let { findCharacteristic(it, uuid) }
            if (g == null || characteristic == null) {
                AppLogger.log("Probe", "read: characteristic $uuid not found, skipping")
                gattOpFinished()
                return@enqueueGattOp
            }
            val accepted = g.readCharacteristic(characteristic)
            AppLogger.log("Probe", "readCharacteristic $uuid queued=$accepted")
            if (!accepted) gattOpFinished()
        }
    }

    /**
     * Post-auth exploration of everything this bike might expose beyond nav.
     * Reads the standard Device Information service (model/serial/firmware),
     * reads the VIN, and enables notify/indicate + reads on the two
     * undocumented services (0200/0300) so a subsequent engine-on/revving
     * capture shows whether any of those characteristics carry live telemetry
     * (RPM/speed/gear/etc). All output lands under the [Probe] log tag. Safe to
     * call on any bike: missing services/characteristics are skipped with a log
     * line, never a crash.
     */
    @Suppress("DEPRECATION")
    private fun writeCharacteristic(
        uuid: java.util.UUID,
        data: ByteArray,
        coalesce: Boolean = false,
        coalesceKey: java.util.UUID? = null,
        noResponse: Boolean = false,
        quiet: Boolean = false,
        attempt: Int = 0,
    ) {
        val key = coalesceKey ?: if (coalesce) uuid else null
        enqueueGattOp(key) {
            val g = gatt
            val characteristic = g?.let { findCharacteristic(it, uuid) }
            if (g == null || characteristic == null) {
                AppLogger.log("BLE", "!! Characteristic $uuid not found, cannot write")
                gattOpFinished()
                return@enqueueGattOp
            }
            characteristic.writeType = if (noResponse) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            characteristic.value = data
            val accepted = g.writeCharacteristic(characteristic)
            if (!quiet) AppLogger.log("BLE", "writeCharacteristic $uuid (${data.size} bytes) queued=$accepted")
            if (accepted) statWrites++
            if (!accepted) {
                // The stack was busy: retry shortly instead of silently losing
                // the frame - unless a newer frame for the same slot is already queued.
                statRejected++
                gattOpFinished()
                if (attempt < 3 && (key == null || !queueHasKey(key))) {
                    gattHandler.postDelayed({
                        if (key == null || !queueHasKey(key))
                            writeCharacteristic(uuid, data, coalesce, coalesceKey, noResponse, quiet, attempt + 1)
                    }, 60L * (attempt + 1))
                }
            }
        }
    }
}
