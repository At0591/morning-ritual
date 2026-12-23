package expo.modules.alarmscheduler

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.pow

/**
 * AlarmRingService: rings the alarm like a real clock app.
 *
 * Before this service, the only sound was the notification's own sound. That
 * plays once, and Vivo/iQOO/Xiaomi let users (and defaults) mute app
 * notification sounds, so alarms fired silently. This foreground service:
 *   - plays the chosen tone (or the phone's default alarm tone) in a loop on
 *     the ALARM audio stream, which notification settings don't mute
 *   - vibrates in a repeating pattern
 *   - holds a partial wake lock so the CPU stays up while ringing
 *   - shows an ongoing alarm notification with a full-screen intent that opens
 *     the app over the lock screen (see EXTRA_FROM_ALARM)
 * It stops when JS calls stopRinging() (ritual done, skipped or snoozed) or
 * after MAX_RING_MS as a safety net.
 *
 * Two guards so the alarm is heard:
 *   - If nobody touches the ringing screen for UNTOUCHED_BOOST_MS, the phone's
 *     alarm volume rises evenly to full over BOOST_MS (restored
 *     when the alarm stops). A low alarm volume setting would otherwise make
 *     the gentle ramp inaudible.
 *   - The tone always plays on the phone's own speaker, even with earbuds or a
 *     Bluetooth headset connected (Android 9+).
 */
class AlarmRingService : Service() {

  // The tune plays on ExoPlayer, which loops without a gap. MediaPlayer pauses
  // for a moment at every repeat, so it is only the backup.
  private var tunePlayer: ExoPlayer? = null
  private var player: MediaPlayer? = null
  private val tuneWatchdog = Runnable {
    if (tunePlayer != null && tunePlayer?.isPlaying != true) useBackup("the tune did not start")
  }
  private var backupUri: String? = null
  private var vibrator: Vibrator? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private val handler = Handler(Looper.getMainLooper())
  private val autoStop = Runnable { stopRingingAndSelf() }

  // Gentle start: the tone begins quiet and rises to full over RAMP_MS.
  // While the user does the wake check it drops to a whisper (quiet mode).
  private var volume = START_VOLUME
  private var quiet = false

  // Untouched guard: set once the user reaches the wake check (setQuiet(true)).
  private var touched = false
  private var originalAlarmVolume = -1
  private var boostedTo = -1
  private val boostStep = Runnable { raiseAlarmVolume() }

  // The phone's volume only moves in steps people can hear. Each step up is
  // hidden by turning the tune down by the same amount, then easing it back.
  private var trimDb = 0f
  private var trimPerTickDb = 0f
  private val trimStep = object : Runnable {
    override fun run() {
      trimDb = (trimDb + trimPerTickDb).coerceAtMost(0f)
      applyVolume(if (quiet) QUIET_VOLUME else volume)
      if (trimDb < 0f) handler.postDelayed(this, RAMP_TICK_MS)
    }
  }
  private val rampStep = object : Runnable {
    override fun run() {
      if (quiet) return
      volume = (volume + RAMP_INCREMENT).coerceAtMost(1f)
      applyVolume(volume)
      if (volume < 1f) handler.postDelayed(this, RAMP_TICK_MS)
    }
  }

