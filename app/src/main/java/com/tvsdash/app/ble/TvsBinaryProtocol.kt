package com.tvsdash.app.ble

import java.util.Calendar
import java.util.UUID

/**
 * TVS SmartXonnect **binary ("ENTORQ") dialect** — the newer unified cluster
 * stack (`com.tvs.bike.core` / `com.tvsm.ev` in the official app). Covers the
 * newer-firmware Apache / Ntorq / Jupiter / Raider / iQube / TVS X clusters.
 *
 * This is a DIFFERENT protocol from [TvsProtocol] (the N112 / apache112 LCD
 * cluster this app was first verified against):
 *  - service `5456534D-5647-5341-5342-454E544F5251` ("TVSMVGSASBENTORQ"),
 *    notify `00005354-…` (0x5354 = "ST"), write `00005352-…` (0x5352 = "SR"),
 *    write-WITH-response, MTU 512.
 *  - fixed 20-byte frames: `0x5B`(app→cluster) / `0x5A`(cluster→app) start,
 *    1-byte DATA_ID, big-endian unsigned payload, `0xFF` terminator.
 *  - handshake is a user-ID validation frame, keep-alive is a 1 s status+time
 *    frame (`0x4A`), NOT the N112 'L'.
 *
 * Reverse-engineered from the decompiled official app for interoperability
 * (see ble-research/newsdk.md). Telemetry (read-only) is decoded here;
 * outbound nav/caller/music framing for these clusters is not wired yet.
 *
 * UNVERIFIED: unlike the N112 path, none of this has been confirmed on a real
 * bike — we have no ENTORQ-stack cluster to test against. Treated as best-effort.
 */
object TvsBinaryProtocol {

    val SERVICE: UUID = UUID.fromString("5456534D-5647-5341-5342-454E544F5251")
    val CHAR_NOTIFY: UUID = UUID.fromString("00005354-0000-1000-8000-00805f9b34fb")
    val CHAR_WRITE: UUID = UUID.fromString("00005352-0000-1000-8000-00805f9b34fb")
    /** U388 / Ikarus variant service (…-5555-… instead of …-5341-…). */
    val SERVICE_U388: UUID = UUID.fromString("5456534D-5647-5555-5342-454E544F5251")

    private const val START_OUT: Byte = 0x5B
    private const val START_IN: Int = 0x5A
    private const val END: Byte = 0xFF.toByte()
    const val FRAME_LEN = 20

    // DATA_IDs (app→cluster)
    private const val ID_USER_ID = 0x22
    private const val ID_MOBILE_DATA = 0x4A   // status + time, de-facto keep-alive

    // Incoming telemetry frame ids (2nd byte after 0x5A)
    private const val F_SPEEDO1 = 0x10        // speed / odo / fuel / rpm
    private const val F_SPEEDO2 = 0x11        // gear / battery-voltage
    private const val F_SPEEDO3 = 0x12        // cruising range / trip
    private const val F_EV_BATTERY = 0x13     // EV SOC + range
    private const val F_TRIP_U546 = 0x19      // TVS X trip

    const val CYCLIC_MS = 1000L

    /** Which family's byte layout to use (RPM offset and ICE-vs-EV differ). */
    enum class Variant { APACHE, NTORQ, JUPITER, RAIDER, EV }

    /**
     * 20-byte frame: [start][dataId][payload…][0x00 pad][0xFF].
     * The terminator always sits in the last byte.
     */
    private fun frame(start: Byte, dataId: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val b = ByteArray(FRAME_LEN)
        b[0] = start
        b[1] = dataId.toByte()
        for (i in payload.indices) {
            val idx = 2 + i
            if (idx >= FRAME_LEN - 1) break
            b[idx] = payload[i]
        }
        b[FRAME_LEN - 1] = END
        return b
    }

    private fun ascii(s: String, max: Int): ByteArray =
        buildString { for (c in s) if (c.code in 32..126) append(c) }.take(max).toByteArray(Charsets.US_ASCII)

    /**
     * First-connection / user-ID validation frame: `5B 22 <userId BE, >=2 bytes> … FF`.
     * We have no TVS account id, so we send a zero id (best-effort — the cluster
     * may still stream telemetry once notifications are enabled).
     */
    fun userIdFrame(userId: Long = 0L): ByteArray {
        val raw = if (userId <= 0L) byteArrayOf(0, 0) else {
            var v = userId; val tmp = ArrayList<Byte>()
            while (v > 0) { tmp.add(0, (v and 0xFF).toByte()); v = v shr 8 }
            if (tmp.size < 2) tmp.add(0, 0)
            tmp.toByteArray()
        }
        return frame(START_OUT, ID_USER_ID, raw)
    }

    /**
     * Cyclic status + wall-clock frame (`5B 4A …`) — the keep-alive. Carries
     * a benign phone status and the current time (the cluster shows the clock
     * from this frame; there is no separate time frame in this dialect).
     */
    fun mobileDataFrame(callStatus: Int = CALL_IDLE, cal: Calendar = Calendar.getInstance()): ByteArray {
        var hh = cal.get(Calendar.HOUR); if (hh == 0) hh = 12
        val payload = byteArrayOf(
            0x00,                                   // network+battery combined (benign)
            0x78,                                   // over-speed limit default (120)
            0x00, 0x00,
            hh.toByte(),
            cal.get(Calendar.MINUTE).toByte(),
            cal.get(Calendar.SECOND).toByte(),
            (if (cal.get(Calendar.AM_PM) == Calendar.PM) 1 else 0).toByte(),
            0x00,                                   // missed-call count
            0x00,                                   // network type
            cal.get(Calendar.DAY_OF_MONTH).toByte(),
            (cal.get(Calendar.MONTH) + 1).toByte(),
            (cal.get(Calendar.YEAR) % 100).toByte(),
            callStatus.toByte(),                    // call status (ringing/accepted/ended/idle)
            0x00,                                   // voice assist
        )
        return frame(START_OUT, ID_MOBILE_DATA, payload)
    }

