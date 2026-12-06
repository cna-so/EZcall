package app.ezcall.android

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL

internal object ConnectionReport {
    private val endpoint = URL("https://ezcall-push.chbkn.dev/v1/reports")

    fun upload(context: Context): Boolean {
        val report = DeviceProfile.cloudReport(context)
        val connection = endpoint.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 9_000
            connection.setRequestProperty("Content-Type", "application/json")
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(report.size)
            connection.outputStream.use { it.write(report) }
            return connection.responseCode == HttpURLConnection.HTTP_NO_CONTENT
        } finally {
            connection.disconnect()
        }
    }
}
