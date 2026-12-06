package dev.hermeskotlin.core.network

/**
 * Whether this device has a network at all. A socket's own error only speaks for the address it tried (a missing
 * route to a VPN's addresses says nothing of the local network), so this decides when nothing could answer anywhere.
 */
fun interface DeviceNetwork {

    /** False only when the device has no network; true when it has one, or can't tell. */
    fun online(): Boolean

    companion object {
        /** For a platform that can't tell: always online, so a failure is put down to the address alone. */
        val Unknown = DeviceNetwork { true }
    }
}