    /** The handshake writes the app sends right after enabling notifications. */
    fun handshake(): List<ByteArray> = listOf(userIdFrame(), mobileDataFrame())

    // Call states carried in the cyclic 5B 4A frame (BluetoothConstants).
    const val CALL_IDLE = 0xFF      // -1
    const val CALL_RINGING = 0x00
    const val CALL_ACCEPTED = 0x01
    const val CALL_ENDED = 0x05

    /** Caller category DIDs. */
    private const val CALLER_NUMBER = 1
    private const val CALLER_NAME = 2

    /** `5B 43 <category> <name…> FF` — incoming caller shown on the dash. */
    fun callerFrame(name: String, category: Int = CALLER_NAME): ByteArray =
        frame(START_OUT, 0x43, byteArrayOf(category.toByte()) + ascii(name, 16))

    /** `5B 4C <text…> FF` — SMS / notification body line on the dash. */
    fun textFrame(text: String): ByteArray =
        frame(START_OUT, 0x4C, ascii(text, 17))

    // ---- Navigation (two frames per update) ----

    /**
     * `5A 4E [distToNext:2 BE][etaMin:2 BE][totalLeft:3 BE][picto][lenFlag][onOff] … FF`
     * onOff = 0xFF active / 0x00 stopped. distToNext clamps to 0xFFFF.
     */
    fun navControlFrame(distToNextM: Int, etaMinutes: Int, totalLeftM: Int, picto: Int, textLen: Int, active: Boolean): ByteArray {
        val d = distToNextM.coerceIn(0, 0xFFFF)
        val eta = etaMinutes.coerceIn(0, 0xFFFF)
        val tl = totalLeftM.coerceIn(0, 0xFFFFFF)
        val payload = byteArrayOf(
            ((d shr 8) and 0xFF).toByte(), (d and 0xFF).toByte(),
            ((eta shr 8) and 0xFF).toByte(), (eta and 0xFF).toByte(),
            ((tl shr 16) and 0xFF).toByte(), ((tl shr 8) and 0xFF).toByte(), (tl and 0xFF).toByte(),
            (picto and 0xFF).toByte(),
            (if (textLen <= 17) 1 else 2).toByte(),
            (if (active) 0xFF else 0x00).toByte(),
        )
        return frame(START_IN.toByte(), 0x4E, payload)   // control frame starts 0x5A
    }

    /** `5B 4F <primary-instruction / road ≤17> FF`. */
    fun navTextFrame(road: String): ByteArray = frame(START_OUT, 0x4F, ascii(road, 17))

    /**
     * Best-effort N112-pictogram → ENTORQ-cluster-pictogram id. Only
     * CONTINUE_STRAIGHT = 5 is confirmed from the official app; the rest of the
     * binary cluster's arrow table isn't published, so unknown ids are passed
     * through unchanged. The id sent is logged so a rider testing on a real bike
     * can read off which arrow each id draws and we can fill this table in.
     */
    fun clusterPicto(n112Picto: Int): Int = when (n112Picto) {
        TvsProtocol.P_STRAIGHT -> 5
        else -> n112Picto
    }

    // ---- Telemetry decode (cluster → phone on 5354) ----

    private fun u(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF
    /** Big-endian unsigned read of [len] bytes starting at 0-based [idx]. */
    private fun be(b: ByteArray, idx: Int, len: Int): Int {
        var v = 0
        for (k in 0 until len) v = (v shl 8) or u(b, idx + k)
        return v
    }

    /**
     * Decode one notification frame into the shared [TvsProtocol.Telemetry].
     * Offsets per ble-research/newsdk.md (`start` is 1-based → index = start-1).
     * Only the headline fields are decoded (speed / rpm / gear / odometer /
     * fuel, or EV SOC + range); everything is bounds-checked so a short or
     * unexpected frame is ignored rather than crashing.
     */
    fun decode(b: ByteArray, variant: Variant, prev: TvsProtocol.Telemetry, now: Long): TvsProtocol.Telemetry {
        if (b.size < 3 || u(b, 0) != START_IN) return prev
        var t = prev
        var any = false
        when (u(b, 1)) {
            F_SPEEDO1 -> {
                if (b.size > 2) { t = t.copy(speedKmh = u(b, 2)); any = true }                       // start=3
                if (b.size > 5) { t = t.copy(odometerKm = be(b, 3, 3) / 10); any = true }            // start=4 len3, /10
                if (b.size > 6) { t = t.copy(fuelRaw = u(b, 6)); any = true }                        // start=7
                // RPM: Apache/Raider start=17 (idx16-17); Ntorq/Jupiter start=18 (idx17-18).
                val rpmIdx = if (variant == Variant.NTORQ || variant == Variant.JUPITER) 17 else 16
                if (b.size > rpmIdx + 1) { t = t.copy(rpm = be(b, rpmIdx, 2)); any = true }
            }
            F_SPEEDO2 -> {
                if (b.size > 5) { t = t.copy(gear = u(b, 5)); any = true }                           // start=6
            }
            F_EV_BATTERY -> {
                // EV: SOC start=3 (%), range (D2E) start=4 len2. Map SOC onto fuelRaw,
                // range onto odometer is wrong — expose SOC as fuel% and keep range separate.
                if (b.size > 2) { t = t.copy(fuelRaw = u(b, 2)); any = true }                        // SOC %
            }
        }
        if (any) t = t.copy(lastRxMs = now)
        return t
    }

    fun hex(b: ByteArray): String = b.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
