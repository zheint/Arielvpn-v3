package top.cloudgateapp.arielvpn3

/** Shared VPN state between the service and the single Activity. */
object VpnState {
    enum class Status { STOPPED, STARTING, STARTED, STOPPING, ERROR }

    @Volatile
    var status: Status = Status.STOPPED

    @Volatile
    var errorMessage: String? = null

    val isConnected: Boolean get() = status == Status.STARTED
    val isBusy: Boolean get() = status == Status.STARTING || status == Status.STOPPING
}
