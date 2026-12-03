package com.tvsdash.app.ble

import java.util.Calendar
import java.util.UUID

/**
 * TVS SmartXonnect "apache112 / N112" cluster protocol (TVS Apache RTR, CSR
 * cluster), verified live against the rider's own bike with the Mac connector
 * (see ../TVS_SMARTXONNECT_BLE_PROTOCOL.md and the tvs-mac-app sources).
 *
 * Everything is plaintext ASCII-prefixed frames written (write-NO-response) to
 * char 5502; telemetry arrives as notifications on 5501. No crypto, no pairing
 * handshake beyond the 'W' START opcode.
 */
object TvsProtocol {

    val SERVICE: UUID = UUID.fromString("00005500-d102-11e1-9b23-000240198212")
    val CHAR_NOTIFY: UUID = UUID.fromString("00005501-d102-11e1-9b23-000240198212")
    val CHAR_WRITE: UUID = UUID.fromString("00005502-d102-11e1-9b23-000240198212")
    /** Service UUID the official app's pairing scan filters on. */
    val SCAN_UUID: UUID = UUID.fromString("8ce255c1-200a-11e0-ac64-0800200c9a66")

    /** Advertised names start with this ("TVS31102", "TVS3110230386"). */
    const val NAME_PREFIX = "TVS"

    /** Chars of line text the nav frame carries (cluster clips beyond this). */
    const val NAV_TEXT_MAX = 13
    const val NAV_O_TEXT_MAX = 16
    /** Re-send period that keeps a nav frame latched on the dash (official app: ~0.8 s). */
    const val NAV_RESEND_MS = 800L
    /** Keep-alive 'L' frame period. */
    const val CYCLIC_MS = 2000L

    private const val END: Byte = 0x24 // '$'

    private fun ascii(s: String, max: Int): ByteArray =
        buildString { for (c in s) if (c.code in 32..126) append(c) }.take(max).toByteArray(Charsets.US_ASCII)

    private fun frame(op: Int, text: String, max: Int): ByteArray =
        byteArrayOf(op.toByte()) + ascii(text, max) + byteArrayOf(END)

    /** 'H' time frame: hh (12h), mm, am/pm. */
    fun timeFrame(cal: Calendar = Calendar.getInstance()): ByteArray {
        var hh = cal.get(Calendar.HOUR); if (hh == 0) hh = 12
        val ampm = if (cal.get(Calendar.AM_PM) == Calendar.PM) 1 else 0
        return byteArrayOf(0x48, hh.toByte(), cal.get(Calendar.MINUTE).toByte(), ampm.toByte())
    }

