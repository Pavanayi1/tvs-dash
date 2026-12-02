package com.tvsdash.app.ble

/**
 * Maneuver and notification icon tables, and the dash text-field length
 * limits, shared by the UI and the TVS protocol mapping ([TvsProtocol]).
 *
 * The icon enums are a generic turn-by-turn vocabulary (straight, slight/
 * sharp left-right, keep left/right, roundabout exits, start/arrive, …);
 * [TvsProtocol.pictoFor] maps them onto the pictogram codes the TVS Apache
 * SmartXonnect cluster actually renders.
 */
object DashProtocol {

    private fun uuid(suffix: String) = java.util.UUID.fromString("71ced1ac-$suffix-44f5-9454-806ff70b3e02")

    // Center-slot keys. These identify the dash's distance / road / info / ETA /
    // remaining-distance text fields; the TVS mapping routes guidance by them.
    val TURN_DISTANCE: java.util.UUID = uuid("0705")
    val TURN_INFO: java.util.UUID = uuid("0706")
    val TURN_ROAD: java.util.UUID = uuid("0707")
    val ETA: java.util.UUID = uuid("0708")
    val REMAINING_DISTANCE: java.util.UUID = uuid("0709")

    /** Standard Client Characteristic Configuration Descriptor (enable notify/indicate). */
    val CCCD: java.util.UUID = java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    enum class TurnIcon(val binary: Int) {
        UNKNOWN(0), UNDEFINED(1), GO_STRAIGHT(2), UTURN_RIGHT(3), UTURN_LEFT(4),
        KEEP_RIGHT(5), LIGHT_RIGHT(6), QUITE_RIGHT(7), HEAVY_RIGHT(8), KEEP_MIDDLE(9),
        KEEP_LEFT(10), LIGHT_LEFT(11), QUITE_LEFT(12), HEAVY_LEFT(13),
        ENTER_HIGHWAY_RIGHT_LANE(14), ENTER_HIGHWAY_LEFT_LANE(15),
        LEAVE_HIGHWAY_RIGHT_LANE(16), LEAVE_HIGHWAY_LEFT_LANE(17),
        HIGHWAY_KEEP_RIGHT(18), HIGHWAY_KEEP_LEFT(19),
        START(20), END(21), FERRY(22), PASS_STATION(23), HEAD_TO(24), CHANGE_LINE(25),
        RAB_SECT_1_RH(26), RAB_SECT_2_RH(27), RAB_SECT_3_RH(28), RAB_SECT_4_RH(29),
        RAB_SECT_5_RH(30), RAB_SECT_6_RH(31), RAB_SECT_7_RH(32), RAB_SECT_8_RH(33),
        RAB_SECT_9_RH(34), RAB_SECT_10_RH(35), RAB_SECT_11_RH(36), RAB_SECT_12_RH(37),
        RAB_SECT_13_RH(38), RAB_SECT_14_RH(39), RAB_SECT_15_RH(40), RAB_SECT_16_RH(41),
        RAB_SECT_1_LH(42), RAB_SECT_2_LH(43), RAB_SECT_3_LH(44), RAB_SECT_4_LH(45),
        RAB_SECT_5_LH(46), RAB_SECT_6_LH(47), RAB_SECT_7_LH(48), RAB_SECT_8_LH(49),
        RAB_SECT_9_LH(50), RAB_SECT_10_LH(51), RAB_SECT_11_LH(52), RAB_SECT_12_LH(53),
        RAB_SECT_13_LH(54), RAB_SECT_14_LH(55), RAB_SECT_15_LH(56), RAB_SECT_16_LH(57);

        companion object {
            fun fromBinary(b: Int): TurnIcon = entries.firstOrNull { it.binary == b } ?: UNKNOWN
        }
    }

    enum class NotificationIcon(val binary: Int) {
        UNKNOWN(0), NOTIFICATION_REROUTING(1), NOTIFICATION_WAYPOINT(2), TARGET_REACHED(3),
        GPS_LOST(4), WARNING(5), INFORMATION(6), SPEED(7);

        companion object {
            fun fromBinary(b: Int): NotificationIcon = entries.firstOrNull { it.binary == b } ?: UNKNOWN
        }
    }

    /** The four d-pad positions the on-screen state machine understands. */
    enum class HandlebarButton(val bitIndex: Int) { SET(0), BACK(1), DOWN(2), UP(3) }

    /** Field visibility flag used by the UI preview screens. */
    enum class Visibility(val binary: Int) {
        UNKNOWN(-1), FULL(3), HALF(2), OFF(1)
    }

    // Dash center-slot text-field length limits.
    const val TURN_DISTANCE_MAX = 8
    const val TURN_INFO_MAX = 16
    const val TURN_ROAD_MAX = 32
    const val ETA_MAX = 8
    const val REMAINING_DISTANCE_MAX = 8
}
