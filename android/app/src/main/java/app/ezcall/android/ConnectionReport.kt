package app.ezcall.android

import android.content.Context

internal object ConnectionReport {
    fun upload(context: Context): Boolean = uploadDiagnosticReport(DeviceProfile.cloudReport(context))
}