  override fun onCreate() {
    super.onCreate()
    instance = this
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun applyVolume(level: Float) {
    val v = level * 10f.pow(trimDb / 20f)
    try {
      tunePlayer?.volume = v
      player?.setVolume(v, v)
    } catch (_: Exception) {
    }
  }

  /** Quiet while the wake check is on screen; back to rising if it's left alone. */
  fun applyQuiet(on: Boolean) {
    handler.post {
      if (!isRinging || quiet == on) return@post
      quiet = on
      if (on) {
        touched = true
        handler.removeCallbacks(boostStep)
      }
      handler.removeCallbacks(rampStep)
      if (on) {
        applyVolume(QUIET_VOLUME)
        vibrator?.cancel()
        vibrator = null
      } else {
        applyVolume(volume)
        startVibration()
        if (volume < 1f) handler.postDelayed(rampStep, RAMP_TICK_MS)
      }
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val taskId = intent?.getStringExtra(AlarmSchedulerModule.EXTRA_TASK_ID) ?: "alarm"
    val taskText = intent?.getStringExtra(AlarmSchedulerModule.EXTRA_TASK_TEXT) ?: ""
    val soundUri = intent?.getStringExtra(AlarmSchedulerModule.EXTRA_SOUND_URI)

    val notification = buildNotification(taskId, taskText)
    try {
      // systemExempted (Android 14+): for alarm apps holding an exact-alarm
      // permission. Older versions don't have the type; 0 = manifest default.
      val type = if (Build.VERSION.SDK_INT >= 34) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
      } else {
        0
      }
      ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    } catch (e: Exception) {
      // Still show the alarm so the user sees something, and keep trying to ring.
      Log.e(TAG, "startForeground failed: ${e.message}")
      notificationManager().notify(NOTIFICATION_ID, notification)
    }

    // A second start (e.g. JS asks to ring while the native alarm already rings)
    // must not restart the tone from the beginning or stack players.
    if (!isRinging) {
      // Before isRinging is set, or a leftover from a killed ring is skipped.
      restoreLeftoverVolume(this)
      isRinging = true
      acquireWakeLock()
      startSound(soundUri)
      startVibration()
      openWakeScreenIfAllowed(taskId)
      handler.postDelayed(boostStep, UNTOUCHED_BOOST_MS)
    }
    handler.removeCallbacks(autoStop)
    handler.postDelayed(autoStop, MAX_RING_MS)
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    releaseEverything()
    if (instance === this) instance = null
    super.onDestroy()
  }

  private fun stopRingingAndSelf() {
    releaseEverything()
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  private fun releaseEverything() {
    handler.removeCallbacks(autoStop)
    handler.removeCallbacks(rampStep)
    handler.removeCallbacks(boostStep)
    handler.removeCallbacks(trimStep)
    handler.removeCallbacks(tuneWatchdog)
    trimDb = 0f
    tunePlayer?.release()
    tunePlayer = null
    restoreAlarmVolume()
    quiet = false
    touched = false
    volume = START_VOLUME
    try {
      player?.stop()
    } catch (_: Exception) {
    }
    player?.release()
    player = null
    vibrator?.cancel()
    vibrator = null
    if (wakeLock?.isHeld == true) wakeLock?.release()
    wakeLock = null
    isRinging = false
  }

  private fun startSound(soundUri: String?) {
    volume = START_VOLUME
    handler.removeCallbacks(rampStep)
    handler.postDelayed(rampStep, RAMP_TICK_MS)
    if (soundUri.isNullOrBlank() || !startTune(soundUri)) startBackup(soundUri)
  }

  /** Loop the chosen tune without a gap. False if it could not be set up. */
  @OptIn(UnstableApi::class)
  private fun startTune(soundUri: String): Boolean {
    backupUri = soundUri
    return try {
      val exo = ExoPlayer.Builder(this).build()
      tunePlayer = exo
      exo.setAudioAttributes(
        androidx.media3.common.AudioAttributes.Builder()
          .setUsage(C.USAGE_ALARM)
          .setContentType(C.AUDIO_CONTENT_TYPE_SONIFICATION)
          .build(),
        /* handleAudioFocus= */ false
      )
      phoneSpeaker()?.let { exo.setPreferredAudioDevice(it) }
      exo.addListener(object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) = useBackup("${error.errorCodeName}")
      })
      exo.repeatMode = Player.REPEAT_MODE_ONE
      exo.setMediaItem(MediaItem.fromUri(soundUri))
      applyVolume(volume)
      exo.prepare()
      exo.play()
      handler.postDelayed(tuneWatchdog, TUNE_START_LIMIT_MS)
      Log.i(TAG, "ringing with $soundUri (rising from $START_VOLUME over ${RAMP_MS / 1000}s)")
      true
    } catch (e: Exception) {
      Log.w(TAG, "could not play $soundUri: ${e.message}")
      tunePlayer?.release()
      tunePlayer = null
      false
    }
  }

