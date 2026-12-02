package com.tvsdash.app.ble

import com.tvsdash.app.ui.components.BikeModel

/**
 * What dialect each TVS cluster family speaks, and how far this app can talk to
 * it. Lets the connection layer pick the right protocol from the bike the rider
 * chose in the picker, and — crucially — tell the rider the *truth* about an
 * unsupported cluster instead of a blank "Unsupported dash".
 *
 * Grounded in the decompiled official app (ble-research/legacy-userie.md +
 * newsdk.md). Three realities constrain us:
 *  1. The legacy per-family GATT service UUIDs are **server-provisioned** and
 *     are NOT in the app — so a legacy cluster can only be added after a live
 *     GATT capture from that physical bike (which is exactly how N112 was added).
 *  2. Four TFT families (RR 310 / RTR 310 / RTR 2V / Ronin) **encrypt** their
 *     BLE payload with a per-model key we deliberately do not carry — not
 *     interoperable without it.
 *  3. The 2018 Ntorq uses Bluetooth **Classic SPP**, a different transport.
 *
 * Only the newer unified "ENTORQ" stack (service 5456534D-…) has a known,
 * hardcoded UUID, so it is the one non-N112 dialect we can actually attempt.
 */
enum class ClusterDialect {
    /** N112 / apache112 LCD — plaintext ASCII on 5500. Verified on a real bike. */
    ASCII_N112,
    /** Newer unified binary stack on 5456534D (Ntorq/Jupiter/Raider/iQube/TVS X/newer Apache). */
    ENTORQ_BINARY,
    /** Legacy TFT cluster whose BLE payload is AES-encrypted per model. Not supported. */
    LEGACY_ENCRYPTED,
    /** Bluetooth Classic SPP transport (2018 Ntorq). Not supported here. */
    CLASSIC_SPP,
}

enum class SupportLevel {
    /** Confirmed working on a real bike. */
    VERIFIED,
    /** Protocol implemented from the official app but never tested on this cluster. */
    EXPERIMENTAL,
    /** Blocked: the cluster encrypts its link and we don't carry the key. */
    NEEDS_KEY,
    /** Blocked: needs a different (classic Bluetooth) transport. */
    NEEDS_CLASSIC_BT,
}

data class ClusterSupport(
    val dialect: ClusterDialect,
    val level: SupportLevel,
    /** Byte-layout family for the binary decoder (null for non-binary). */
    val variant: TvsBinaryProtocol.Variant? = null,
    /** One-line, rider-facing explanation shown when we can't fully connect. */
    val note: String,
) {
    val canConnect: Boolean get() = level == SupportLevel.VERIFIED || level == SupportLevel.EXPERIMENTAL
}

/** How far this app can talk to the cluster of the bike the rider picked. */
fun BikeModel.clusterSupport(): ClusterSupport = when (this) {
    BikeModel.RTR_160, BikeModel.RTR_200 ->
        ClusterSupport(ClusterDialect.ASCII_N112, SupportLevel.VERIFIED, note = "Verified cluster.")

    BikeModel.NTORQ_125, BikeModel.NTORQ_150 ->
        ClusterSupport(ClusterDialect.ENTORQ_BINARY, SupportLevel.EXPERIMENTAL, TvsBinaryProtocol.Variant.NTORQ,
            "Experimental: Ntorq cluster, not yet tested on a real bike.")
    BikeModel.RAIDER_125 ->
        ClusterSupport(ClusterDialect.ENTORQ_BINARY, SupportLevel.EXPERIMENTAL, TvsBinaryProtocol.Variant.RAIDER,
            "Experimental: Raider cluster, not yet tested on a real bike.")
    BikeModel.JUPITER_125 ->
        ClusterSupport(ClusterDialect.ENTORQ_BINARY, SupportLevel.EXPERIMENTAL, TvsBinaryProtocol.Variant.JUPITER,
            "Experimental: Jupiter cluster, not yet tested on a real bike.")
    BikeModel.IQUBE, BikeModel.TVS_X ->
        ClusterSupport(ClusterDialect.ENTORQ_BINARY, SupportLevel.EXPERIMENTAL, TvsBinaryProtocol.Variant.EV,
            "Experimental: EV cluster — live charge/range only, not yet tested on a real bike.")

    BikeModel.RR_310 ->
        ClusterSupport(ClusterDialect.LEGACY_ENCRYPTED, SupportLevel.NEEDS_KEY,
            note = "RR 310 cluster encrypts its Bluetooth link — not supported.")
    BikeModel.RTR_310 ->
        ClusterSupport(ClusterDialect.LEGACY_ENCRYPTED, SupportLevel.NEEDS_KEY,
            note = "RTR 310 cluster encrypts its Bluetooth link — not supported.")
    BikeModel.RONIN ->
        ClusterSupport(ClusterDialect.LEGACY_ENCRYPTED, SupportLevel.NEEDS_KEY,
            note = "Ronin cluster encrypts its Bluetooth link — not supported.")
    BikeModel.RTR_160_2V, BikeModel.RTR_180 ->
        ClusterSupport(ClusterDialect.LEGACY_ENCRYPTED, SupportLevel.NEEDS_KEY,
            note = "This RTR 2V cluster encrypts its Bluetooth link — not supported.")

    BikeModel.NTORQ_CLASSIC ->
        ClusterSupport(ClusterDialect.CLASSIC_SPP, SupportLevel.NEEDS_CLASSIC_BT,
            note = "The 2018 Ntorq pairs over Bluetooth Classic (SPP), not BLE — not supported here.")
}
