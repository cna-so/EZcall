package app.ezcall.android

import android.app.Activity
import android.app.ActivityManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

internal enum class LinkStage(val label: String) {
    PREREQUISITES("ez_link_check_ready"), DISCOVERY("ez_link_check_discovery"),
    GATT("ez_link_check_gatt"), SERVICES("ez_link_check_services"),
    AUTHENTICATION("ez_link_check_auth"), ROUND_TRIP("ez_link_check_round_trip")
}

internal enum class LinkIssue(val label: String) {
    BLUETOOTH_OFF("ez_link_check_bluetooth_off"), PERMISSION_DENIED("ez_link_check_permission"),
    NOT_PAIRED("ez_link_check_not_paired"), PAUSED("ez_link_check_paused"),
    RELAY_OFF("ez_link_check_relay_off"), LOCATION_OFF("ez_link_check_location"),
    SCAN_FAILED("ez_link_check_scan_failed"), GATT_FAILED("ez_link_check_gatt_failed"),
    SERVICES_FAILED("ez_link_check_services_failed"), AUTH_FAILED("ez_link_check_auth_failed"),
    LINK_LOST("ez_link_check_link_lost"), TIMEOUT("ez_link_check_timeout"),
    SEND_FAILED("ez_link_check_send_failed")
}

internal data class LinkSignal(val stage: LinkStage, val issue: LinkIssue? = null, val status: Int? = null)

internal data class LinkAttempt(val signal: LinkSignal, val elapsedMs: Long, val milestones: List<LinkStage>) {
    fun summary(context: Context, number: Int): String {
        val result = signal.issue?.let { context.linkCheckText(it.label) } ?: context.linkCheckText("ez_test_passed")
        val detail = signal.status?.let { "$result ($it)" } ?: result
        return context.linkCheckText("ez_link_check_attempt", number, context.linkCheckText(signal.stage.label), detail, elapsedMs)
    }

    fun json() = JSONObject().put("stage", signal.stage.name.lowercase()).put("elapsed_ms", elapsedMs)
        .put("milestones", JSONArray(milestones.map { it.name.lowercase() }))
        .put("error", signal.issue?.name?.lowercase()).put("status", signal.status)
}

internal object ConnectionCheck {
    private val handler = Handler(Looper.getMainLooper())
    private var send: ((String) -> Boolean)? = null
    private var reconnect: (() -> Unit)? = null
    private var changed: (() -> Unit)? = null
    private var request: String? = null
    private var sentAt = 0L
    private var profile: JSONObject? = null
    private var started = 0L
    private var last = LinkSignal(LinkStage.DISCOVERY)
    private var failure: LinkSignal? = null
    private val milestones = linkedSetOf<LinkStage>()
    private val results = mutableListOf<LinkAttempt>()
    val running get() = send != null
    val stage get() = if (request != null) LinkStage.ROUND_TRIP else last.stage

    fun start(context: Context, role: String, nearby: Boolean, blocked: LinkIssue?,
              ping: (String) -> Boolean, reconnect: () -> Unit, changed: () -> Unit) {
        if (running) return
        results.clear()
        profile = profile(context, role, nearby)
        this.changed = changed
        send = ping
        this.reconnect = reconnect
        begin()
        if (blocked != null) finish(LinkSignal(LinkStage.PREREQUISITES, blocked), retry = false) else poll.run()
    }

    fun signal(stage: LinkStage, issue: LinkIssue? = null, status: Int? = null) {
        val signal = LinkSignal(stage, issue, status?.takeIf { it in 0..65_535 })
        val updated = signal != last
        last = signal
        if (!running) return
        milestones += stage
        if (issue == null && (failure?.stage?.ordinal ?: stage.ordinal) < stage.ordinal) failure = null
        if (issue != null) failure = last
        if (updated) changed?.invoke()
    }

    fun reply(id: String) {
        if (request == id) finish(LinkSignal(LinkStage.ROUND_TRIP), retry = false)
    }

