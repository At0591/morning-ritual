package expo.modules.alarmscheduler

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * RingLog: what was booked with Android and what really fired.
 *
 * JS compares the two to tell the user plainly when an alarm did not ring
 * (the missed-alarm card). It lives in its own SharedPreferences file because
 * cancelAllAlarms() clears the scheduler's file completely.
 *
 * Both lists keep the newest MAX_ENTRIES entries.
 */
object RingLog {
  private const val PREFS = "alarm_ring_log"
  private const val KEY_EXPECTED = "expected"
  private const val KEY_FIRED = "fired"
  private const val MAX_ENTRIES = 40

  /** An alarm was booked for `at`. Replaces any future booking with the same ID. */
  @JvmStatic
  fun addExpected(context: Context, taskId: String, at: Long) {
    val now = System.currentTimeMillis()
    val kept = read(context, KEY_EXPECTED).filter { !(it.first == taskId && it.second > now) }
    write(context, KEY_EXPECTED, kept + (taskId to at))
  }

  /** Alarms cancelled before they were due are no longer expected to ring. */
  @JvmStatic
  fun removeFutureExpected(context: Context, taskId: String?) {
    val now = System.currentTimeMillis()
    val kept = read(context, KEY_EXPECTED).filter { !(it.second > now && (taskId == null || it.first == taskId)) }
    write(context, KEY_EXPECTED, kept)
  }

  @JvmStatic
  fun addFired(context: Context, taskId: String, at: Long) {
    write(context, KEY_FIRED, read(context, KEY_FIRED) + (taskId to at))
  }

  @JvmStatic
  fun snapshot(context: Context): Map<String, Any> = mapOf(
    KEY_EXPECTED to read(context, KEY_EXPECTED).map { mapOf("taskId" to it.first, "at" to it.second) },
    KEY_FIRED to read(context, KEY_FIRED).map { mapOf("taskId" to it.first, "at" to it.second) },
  )

  private fun read(context: Context, key: String): List<Pair<String, Long>> {
    val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, null) ?: return emptyList()
    return try {
      val arr = JSONArray(raw)
      (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        o.getString("taskId") to o.getLong("at")
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  private fun write(context: Context, key: String, entries: List<Pair<String, Long>>) {
    val arr = JSONArray()
    entries.sortedBy { it.second }.takeLast(MAX_ENTRIES).forEach { (taskId, at) ->
      arr.put(JSONObject().put("taskId", taskId).put("at", at))
    }
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
  }
}
