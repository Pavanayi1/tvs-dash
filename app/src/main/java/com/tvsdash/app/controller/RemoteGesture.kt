package com.tvsdash.app.controller

import com.tvsdash.app.ble.BccuProtocol.HandlebarButton

/** A recognised handlebar gesture: which button, and how it was pressed. */
enum class GestureKind { SINGLE, DOUBLE, LONG }

data class RemoteGesture(val button: HandlebarButton, val kind: GestureKind)