    fun detail(context: Context): String? {
        val lines = results.mapIndexed { index, attempt -> attempt.summary(context, index + 1) }
        val progress = if (running) listOf(context.linkCheckText("ez_link_check_testing", context.linkCheckText(stage.label))) else emptyList()
        return (lines + progress).takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    fun report(): ByteArray? = profile?.takeIf { !running && results.isNotEmpty() }?.let {
        JSONObject().put("schema", 2).put("test", it).put("attempts", JSONArray(results.map(LinkAttempt::json)))
            .toString().toByteArray(Charsets.UTF_8)
    }

    private val poll = object : Runnable {
        override fun run() {
            val ping = send ?: return
            if (request == null) {
                val id = UUID.randomUUID().toString()
                if (runCatching { ping(id) }.getOrElse {
                        signal(LinkStage.ROUND_TRIP, LinkIssue.SEND_FAILED)
                        false
                    }) {
                    request = id
                    sentAt = SystemClock.elapsedRealtime()
                    failure = null
                    milestones += LinkStage.ROUND_TRIP
                    changed?.invoke()
                }
            }
            val waitSince = if (request == null) started else sentAt
            val waitFor = if (request == null) 16_000 else 6_000
            if (SystemClock.elapsedRealtime() - waitSince >= waitFor) {
                val timeout = failure ?: LinkSignal(stage, LinkIssue.TIMEOUT)
                finish(timeout, retry = results.isEmpty())
            } else {
                handler.postDelayed(this, 250)
            }
        }
    }

    private fun begin() {
        started = SystemClock.elapsedRealtime()
        milestones.clear()
        milestones += last.stage
        failure = null
        request = null
        changed?.invoke()
    }

    private fun finish(result: LinkSignal, retry: Boolean) {
        handler.removeCallbacks(poll)
        val elapsed = (SystemClock.elapsedRealtime() - started).coerceIn(0, 120_000)
        results += LinkAttempt(result, elapsed, (milestones + result.stage).toList())
        request = null
        if (retry) {
            begin()
            runCatching { reconnect?.invoke() }
            handler.post(poll)
        } else {
            send = null
            reconnect = null
            val listener = changed
            changed = null
            listener?.invoke()
        }
    }

    private fun profile(context: Context, role: String, nearby: Boolean): JSONObject {
        val power = context.getSystemService(PowerManager::class.java)
        val activity = context.getSystemService(ActivityManager::class.java)
        val bluetooth = context.getSystemService(BluetoothManager::class.java).adapter
        val app = context.packageManager.getPackageInfo(context.packageName, 0)
        return JSONObject().put("role", role).put("model", Build.MODEL).put("os", Build.VERSION.RELEASE)
            .put("app", app.versionName).put("bluetooth_on", runCatching { bluetooth?.isEnabled }.getOrNull())
            .put("nearby_permission", nearby).put("power_save", power.isPowerSaveMode)
            .put("battery_optimized", !power.isIgnoringBatteryOptimizations(context.packageName))
            .put("background_restricted", if (Build.VERSION.SDK_INT >= 28) activity.isBackgroundRestricted else null)
    }
}

private fun Context.linkCheckText(name: String, vararg args: Any) =
    getString(resources.getIdentifier(name, "string", packageName), *args)

internal fun Activity.confirmConnectionTestReport(report: ByteArray) {
    ModalSheetBuilder(this).setTitle(linkCheckText("ez_link_check_send"))
        .setMessage(linkCheckText("ez_link_check_consent"))
        .setNegativeButton(linkCheckText("ez_cancel"), null)
        .setPositiveButton(linkCheckText("ez_link_check_send")) { _, _ ->
            Thread {
                val sent = runCatching { uploadDiagnosticReport(report) }.getOrDefault(false)
                runOnUiThread {
                    if (!isDestroyed) Toast.makeText(this, linkCheckText(if (sent) "ez_link_check_sent"
                        else "ez_link_check_failed"), Toast.LENGTH_LONG).show()
                }
            }.start()
        }.show()
}

internal fun uploadDiagnosticReport(report: ByteArray): Boolean {
    val connection = URL("https://ezcall-push.chbkn.dev/v1/reports").openConnection() as HttpURLConnection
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
