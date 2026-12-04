package app.ezcall.android

/** A user choice or guided trial stays fixed. Automatic can try the other route once per call. */
internal data class CallAudioRoute(val callId: String, val normal: Boolean, val canSwitch: Boolean) {
    fun alternate(): CallAudioRoute? = if (canSwitch) copy(normal = !normal, canSwitch = false) else null

    companion object {
        // shortcut: restrict the Normal workaround to the confirmed firmware until more builds are tested.
        fun prefersNormal(model: String, build: String) = model == "SM-A055F" && build == "A055FXXUJDZJ1"

        fun initial(callId: String, normalOnly: Boolean, trial: RealCallAudioTest.Mode?, model: String, build: String,
                    supportsRedirect: Boolean = true) =
            CallAudioRoute(callId, normal = !supportsRedirect || trial != RealCallAudioTest.Mode.REDIRECT,
                canSwitch = supportsRedirect && trial == null && !normalOnly && !prefersNormal(model, build))
    }
}