    /**
     * The exact sequence the official app writes after connecting (captured via
     * the BLE relay). 'W' 0x11 is the opcode that flips the cluster from its
     * idle `0F 5B 04` loop into streaming telemetry.
     */
    fun handshake(phoneName: String, riderName: String): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        out += frame(0x56, phoneName, 16)                                // 'V' phone name
        repeat(3) { out += byteArrayOf(0x58, 0x00, 0x04, 0x00, 0x00, 0x00) } // 'X' status
        out += byteArrayOf(0x57, 0x11)                                   // 'W' START streaming
        out += timeFrame()                                               // 'H' time
        out += frame(0x4D, riderName, 16)                                // 'M' rider name
        return out
    }

    /** 'L' keep-alive the app sends every 2 s. */
    val CYCLIC: ByteArray = byteArrayOf(0x4C, 0x5B)
    /** 'D' 01: clear the caller screen (official N112SendDataToCluster.clearCallerInfoScreen, sent when a call ends). */
    val CLEAR_CALLER: ByteArray = byteArrayOf(0x44, 0x01)

    /** 'C' incoming caller name/number on the dash. */
    fun callerFrame(text: String) = frame(0x43, text, 16)

    /** 'I' text/SMS line on the dash (used for the notification banner). */
    fun textFrame(text: String) = frame(0x49, text, 16)

    /**
     * 'N' navigation control frame:
     * 4E <dist_hi> <dist_lo> <unit=00> <picto> <lineCount> <text> 24.
     * Distance = metres rounded to 50, x10, big-endian (500 m -> 0x1388).
     */
    fun navFrame(picto: Int, meters: Int, text: String, lines: Int): ByteArray {
        // Exactly as TVSMMapActivity.N112sendNavigationData encodes it:
        //  <= 1000 m: unit 0, value = metres rounded to 50, x10 (500 m -> 5000)
        //  >  1000 m: unit 1, value = tenths of a km (8.2 km -> 82)
        val m = meters.coerceAtLeast(0)
        val (dist, unit) = if (m > 1000) ((m / 100).coerceAtMost(0xFFFF) to 1)
            // Under 100 m round to 10 m so the final countdown moves (20 m, not "0 m").
            else ((if (m < 100) Math.round(m / 10.0).toInt() * 10 else Math.round(m / 50.0).toInt() * 50) * 10 to 0)
        return byteArrayOf(
            0x4E, ((dist shr 8) and 0xFF).toByte(), (dist and 0xFF).toByte(), unit.toByte(),
            (picto and 0xFF).toByte(), lines.toByte(),
        ) + ascii(text, NAV_TEXT_MAX) + byteArrayOf(END)
    }

    /** 'O' optional second nav line, sent ~100 ms after the N frame. */
    fun navLine2(text: String) = frame(0x4F, text, NAV_O_TEXT_MAX)

    // ---- Pictograms (verified on the U399 / apache112 dash) ----
    const val P_LEFT = 0; const val P_SHARP_LEFT = 1; const val P_SLIGHT_LEFT = 2
    const val P_RIGHT = 3; const val P_SHARP_RIGHT = 4; const val P_SLIGHT_RIGHT = 5
    const val P_STRAIGHT = 7; const val P_DESTINATION = 8
    const val P_FORK_LEFT = 17; const val P_FORK_RIGHT = 18
    const val P_KEEP_LEFT = 19; const val P_KEEP_RIGHT = 20
    const val P_UTURN = 41
    const val P_ROUNDABOUT_1 = 65 // 65..68 = exits 1..4 verified
    const val P_REROUTE = 99

    /**
     * Maps the maneuver classes the Google-Maps-trained model / heuristics emit
     * (the KTM TURN_ICON vocabulary) onto the TVS pictograms. Merge and ramp
     * glyphs don't exist on this cluster (26-33, 44-48 render blank), so those
     * fold onto slight-left/right or straight. Null = no change (unknown icon).
     */
    fun pictoFor(icon: DashProtocol.TurnIcon): Int? = when (icon) {
        DashProtocol.TurnIcon.GO_STRAIGHT, DashProtocol.TurnIcon.KEEP_MIDDLE,
        DashProtocol.TurnIcon.START, DashProtocol.TurnIcon.HEAD_TO,
        DashProtocol.TurnIcon.FERRY, DashProtocol.TurnIcon.PASS_STATION,
        DashProtocol.TurnIcon.CHANGE_LINE -> P_STRAIGHT
        DashProtocol.TurnIcon.UTURN_LEFT, DashProtocol.TurnIcon.UTURN_RIGHT -> P_UTURN
        DashProtocol.TurnIcon.KEEP_LEFT, DashProtocol.TurnIcon.HIGHWAY_KEEP_LEFT -> P_KEEP_LEFT
        DashProtocol.TurnIcon.KEEP_RIGHT, DashProtocol.TurnIcon.HIGHWAY_KEEP_RIGHT -> P_KEEP_RIGHT
        DashProtocol.TurnIcon.LIGHT_LEFT, DashProtocol.TurnIcon.ENTER_HIGHWAY_LEFT_LANE,
        DashProtocol.TurnIcon.LEAVE_HIGHWAY_LEFT_LANE -> P_SLIGHT_LEFT
        DashProtocol.TurnIcon.LIGHT_RIGHT, DashProtocol.TurnIcon.ENTER_HIGHWAY_RIGHT_LANE,
        DashProtocol.TurnIcon.LEAVE_HIGHWAY_RIGHT_LANE -> P_SLIGHT_RIGHT
        DashProtocol.TurnIcon.QUITE_LEFT -> P_LEFT
        DashProtocol.TurnIcon.QUITE_RIGHT -> P_RIGHT
        DashProtocol.TurnIcon.HEAVY_LEFT -> P_SHARP_LEFT
        DashProtocol.TurnIcon.HEAVY_RIGHT -> P_SHARP_RIGHT
        DashProtocol.TurnIcon.END -> P_DESTINATION
        DashProtocol.TurnIcon.UNKNOWN, DashProtocol.TurnIcon.UNDEFINED -> null
        else -> {
            // Roundabouts: RAB_SECT_<n>_RH / _LH -> exit n (dash shows exits 1-4).
            val n = Regex("RAB_SECT_(\\d+)_").find(icon.name)?.groupValues?.get(1)?.toIntOrNull()
            if (n != null) P_ROUNDABOUT_1 + (n.coerceIn(1, 4) - 1) else null
        }
    }

    /**
     * Maneuver from Google Maps' instruction text, for when the icon
     * classifier has nothing ("Turn left onto MG Rd", "Slight right",
     * "Keep left", "Make a U-turn", "At the roundabout, take the 2nd exit").
     */
    fun pictoFromText(raw: String): Int? {
        val t = raw.lowercase()
        Regex("(\\d)(?:st|nd|rd|th) exit").find(t)?.let { m ->
            if ("roundabout" in t || "exit" in t) return P_ROUNDABOUT_1 + ((m.groupValues[1].toIntOrNull() ?: 1).coerceIn(1, 4) - 1)
        }
        return when {
            "u-turn" in t || "u turn" in t -> P_UTURN
            "destination" in t || t.startsWith("arrive") -> P_DESTINATION
            "sharp left" in t -> P_SHARP_LEFT
            "sharp right" in t -> P_SHARP_RIGHT
            "slight left" in t -> P_SLIGHT_LEFT
            "slight right" in t -> P_SLIGHT_RIGHT
            "keep left" in t -> P_KEEP_LEFT
            "keep right" in t -> P_KEEP_RIGHT
            "fork" in t && "left" in t -> P_FORK_LEFT
            "fork" in t && "right" in t -> P_FORK_RIGHT
            "turn left" in t -> P_LEFT
            "turn right" in t -> P_RIGHT
            "continue" in t || t.startsWith("head") || "straight" in t -> P_STRAIGHT
            else -> null
        }
    }

    /** "Turn left onto MG Road" -> "MG Road", "towards Indiranagar" -> "Indiranagar". */
    fun roadOnly(raw: String): String {
        var t = raw.trim()
        // "Head south-east" (start of a route, no road yet) -> "HEAD SE";
        // "Head south-east on MG Road" -> "MG Road". Compass words contain a
        // hyphen, so they must be matched whole, not as a single \w+ word.
        val head = Regex("^head (north|south|east|west)(?:-(east|west))?(?:\\s+(?:on|onto|towards|toward|to)\\s+(.+))?$", RegexOption.IGNORE_CASE).find(t)
        if (head != null) {
            val road = head.groupValues[3].trim()
            if (road.isNotEmpty()) return road
            return "HEAD " + head.groupValues[1].first().uppercaseChar() + head.groupValues[2].firstOrNull()?.uppercaseChar()?.toString().orEmpty()
        }
        t = t.replace(Regex("^(make a u-turn|turn (sharp |slight )?(left|right)|slight (left|right)|sharp (left|right)|keep (left|right)|continue( straight)?|at the roundabout, take the \\w+ exit)\\s*", RegexOption.IGNORE_CASE), "")
        t = t.replace(Regex("^(onto|on to|on|towards|toward|to|and)\\s+", RegexOption.IGNORE_CASE), "")
        return t.trim().ifBlank { raw.trim() }
    }

    /** Word-wrap [text] into at most [maxPages] pages of <= [width] chars ("…" marks a cut). */
    fun pages(text: String, width: Int, maxPages: Int): List<String> {
        val out = ArrayList<String>()
        var cur = StringBuilder()
        for (word0 in text.split(' ').filter { it.isNotBlank() }) {
            var word = word0
            while (word.length > width) { // hard-split long words
                if (cur.isNotEmpty()) { out += cur.toString(); cur = StringBuilder() }
                out += word.take(width); word = word.drop(width)
            }
            if (cur.isEmpty()) cur.append(word)
            else if (cur.length + 1 + word.length <= width) cur.append(' ').append(word)
            else { out += cur.toString(); cur = StringBuilder(word) }
        }
        if (cur.isNotEmpty()) out += cur.toString()
        if (out.size > maxPages) {
            val kept = out.take(maxPages).toMutableList()
            kept[maxPages - 1] = kept[maxPages - 1].take(width - 2) + ".."
            return kept
        }
        return out
    }

    /** Metres from a nav distance label ("110 m", "1.2 km", "0.5 mi", "300 ft"). */
    fun parseMeters(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val m = Regex("([0-9]+(?:[.,][0-9]+)?)\\s*(km|m|mi|ft)\\b", RegexOption.IGNORE_CASE).find(text) ?: return null
        val v = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        return when (m.groupValues[2].lowercase()) {
            "km" -> v * 1000
            "mi" -> v * 1609.34
            "ft" -> v * 0.3048
            else -> v
        }.toInt()
    }

    // ---- Telemetry (cluster -> phone on 5501) ----

    data class Telemetry(
        val speedKmh: Int? = null,
        val rpm: Int? = null,
        /** 0 = neutral. */
        val gear: Int? = null,
        val odometerKm: Int? = null,
        /** Fuel tank level in bars, from the 'F' (0x46) frame (app treats < 2 as low fuel). */
        val fuelRaw: Int? = null,
        /**
         * Instant mileage ×10, from the 'G' (0x47) frame: real km/L = [mileageKmLx10] / 10.
         * UNVERIFIED: the /10 scaling needs a sanity check against the cluster's own
         * mileage number on a real ride.
         */
        val mileageKmLx10: Int? = null,
        /** Distance-to-empty (range left) in km, from the 'C' (0x43) frame. */
        val dteKm: Int? = null,
        val lastRxMs: Long = 0L,
    ) {
        /** Instant fuel economy in km/L, or null when the cluster isn't streaming it (e.g. standstill). */
        val mileageKmL: Double? get() = mileageKmLx10?.let { it / 10.0 }
    }

    /** One smart-button event from the cluster: 'Y' <value>. */
    data class ButtonEvent(val value: Int, val atMs: Long)

    /**
     * Decode one notification. Segment layout matches the verified dashboard
     * decoder: A <spd> xx xx | R <hi> <lo> | P <gear> | O <b2> <b1> <b0> xx | F <fuel>.
     * 'Y' (smart button) is only trusted at the start of a frame.
     */
    fun decode(b: ByteArray, prev: Telemetry, now: Long): Pair<Telemetry, ButtonEvent?> {
        var t = prev
        var button: ButtonEvent? = null
        fun u(i: Int) = b[i].toInt() and 0xFF
        if (b.size >= 2 && u(0) == 0x59) button = ButtonEvent(u(1), now)
        var i = 0
        var any = false
        while (i < b.size) {
            when (u(i)) {
                0x41 -> if (i + 1 < b.size) { val v = u(i + 1); t = t.copy(speedKmh = if (v == 255) 0 else v); i += 3; any = true } else i++
                0x52 -> if (i + 2 < b.size) { t = t.copy(rpm = u(i + 1) * 256 + u(i + 2)); i += 3; any = true } else i++
                0x50 -> if (i + 1 < b.size) { t = t.copy(gear = u(i + 1)); i += 2; any = true } else i++
                0x4F -> if (i + 3 < b.size) { t = t.copy(odometerKm = (u(i + 1) shl 16) or (u(i + 2) shl 8) or u(i + 3)); i += 5; any = true } else i++
                0x46 -> if (i + 1 < b.size) { t = t.copy(fuelRaw = u(i + 1)); i += 2; any = true } else i++
                // 'G' instant mileage: (b1<<8|b2)/10 km/L; b3 = unit flag. Skip the invalid sentinels.
                0x47 -> if (i + 3 < b.size) {
                    val v = (u(i + 1) shl 8) or u(i + 2)
                    if (v != 0xFFFF && v != 255) t = t.copy(mileageKmLx10 = v)
                    i += 4; any = true
                } else i++
                // 'C' distance-to-empty (range left) in km.
                0x43 -> if (i + 2 < b.size) { t = t.copy(dteKm = (u(i + 1) shl 8) or u(i + 2)); i += 3; any = true } else i++
                else -> i++
            }
        }
        if (any) t = t.copy(lastRxMs = now)
        return t to button
    }

    fun hex(b: ByteArray): String = b.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
