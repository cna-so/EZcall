package app.ezcall.android

/** Snapshots supplied by the UI; unknown SIM state must not be treated as no SIM. */
internal data class GatewaySetupCapabilities(
    val supportsBleAdvertising: Boolean,
    val bluetoothPermissionGranted: Boolean,
    val bluetoothEnabled: Boolean,
    val supportsTelephony: Boolean,
    val simState: SimState,
    val authenticatedReceiverConnected: Boolean
) {
    enum class SimState { UNKNOWN, UNAVAILABLE, READY }
    enum class NextAction {
        UNSUPPORTED_BLUETOOTH, REQUEST_NEARBY, ENABLE_BLUETOOTH, PAIR, CHOOSE_SHARING
    }

    val nextAction: NextAction
        get() = when {
            !supportsBleAdvertising -> NextAction.UNSUPPORTED_BLUETOOTH
            !bluetoothPermissionGranted -> NextAction.REQUEST_NEARBY
            !bluetoothEnabled -> NextAction.ENABLE_BLUETOOTH
            !authenticatedReceiverConnected -> NextAction.PAIR
            else -> NextAction.CHOOSE_SHARING
        }

    // Contacts and pairing remain useful without a SIM. Audio is not a setup prerequisite.
    val cellularAvailable: Boolean
        get() = supportsTelephony && simState == SimState.READY
}
