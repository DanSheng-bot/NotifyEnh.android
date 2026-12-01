package com.dansheng.notifyenh.util

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import com.dansheng.notifyenh.App
import com.dansheng.notifyenh.App.Companion.ALARM_CHANNEL_ID
import com.dansheng.notifyenh.App.Companion.ALARM_NOTIFICATION_ID
import com.dansheng.notifyenh.App.Companion.CHANNEL_ID
import com.dansheng.notifyenh.R
import com.dansheng.notifyenh.data.AppDatabase
import com.dansheng.notifyenh.data.TaskEntity
import com.dansheng.notifyenh.service.NotifyEnhService
import com.dansheng.notifyenh.ui.AlarmActivity
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object AlarmUtils {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val alarmScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _isAlarmRinging = MutableStateFlow(false)
    val isAlarmRinging: StateFlow<Boolean> = _isAlarmRinging.asStateFlow()
    private val _isSnoozed = MutableStateFlow(false)
    val isSnoozed: StateFlow<Boolean> = _isSnoozed.asStateFlow()
    private val _alarmMsgList = MutableStateFlow<PersistentList<String>>(persistentListOf())
    val alarmMsgList: StateFlow<PersistentList<String>> = _alarmMsgList.asStateFlow()

    init {
        loadPersistedState()
    }

    const val ACTION_STOP_ALARM = "com.dansheng.notifyenh.ACTION_STOP_ALARM"
    const val ACTION_SNOOZE_ALARM = "com.dansheng.notifyenh.ACTION_SNOOZE_ALARM"
    const val ACTION_SNOOZE_TRIGGER = "com.dansheng.notifyenh.ACTION_SNOOZE_TRIGGER"
    const val ACTION_STOP_AND_OPEN_APP = "com.dansheng.notifyenh.ACTION_STOP_AND_OPEN_APP"
    const val EXTRA_PACKAGE_NAME = "extra_package_name"

    private var mediaPlayer: MediaPlayer? = null
    private var currentAlarmTaskId: Long? = null
    private val _currentAlarmPackageName = MutableStateFlow<String?>(null)
    val currentAlarmPackageName: StateFlow<String?> = _currentAlarmPackageName.asStateFlow()

    /**
     * 音量键按下广播接收器
     */
    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == "android.media.VOLUME_CHANGED_ACTION") {
                if (_isAlarmRinging.value) {
                    LogUtils.d("Volume key pressed (detected via broadcast), stopping alarm")
                    stopAlarm(isUserDismissed = true)
                }
            }
        }
    }


    private val snoozeRunnable = Runnable {
        currentAlarmTaskId?.let { startAlarm(it) }
    }

    private val timeoutRunnable = Runnable {
        if (mediaPlayer?.isPlaying == true) {
            snoozeAlarm()
        }
    }

    fun startAlarm(taskId: Long) {
        alarmScope.launch {
            val database = AppDatabase.getDatabase(App.instance)
            val taskEntity = withContext(Dispatchers.IO) {
                database.taskDao().getTaskById(taskId)
            }
            taskEntity?.let {
                startAlarm(it)
            }
        }
    }

    fun startAlarm(taskEntity: TaskEntity) {
        currentAlarmTaskId = taskEntity.id
        _currentAlarmPackageName.value = taskEntity.packageName
        if (!_alarmMsgList.value.contains(taskEntity.name)) {
            _alarmMsgList.value = _alarmMsgList.value.adding(taskEntity.name)
        }
        LogUtils.d("Starting alarm for task: ${taskEntity.name}")
        _isSnoozed.value = false
        _isAlarmRinging.value = true
        mainHandler.removeCallbacks(snoozeRunnable)
        mainHandler.removeCallbacks(timeoutRunnable)
        clearSnoozeState()

        val alarmManager = App.instance.getSystemService(AlarmManager::class.java)
        val snoozeIntent = Intent(App.instance, NotifyEnhService::class.java).apply {
            action = ACTION_SNOOZE_TRIGGER
            putExtra("taskId", taskEntity.id)
        }
        val existingSnoozePendingIntent = PendingIntent.getService(
            App.instance,
            ALARM_NOTIFICATION_ID,
            snoozeIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
        )
        existingSnoozePendingIntent?.let { alarmManager?.cancel(it) }

        try {
            if (mediaPlayer == null) {
                mediaPlayer = MediaPlayer()
            } else {
                mediaPlayer?.reset()
            }

            val alarmUri: Uri = taskEntity.alarmRingtone?.toUri()
                ?: (RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))

            mediaPlayer?.apply {
                setDataSource(App.instance, alarmUri)
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                isLooping = true
                prepare()
                start()
                //LogUtils.d("MediaPlayer started with URI: $alarmUri")
            }

            // Vibrate
            val vibrator = App.instance.getSystemService(Vibrator::class.java)
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 500, 500), 0))
            LogUtils.d("Vibration started")

            showAlarmNotification()

            // Register volume observer when alarm starts
            val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            App.instance.registerReceiver(volumeReceiver, filter)
        } catch (e: Exception) {
            LogUtils.e("Error starting alarm", e)
        }

        // Auto stop after 1 minute if no response, then snooze for 5 minutes
        mainHandler.postDelayed(timeoutRunnable, 60 * 1000)
    }

    fun snoozeAlarm() {
        stopAlarm(isUserDismissed = false)
    }

    fun stopAudioAndVibration() {
        if (_isAlarmRinging.value) {
            try {
                App.instance.unregisterReceiver(volumeReceiver)
            } catch (_: Exception) {
            }
        }
        _isAlarmRinging.value = false

        mediaPlayer?.release()
        mediaPlayer = null

        val vibrator = App.instance.getSystemService(Vibrator::class.java)
        vibrator.cancel()
    }

    fun stopAlarm(isUserDismissed: Boolean) {
        stopAudioAndVibration()

        val alarmManager = App.instance.getSystemService(AlarmManager::class.java)
        val snoozeIntent = Intent(App.instance, NotifyEnhService::class.java).apply {
            action = ACTION_SNOOZE_TRIGGER
            putExtra("taskId", currentAlarmTaskId ?: -1L)
        }
        val existingSnoozePendingIntent = PendingIntent.getService(
            App.instance,
            ALARM_NOTIFICATION_ID,
            snoozeIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
        )

        if (isUserDismissed) {
            _isSnoozed.value = false
            _alarmMsgList.value = _alarmMsgList.value.cleared()
            currentAlarmTaskId = null
            _currentAlarmPackageName.value = null
            mainHandler.removeCallbacks(snoozeRunnable)
            mainHandler.removeCallbacks(timeoutRunnable)

            clearSnoozeState()
            existingSnoozePendingIntent?.let { alarmManager?.cancel(it) }

            val manager = App.instance.getSystemService(NotificationManager::class.java)
            manager.cancel(ALARM_NOTIFICATION_ID)
        } else {
            // Snooze: schedule re-trigger in 5 minutes
            _isSnoozed.value = true
            mainHandler.removeCallbacks(snoozeRunnable)
            mainHandler.removeCallbacks(timeoutRunnable)

            val triggerTime = System.currentTimeMillis() + 5 * 60 * 1000L
            saveSnoozeState(
                taskId = currentAlarmTaskId,
                msgList = alarmMsgList.value,
                packageName = currentAlarmPackageName.value,
                triggerTime = triggerTime
            )
            scheduleAlarmManagerSnooze(currentAlarmTaskId ?: -1L, triggerTime)

            LogUtils.d("Alarm snoozed, scheduled with AlarmManager & Handler for 5 minutes later")
            mainHandler.postDelayed(snoozeRunnable, 5 * 60 * 1000L)
            showAlarmNotification()
        }
    }

    @SuppressLint("FullScreenIntentPolicy")
    fun showAlarmNotification() {
        val stopIntent = Intent(App.instance, NotifyEnhService::class.java).apply {
            action = ACTION_STOP_ALARM
        }
        val stopPendingIntent = PendingIntent.getService(
            App.instance,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val channelId = if (_isSnoozed.value) CHANNEL_ID else ALARM_CHANNEL_ID

        val builder = NotificationCompat.Builder(App.instance, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(App.instance.getString(R.string.alarm_title))
            .setOngoing(true)
            .setAutoCancel(false)

        if (_isSnoozed.value) {
            builder.setContentText(
                App.instance.getString(
                    R.string.alarm_snoozed,
                    alarmMsgList.value.joinToString(",")
                )
            )
        } else {
            val snoozeIntent = Intent(App.instance, NotifyEnhService::class.java).apply {
                action = ACTION_SNOOZE_ALARM
            }
            val snoozePendingIntent = PendingIntent.getService(
                App.instance,
                0,
                snoozeIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val fullScreenIntent =
                Intent(App.instance, AlarmActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION
                }
            val fullScreenPendingIntent = PendingIntent.getActivity(
                App.instance,
                0,
                fullScreenIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val snoozeAction = NotificationCompat.Action.Builder(
                android.R.drawable.ic_popup_reminder,
                App.instance.getString(R.string.snooze_alarm),
                snoozePendingIntent
            ).setEmphasisHint(NotificationCompat.Action.EMPHASIS_SECONDARY)
                .build()

            builder.setContentText(
                App.instance.getString(
                    R.string.alarm_active,
                    alarmMsgList.value.joinToString(",")
                )
            )
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setFullScreenIntent(fullScreenPendingIntent, true)
                .addAction(snoozeAction)
        }

        val stopAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            App.instance.getString(R.string.stop_alarm),
            stopPendingIntent
        ).setEmphasisHint(NotificationCompat.Action.EMPHASIS_SECONDARY)
            .build()

        builder.addAction(stopAction)

        currentAlarmPackageName.value?.let { pkg ->
            val openIntent =
                Intent(App.instance, AlarmActivity::class.java).apply {
                    action = ACTION_STOP_AND_OPEN_APP
                    putExtra(EXTRA_PACKAGE_NAME, pkg)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            val openPendingIntent = PendingIntent.getActivity(
                App.instance,
                1,
                openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val openAppAction = NotificationCompat.Action.Builder(
                R.drawable.ic_notification,
                App.instance.getString(R.string.open_trigger_app),
                openPendingIntent
            ).setEmphasisHint(NotificationCompat.Action.EMPHASIS_SECONDARY)
                .build()
            builder.addAction(openAppAction)
        }

        val notification = builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        val manager = App.instance.getSystemService(NotificationManager::class.java)
        manager.notify(ALARM_NOTIFICATION_ID, notification)
        LogUtils.d("Notification posted with ID: $ALARM_NOTIFICATION_ID (isSnoozed=${_isSnoozed.value})")
    }

    fun getRingtoneName(context: Context, alarmRingtone: String?): String {
        return if (alarmRingtone == null) {
            context.getString(R.string.default_ringtone)
        } else {
            try {
                val uri = alarmRingtone.toUri()
                var title: String? = null

                try {
                    val ringtone = RingtoneManager.getRingtone(context, uri)
                    title = ringtone?.getTitle(context)
                } catch (_: Exception) {
                }

                // If title looks like a filename, try to query MediaStore for the real title
                val isFilename = title == null || title.contains(Regex("[._][0-9]{2,4}$")) ||
                        title.startsWith("ringtone_", true) ||
                        title.startsWith("alarm_", true) ||
                        title.startsWith("notification_", true)

                if (isFilename && uri.scheme == "content") {
                    try {
                        context.contentResolver.query(
                            uri,
                            null,
                            null,
                            null,
                            null
                        )?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                // Try common title columns
                                val titleColumn = cursor.getColumnIndex("title")
                                val nameColumn = cursor.getColumnIndex("_display_name")

                                val mediaTitle =
                                    if (titleColumn != -1) cursor.getString(titleColumn) else null
                                val displayName =
                                    if (nameColumn != -1) cursor.getString(nameColumn) else null

                                val candidate = mediaTitle ?: displayName
                                if (!candidate.isNullOrBlank()) {
                                    // Strip extension if it's a filename
                                    title = if (candidate.contains('.')) {
                                        candidate.substringBeforeLast('.')
                                    } else {
                                        candidate
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                // Cleanup title: replace underscores with spaces and capitalize
                if (title != null
                    && (title.startsWith("ringtone_", true)
                            || title.startsWith("alarm_", true))
                ) {
                    title = title.replace('_', ' ').replaceFirstChar { it.uppercase() }
                }

                title ?: context.getString(R.string.default_ringtone)
            } catch (_: Exception) {
                context.getString(R.string.default_ringtone)
            }
        }
    }

    private fun saveSnoozeState(
        taskId: Long?,
        msgList: List<String>,
        packageName: String?,
        triggerTime: Long
    ) {
        try {
            val prefs =
                App.instance.getSharedPreferences("alarm_snooze_prefs", Context.MODE_PRIVATE)
            prefs.edit().apply {
                putLong("snooze_task_id", taskId ?: -1L)
                putString("snooze_msg", msgList.joinToString(","))
                putString("snooze_package", packageName)
                putLong("snooze_trigger_time", triggerTime)
                apply()
            }
        } catch (e: Exception) {
            LogUtils.e("Error saving snooze state", e)
        }
    }

    private fun clearSnoozeState() {
        try {
            val prefs =
                App.instance.getSharedPreferences("alarm_snooze_prefs", Context.MODE_PRIVATE)
            prefs.edit { clear() }
        } catch (e: Exception) {
            LogUtils.e("Error clearing snooze state", e)
        }
    }

    fun loadPersistedState() {
        try {
            val prefs =
                App.instance.getSharedPreferences("alarm_snooze_prefs", Context.MODE_PRIVATE)
            val taskId = prefs.getLong("snooze_task_id", -1L)
            val msgs = prefs.getString("snooze_msg", "")
            val pkg = prefs.getString("snooze_package", null)
            val triggerTime = prefs.getLong("snooze_trigger_time", 0L)

            if (taskId != -1L) {
                _isSnoozed.value = true
                currentAlarmTaskId = taskId
                _currentAlarmPackageName.value = pkg
                if (!msgs.isNullOrEmpty()) {
                    _alarmMsgList.value = persistentListOf(*msgs.split(",").toTypedArray())
                }

                val now = System.currentTimeMillis()
                if (triggerTime in 1..now) {
                    LogUtils.d("Snooze time reached while service was down, restarting alarm for task $taskId")
                    clearSnoozeState()
                    startAlarm(taskId)
                } else {
                    LogUtils.d("Restored snooze state for task $taskId")
                    showAlarmNotification()
                    if (triggerTime > now) {
                        scheduleAlarmManagerSnooze(taskId, triggerTime)
                        val delay = triggerTime - now
                        mainHandler.removeCallbacks(snoozeRunnable)
                        mainHandler.postDelayed(snoozeRunnable, delay)
                    }
                }
            }
        } catch (e: Exception) {
            LogUtils.e("Error loading persisted snooze state", e)
        }
    }

    private fun scheduleAlarmManagerSnooze(taskId: Long, triggerTime: Long) {
        val alarmManager = App.instance.getSystemService(AlarmManager::class.java)
        val snoozeIntent = Intent(App.instance, NotifyEnhService::class.java).apply {
            action = ACTION_SNOOZE_TRIGGER
            putExtra("taskId", taskId)
        }
        val snoozePendingIntent = PendingIntent.getService(
            App.instance,
            ALARM_NOTIFICATION_ID,
            snoozeIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        try {
            val canSchedule = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S
                    || alarmManager?.canScheduleExactAlarms() == true

            if (canSchedule) {
                alarmManager?.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerTime,
                    snoozePendingIntent
                )
                LogUtils.d("AlarmManager exact snooze scheduled at $triggerTime for task $taskId")
            } else {
                alarmManager?.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerTime,
                    snoozePendingIntent
                )
                LogUtils.d("AlarmManager inexact snooze scheduled at $triggerTime for task $taskId (SCHEDULE_EXACT_ALARM not permitted)")
            }
        } catch (e: Exception) {
            LogUtils.e("Failed to schedule AlarmManager snooze", e)
            try {
                alarmManager?.set(AlarmManager.RTC_WAKEUP, triggerTime, snoozePendingIntent)
            } catch (_: Exception) {
            }
        }
    }

}