  /** The alarm must ring whatever happens to the tune. */
  private fun useBackup(reason: String) {
    if (tunePlayer == null || !isRinging) return
    Log.w(TAG, "$reason: using the backup player")
    handler.removeCallbacks(tuneWatchdog)
    tunePlayer?.release()
    tunePlayer = null
    startBackup(backupUri)
  }

  private fun startBackup(soundUri: String?) {
    val candidates = mutableListOf<Uri>()
    if (!soundUri.isNullOrBlank()) candidates.add(Uri.parse(soundUri))
    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)?.let { candidates.add(it) }
    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)?.let { candidates.add(it) }

    for (uri in candidates) {
      val mp = MediaPlayer()
      try {
        mp.setAudioAttributes(
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        )
        mp.setDataSource(this, uri)
        preferPhoneSpeaker(mp)
        mp.isLooping = true
        mp.prepare()
        player = mp
        applyVolume(if (quiet) QUIET_VOLUME else volume)
        mp.start()
        Log.i(TAG, "backup player ringing with $uri")
        return
      } catch (e: Exception) {
        Log.w(TAG, "could not play $uri: ${e.message}")
        player = null
        mp.release()
      }
    }
    Log.e(TAG, "no playable alarm sound; vibration only")
  }

  /** Nobody touched the alarm: raise the phone's alarm volume one step, then book the next. */
  private fun raiseAlarmVolume() {
    if (!isRinging || touched || quiet) return
    try {
      val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
      val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
      val now = audio.getStreamVolume(AudioManager.STREAM_ALARM)
      if (now >= max) return
      if (originalAlarmVolume < 0) {
        originalAlarmVolume = now
        Log.i(TAG, "untouched for ${UNTOUCHED_BOOST_MS / 1000}s: raising alarm volume $now -> $max")
      } else if (now != boostedTo) {
        // Someone pressed the volume keys, or the phone refused the change.
        Log.i(TAG, "alarm volume is $now, not $boostedTo: no more raising")
        return
      }
      boostedTo = now + 1
      // Saved first: if Android kills the app mid-rise, the next start puts it back.
      saveBoost(this, originalAlarmVolume, boostedTo)

      // Bigger steps get more time, so the sound rises at an even rate.
      val stepDb = (volumeDb(audio, boostedTo) - volumeDb(audio, now)).coerceAtLeast(0.5f)
      val totalDb = (volumeDb(audio, max) - volumeDb(audio, originalAlarmVolume)).coerceAtLeast(1f)
      val stepMs = (BOOST_MS * stepDb / totalDb).toLong().coerceAtLeast(RAMP_TICK_MS)
      trimDb -= stepDb
      trimPerTickDb = -trimDb * RAMP_TICK_MS / stepMs
      applyVolume(volume)
      audio.setStreamVolume(AudioManager.STREAM_ALARM, boostedTo, 0)
      handler.removeCallbacks(trimStep)
      handler.postDelayed(trimStep, RAMP_TICK_MS)
      handler.postDelayed(boostStep, stepMs)
    } catch (e: Exception) {
      // Do Not Disturb policies can refuse volume changes; the tone still plays.
      Log.w(TAG, "could not raise alarm volume: ${e.message}")
    }
  }

  /** How loud a volume setting is on the phone's speaker, in decibels. */
  private fun volumeDb(audio: AudioManager, index: Int): Float {
    val steps = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM) - index
    val even = -steps * EVEN_STEP_DB
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return even
    val real = audio.getStreamVolumeDb(AudioManager.STREAM_ALARM, index, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
    return if (real.isFinite() && real > SILENT_DB) real else even
  }

  private fun restoreAlarmVolume() {
    if (originalAlarmVolume < 0) return
    try {
      val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
      audio.setStreamVolume(AudioManager.STREAM_ALARM, originalAlarmVolume, 0)
      if (audio.getStreamVolume(AudioManager.STREAM_ALARM) == originalAlarmVolume) clearBoost(this)
    } catch (_: Exception) {
    }
    originalAlarmVolume = -1
    boostedTo = -1
  }

  /** Ring on the phone's own speaker even when earbuds or a headset are connected. */
  private fun phoneSpeaker(): AudioDeviceInfo? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
    val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
      .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
  }

  private fun preferPhoneSpeaker(mp: MediaPlayer) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
    try {
      phoneSpeaker()?.let { mp.setPreferredDevice(it) }
    } catch (e: Exception) {
      Log.w(TAG, "could not route to the phone speaker: ${e.message}")
    }
  }

  @Suppress("DEPRECATION")
  private fun startVibration() {
    val v: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
      getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
    if (v == null || !v.hasVibrator()) return
    val pattern = longArrayOf(0, 800, 600)
    val alarmAttributes = AudioAttributes.Builder()
      .setUsage(AudioAttributes.USAGE_ALARM)
      .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
      .build()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      v.vibrate(VibrationEffect.createWaveform(pattern, 0), alarmAttributes)
    } else {
      v.vibrate(pattern, 0)
    }
    vibrator = v
  }

  private fun acquireWakeLock() {
    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MorningRitual:AlarmRing").apply {
      acquire(MAX_RING_MS + 5_000)
    }
  }

  /**
   * Backup for skins (OriginOS, MIUI) that reject full-screen intents even
   * when the user allowed them: with "Display over other apps" an app may
   * start an activity from the background, so open the wake-up screen
   * directly. AlarmSchedulerPackage makes it show over the lock screen.
   */
  private fun openWakeScreenIfAllowed(taskId: String) {
    if (!Settings.canDrawOverlays(this)) return
    try {
      startActivity(buildOpenIntent(taskId))
      Log.i(TAG, "opened wake screen directly")
    } catch (e: Exception) {
      Log.w(TAG, "could not open wake screen directly: ${e.message}")
    }
  }

  private fun buildOpenIntent(taskId: String): Intent =
    (packageManager.getLaunchIntentForPackage(packageName) ?: Intent())
      .apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        putExtra(AlarmSchedulerModule.EXTRA_FROM_ALARM, true)
        putExtra(AlarmSchedulerModule.EXTRA_TASK_ID, taskId)
      }

  private fun notificationManager(): NotificationManager =
    getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

  private fun buildNotification(taskId: String, taskText: String): Notification {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
        description = "Shows while your alarm is ringing"
        // The service plays the sound and vibration itself.
        setSound(null, null)
        enableVibration(false)
        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
      }
      notificationManager().createNotificationChannel(channel)
    }

    val openPi = PendingIntent.getActivity(
      this, REQUEST_CODE_OPEN, buildOpenIntent(taskId),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    val body = "Tap to open KindRise and turn off the alarm"
    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
      .setContentTitle("Time to get up")
      .setContentText(body)
      .setStyle(NotificationCompat.BigTextStyle().bigText(body))
      .setPriority(NotificationCompat.PRIORITY_MAX)
      .setCategory(NotificationCompat.CATEGORY_ALARM)
      .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
      .setFullScreenIntent(openPi, true)
      .setContentIntent(openPi)
      .setOngoing(true)
      .setAutoCancel(false)
      .setSilent(true)
      .build()
  }

  companion object {
    private const val TAG = "AlarmRingService"
    const val CHANNEL_ID = "morning-ritual-ringing"
    const val CHANNEL_NAME = "Alarm ringing"
    const val NOTIFICATION_ID = 2001
    private const val REQUEST_CODE_OPEN = 2002
    /** Safety net: stop ringing after 10 minutes even if nobody responds. */
    const val MAX_RING_MS = 10 * 60 * 1000L

    // Gentle start: 15% of the alarm volume, rising to 100% over 30 seconds.
    private const val START_VOLUME = 0.15f
    private const val QUIET_VOLUME = 0.06f
    private const val RAMP_MS = 30_000L
    private const val RAMP_TICK_MS = 100L
    /** If the tune is not playing by now, ring with the backup player. */
    private const val TUNE_START_LIMIT_MS = 3_000L
    private const val RAMP_INCREMENT = (1f - START_VOLUME) / (RAMP_MS / RAMP_TICK_MS)
    /** Raise the phone's alarm volume if the ringing screen is still untouched after this long. */
    private const val UNTOUCHED_BOOST_MS = 90_000L
    /** How long that rise takes, whatever volume it starts from. */
    private const val BOOST_MS = 30_000L
    /** Used when the phone does not say how loud each volume step is. */
    private const val EVEN_STEP_DB = 3f
    private const val SILENT_DB = -90f

    private const val BOOST_PREFS = "alarm_volume_boost"
    private const val KEY_ORIGINAL = "original"
    private const val KEY_BOOSTED_TO = "boostedTo"

    private fun boostPrefs(context: Context) =
      context.getSharedPreferences(BOOST_PREFS, Context.MODE_PRIVATE)

    /** commit(), not apply(): a kill straight after must not lose it. */
    private fun saveBoost(context: Context, original: Int, boostedTo: Int) {
      boostPrefs(context).edit().putInt(KEY_ORIGINAL, original).putInt(KEY_BOOSTED_TO, boostedTo).commit()
    }

    private fun clearBoost(context: Context) {
      boostPrefs(context).edit().clear().commit()
    }

    /**
     * If the last ring was killed while the volume was raised, put the user's
     * own alarm volume back. Runs when the app opens and before the next ring.
     * A volume that no longer matches ours was changed by the user: leave it.
     */
    @JvmStatic
    fun restoreLeftoverVolume(context: Context) {
      if (isRinging) return
      try {
        val prefs = boostPrefs(context)
        val original = prefs.getInt(KEY_ORIGINAL, -1)
        if (original < 0) return
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val now = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        val boostedTo = prefs.getInt(KEY_BOOSTED_TO, -1)
        // Killed between saving a step and making it: the volume is one below.
        if (now == boostedTo || now == boostedTo - 1) {
          audio.setStreamVolume(AudioManager.STREAM_ALARM, original, 0)
          // Android 17 can ignore the change without an error: keep it for next time.
          if (audio.getStreamVolume(AudioManager.STREAM_ALARM) != original) return
          Log.i(TAG, "last ring was cut off: alarm volume put back from $now to $original")
        }
        clearBoost(context)
      } catch (e: Exception) {
        Log.w(TAG, "could not put the alarm volume back: ${e.message}")
      }
    }

    @Volatile
    private var instance: AlarmRingService? = null

    /** Drop to a whisper while the wake check is on screen (or undo it). */
    @JvmStatic
    fun setQuiet(on: Boolean) {
      instance?.applyQuiet(on)
    }

    @Volatile
    @JvmStatic
    var isRinging: Boolean = false
      private set

    @JvmStatic
    fun start(context: Context, taskId: String, taskText: String, soundUri: String?) {
      val intent = Intent(context, AlarmRingService::class.java).apply {
        putExtra(AlarmSchedulerModule.EXTRA_TASK_ID, taskId)
        putExtra(AlarmSchedulerModule.EXTRA_TASK_TEXT, taskText)
        if (!soundUri.isNullOrBlank()) putExtra(AlarmSchedulerModule.EXTRA_SOUND_URI, soundUri)
      }
      ContextCompat.startForegroundService(context, intent)
    }

    /** stopService is allowed from the background, unlike startService. */
    @JvmStatic
    fun stop(context: Context) {
      context.stopService(Intent(context, AlarmRingService::class.java))
    }
  }
}
