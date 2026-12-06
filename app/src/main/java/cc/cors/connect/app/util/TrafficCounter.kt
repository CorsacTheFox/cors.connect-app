package cc.cors.connect.app.util

import android.content.Context
import android.net.TrafficStats
import cc.cors.connect.app.App
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Traffic that went through the app while the tunnel was up, per day and per
 * month. Xray-core runs in this process, so the app UID's byte counters are
 * the tunnel traffic (plus the app's own small API calls).
 */
object TrafficCounter {
    private var lastTotal = -1L

    private fun store() = App.instance.getSharedPreferences("traffic_counter", Context.MODE_PRIVATE)

    private fun uidTotal(): Long {
        val uid = android.os.Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        if (rx < 0 || tx < 0) return -1L
        return rx + tx
    }

    /** Tunnel came up: start counting from the current byte counters. */
    @Synchronized
    fun begin() {
        lastTotal = uidTotal()
    }

    /** Adds the bytes moved since the previous sample. */
    @Synchronized
    fun sample() {
        val total = uidTotal()
        if (total < 0) return
        if (lastTotal in 0..total) add(total - lastTotal)
        lastTotal = total
    }

    @Synchronized
    fun end() {
        sample()
        lastTotal = -1L
    }

    private fun dayKey() = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
    private fun monthKey() = dayKey().substring(0, 6)

    private fun add(delta: Long) {
        if (delta <= 0) return
        val s = store()
        val day = dayKey()
        val month = monthKey()
        val dayBytes = if (s.getString("day", "") == day) s.getLong("day_bytes", 0L) else 0L
        val monthBytes = if (s.getString("month", "") == month) s.getLong("month_bytes", 0L) else 0L
        s.edit()
            .putString("day", day).putLong("day_bytes", dayBytes + delta)
            .putString("month", month).putLong("month_bytes", monthBytes + delta)
            .apply()
    }

    fun today(): Long = store().let { if (it.getString("day", "") == dayKey()) it.getLong("day_bytes", 0L) else 0L }

    fun thisMonth(): Long = store().let { if (it.getString("month", "") == monthKey()) it.getLong("month_bytes", 0L) else 0L }

    fun format(bytes: Long): String {
        var value = bytes.toDouble()
        var unit = 0
        val units = listOf("B", "KB", "MB", "GB", "TB")
        while (value >= 1024.0 && unit < units.size - 1) { value /= 1024.0; unit++ }
        return if (unit == 0) "$bytes B" else String.format(Locale.US, "%.1f %s", value, units[unit])
    }
}
