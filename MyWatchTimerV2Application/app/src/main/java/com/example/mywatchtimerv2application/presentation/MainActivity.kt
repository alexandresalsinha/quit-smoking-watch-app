package com.example.mywatchtimerv2application.presentation

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.IBinder
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.compose.ui.semantics.text
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
//import androidx.glance.visibility
import com.example.mywatchtimerv2application.R
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit


data class SmokeEntry(val id: String, val time: String)

// ---
// 1. TIMER SERVICE CLASS (Unchanged)
// ---
class TimerService : Service() {
    private val TAG = "TimerService"

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_RESTART = "ACTION_RESTART"
        const val TIMER_BR = "com.example.myapplication.presentation.timer_broadcast"
        const val TIME_LEFT_KEY = "time_left"
        const val IS_OVERTIME_KEY = "is_overtime"

        var INITIAL_TIME_MS = TimeUnit.HOURS.toMillis(1) + TimeUnit.MINUTES.toMillis(15)
        private const val NOTIFICATION_ID = 101
        private const val CHANNEL_ID = "TimerChannel"
    }

    private var mainTimer: CountDownTimer? = null
    private var overtimeTimer: CountDownTimer? = null
    var timeRemaining: Long = INITIAL_TIME_MS // Make public for editing
    private var overtimeCounter: Long = 0
    private var overtimeStartElapsed: Long = 0
    private var isRunning: Boolean = false
    private var isOvertime: Boolean = false

    // Absolute wall-clock end time of the countdown. This is the same value
    // that is synced across devices ("endsAt"), so both countdown and overtime
    // are derived from it — keeping the watch and the phone in lockstep.
    private var endsAtWallClock: Long = 0

    private val binder = LocalBinder()
    inner class LocalBinder : Binder() {
        fun getService(): TimerService = this@TimerService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(timeRemaining, "Paused"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startTimer()
            ACTION_STOP -> pauseTimer()
            ACTION_RESTART -> restartTimer()
        }
        return START_STICKY // This tells Android to recreate service if killed
    }


    fun startTimer() {
        if (isRunning) return
        isRunning = true

        if (isOvertime) {
            startOvertimeTimer()
        } else {
            mainTimer?.cancel()
            mainTimer = object : CountDownTimer(timeRemaining, 1000) {
                override fun onTick(millisUntilFinished: Long) {
                    // Prefer the wall-clock end time so delayed/skipped ticks
                    // can't make this display drift from the phone's.
                    timeRemaining = if (endsAtWallClock > 0) {
                        endsAtWallClock - System.currentTimeMillis()
                    } else {
                        millisUntilFinished
                    }
                    if (timeRemaining <= 0) {
                        onFinish()
                        cancel()
                        return
                    }
                    updateNotification(timeRemaining, "Running...")
                    sendUpdateBroadcast()
                }

                override fun onFinish() {
                    isOvertime = true
                    timeRemaining = 0
                    // Overtime starts counting from the shared end time, not
                    // from whenever this callback happened to fire.
                    overtimeCounter = if (endsAtWallClock > 0) {
                        System.currentTimeMillis() - endsAtWallClock
                    } else 0
                    startOvertimeTimer()
                }
            }.start()
        }
        updateNotification(if (isOvertime) overtimeCounter else timeRemaining, "Running...")
        sendUpdateBroadcast()
    }

    private fun startOvertimeTimer() {
        overtimeTimer?.cancel()
        // Anchor to a wall-clock-independent start point so the counter reflects
        // actual elapsed time even if individual onTick callbacks are delayed or
        // skipped (e.g. due to Doze mode or background throttling on Wear OS).
        overtimeStartElapsed = SystemClock.elapsedRealtime() - overtimeCounter
        overtimeTimer = object : CountDownTimer(Long.MAX_VALUE, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                // Derive overtime from the shared wall-clock end time so it
                // shows the exact same "+" value as the phone app; fall back
                // to the elapsedRealtime anchor if no end time is known.
                overtimeCounter = if (endsAtWallClock > 0) {
                    System.currentTimeMillis() - endsAtWallClock
                } else {
                    SystemClock.elapsedRealtime() - overtimeStartElapsed
                }
                updateNotification(overtimeCounter, "Overtime...")
                sendUpdateBroadcast()
            }
            override fun onFinish() { /* Unreachable */ }
        }.start()
    }

    fun pauseTimer() {
        isRunning = false
        mainTimer?.cancel()
        overtimeTimer?.cancel()
        if (isOvertime) {
            overtimeCounter = if (endsAtWallClock > 0) {
                System.currentTimeMillis() - endsAtWallClock
            } else {
                SystemClock.elapsedRealtime() - overtimeStartElapsed
            }
        }
        updateNotification(if (isOvertime) overtimeCounter else timeRemaining, "Paused")
        sendUpdateBroadcast()
    }

    fun restartTimer() {
        pauseTimer()
        timeRemaining = INITIAL_TIME_MS
        endsAtWallClock = System.currentTimeMillis() + INITIAL_TIME_MS
        isOvertime = false
        overtimeCounter = 0
        startTimer()
    }

    fun setTimer(newTimeMs: Long) {
        pauseTimer()
        timeRemaining = newTimeMs
        endsAtWallClock = System.currentTimeMillis() + newTimeMs
        isOvertime = false
        overtimeCounter = 0
        sendUpdateBroadcast()
        startTimer()
        //updateNotification(timeRemaining, "Paused")
    }

    // Adopts an absolute wall-clock end time (the synced "endsAt" value) and
    // resumes from wherever that puts us: still counting down if it's in the
    // future, or counting positive overtime from it if it's already passed.
    fun setEndTime(endsAt: Long) {
        pauseTimer()
        endsAtWallClock = endsAt
        val now = System.currentTimeMillis()
        if (endsAt > now) {
            timeRemaining = endsAt - now
            isOvertime = false
            overtimeCounter = 0
        } else {
            timeRemaining = 0
            isOvertime = true
            overtimeCounter = now - endsAt
        }
        sendUpdateBroadcast()
        startTimer()
    }

    fun isTimerRunning(): Boolean = isRunning
    fun getRemainingTimeExplicitly(): Long = timeRemaining
    fun getOvertime(): Long = overtimeCounter
    fun isOvertime(): Boolean = isOvertime

    private fun sendUpdateBroadcast() {
        val intent = Intent(TIMER_BR).setPackage(packageName).apply {
            putExtra(TIME_LEFT_KEY, if (isOvertime) overtimeCounter else timeRemaining)
            putExtra(IS_OVERTIME_KEY, isOvertime)
        }
        sendBroadcast(intent)
    }

    private fun formatTime(timeMs: Long, isNegative: Boolean): String {
        val totalSeconds = timeMs / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        val prefix = if (isNegative) "-" else ""
        return String.format("%s%02d:%02d:%02d", prefix, hours, minutes, seconds)
    }

    private fun updateNotification(time: Long, status: String) {
        val notification = buildNotification(time, status)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(time: Long, status: String): Notification {
        val timeStr = formatTime(time, isOvertime)
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(this, 0, notificationIntent, PendingIntent.FLAG_IMMUTABLE)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Timer")
            .setContentText("$timeStr | $status")
            .setSmallIcon(R.drawable.cigarette_icon)
            .setOngoing(true)
            .setContentIntent(pendingIntent)

        if (isRunning) {
            builder.addAction(0, "Pause", getPendingIntent(ACTION_STOP))
        } else {
            builder.addAction(0, "Resume", getPendingIntent(ACTION_START))
        }
        builder.addAction(0, "Restart", getPendingIntent(ACTION_RESTART))

        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(CHANNEL_ID, "Timer Service Channel", NotificationManager.IMPORTANCE_LOW)
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(serviceChannel)
        }
    }

    private fun getPendingIntent(action: String): PendingIntent {
        val intent = Intent(this, TimerService::class.java).apply { this.action = action }
        return PendingIntent.getService(this, action.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainTimer?.cancel()
        overtimeTimer?.cancel()
        //Log.d(TAG, "Service destroyed.")
    }
}

// ---
// 2. MAIN ACTIVITY CLASS (With Networking Logic)
// ---
class MainActivity : Activity() {

    private val TAG = "MainActivity"

    // Hour of day (0-23) at which the daily counters reset.
    private val RESET_HOUR = 9

    // Default price per item, in euros. Editable via long-press on each button; stored in prefs.
    private val DEFAULT_CIGARETTE_PRICE = 0.26
    private val DEFAULT_CBD_PRICE = 1.59
    private val DEFAULT_WEED_PRICE = 1.59
    private val DEFAULT_POLEN_PRICE = 1.08

    private var cigarettePrice = DEFAULT_CIGARETTE_PRICE
    private var cbdPrice = DEFAULT_CBD_PRICE
    private var weedPrice = DEFAULT_WEED_PRICE
    private var polenPrice = DEFAULT_POLEN_PRICE

    // UI
    private lateinit var timerText: TextView
    private lateinit var tvEndTime: TextView
    private lateinit var btnCigarette: ImageButton
    private lateinit var btnCbd: ImageButton
    private lateinit var btnWeed: ImageButton
    private lateinit var btnPolen: ImageButton
    private lateinit var btnReset: ImageButton
    private lateinit var btnClearAll: Button
    private lateinit var tvTotalCost: TextView
    private lateinit var tvCigCount: TextView
    private lateinit var tvCbdCount: TextView
    private lateinit var tvWeedCount: TextView
    private lateinit var tvPolenCount: TextView
    private lateinit var llCigEntries: LinearLayout
    private lateinit var llCbdEntries: LinearLayout
    private lateinit var llWeedEntries: LinearLayout
    private lateinit var llPolenEntries: LinearLayout
    private lateinit var tvCigTitle: TextView
    private lateinit var tvCbdTitle: TextView
    private lateinit var tvWeedTitle: TextView
    private lateinit var tvPolenTitle: TextView

    // State
    private var timerService: TimerService? = null
    private var isBound = false
    private var endTimeMillis: Long = 0

    // NOTE: cigEntries and cbdEntries are now populated from the network, not SharedPreferences
    // State
    private var cigEntries = mutableListOf<SmokeEntry>()
    private var cbdEntries = mutableListOf<SmokeEntry>()
    private var weedEntries = mutableListOf<SmokeEntry>()
    private var polenEntries = mutableListOf<SmokeEntry>()

    private lateinit var progressBar: ProgressBar

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as TimerService.LocalBinder
            timerService = binder.getService()
            isBound = true

            // If the service isn't running a timer yet but we have a saved end
            // time, resume from it — counting down if it's in the future, or
            // counting positive overtime if it has already passed.
            if (timerService?.isTimerRunning() == false && endTimeMillis > 0) {
                timerService?.setEndTime(endTimeMillis)
            }

            updateUI() // This will update the timer display
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            timerService = null
        }
    }

    private val timerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == TimerService.TIMER_BR) {
                val time = intent.getLongExtra(TimerService.TIME_LEFT_KEY, 0)
                val isOvertime = intent.getBooleanExtra(TimerService.IS_OVERTIME_KEY, false)
                updateTimerDisplay(time, isOvertime)
                // We no longer manage button state here, but we can leave it
                updateButtonStates()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Re-render in case the 9:00am reset boundary was crossed while backgrounded,
        // then pull in anything the phone app logged while we were away.
        renderLocalData()
        syncWithDrive(silent = true)
    }

    private fun processResponse(response: String) {
        try {
            cigEntries.clear()
            cbdEntries.clear()
            weedEntries.clear()
            polenEntries.clear()

            // CHANGE THIS LINE:
            // From: val jsonArray = JSONArray(response)
            // To:
            val jsonResponse = JSONObject(response)
            val jsonArray = jsonResponse.getJSONArray("data")

            for (i in 0 until jsonArray.length()) {
                val entryObject = jsonArray.getJSONObject(i)
                val type = entryObject.getString("type")
                val createdAt = entryObject.getString("createdAt")

                try {
                    val entryDateTime = OffsetDateTime.parse(createdAt)
                    val formatter = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
                    val formattedTime = entryDateTime.format(formatter)
                    val entryId = entryObject.getString("id")

                    if (type == "cigarette") {
                        cigEntries.add(SmokeEntry(entryId, formattedTime))
                    } else if (type == "joint" || type == "cbd_joint") {
                        cbdEntries.add(SmokeEntry(entryId, formattedTime))
                    } else if (type == "thc_joint" || type == "weed_joint") {
                        weedEntries.add(SmokeEntry(entryId, formattedTime))
                    } else if (type == "polen_joint") {
                        polenEntries.add(SmokeEntry(entryId, formattedTime))
                    }
                } catch (e: Exception) {
                    //Log.e(TAG, "Parsing error: $e")
                }
            }
            updateCounterUI()
            updateEntriesUI()
        } catch (e: Exception) {
            //Log.e(TAG, "JSON process error: $e")
        }
    }


    // --- Load entries from local storage and render the current period's data ---
    // The "day" for counting purposes starts at 9:00am. Counters therefore reset
    // once per day at 9:00am: before 9:00am we still count from yesterday's 9:00am,
    // at/after 9:00am we count from today's 9:00am.
    private fun renderLocalData() {
        val all = loadLocalEntries()
        val periodStart = currentPeriodStart()
        val todayArray = JSONArray()

        for (i in 0 until all.length()) {
            val entry = all.getJSONObject(i)
            try {
                val createdAt = OffsetDateTime.parse(entry.getString("createdAt"))
                if (!createdAt.isBefore(periodStart)) {
                    todayArray.put(entry)
                }
            } catch (e: Exception) {
                //Log.e(TAG, "Skipping malformed entry: $e")
            }
        }

        val response = JSONObject().put("data", todayArray)
        processResponse(response.toString())
    }

    // Start of the current counting period: the most recent 9:00am boundary.
    private fun currentPeriodStart(): OffsetDateTime {
        val now = OffsetDateTime.now()
        val nineToday = now.toLocalDate().atTime(RESET_HOUR, 0)
            .atOffset(now.offset)
        return if (now.isBefore(nineToday)) nineToday.minusDays(1) else nineToday
    }

    // --- Add a new entry directly to local storage ---
    private fun postSmokeEntry(type: String) {
        val all = loadLocalEntries()
        val entry = JSONObject().apply {
            put("id", UUID.randomUUID().toString())
            put("type", type)
            put("createdAt", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        }
        all.put(entry)
        saveLocalEntries(all)
        renderLocalData()
        syncWithDrive(silent = true)
    }

    private fun showDeleteConfirmationDialog(entryId: String) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Delete Entry")
            .setMessage("Are you sure you want to delete this entry?")
            .setPositiveButton("Delete") { _, _ ->
                deleteSmokeEntry(entryId)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteSmokeEntry(entryId: String) {
        val all = loadLocalEntries()
        val remaining = JSONArray()
        for (i in 0 until all.length()) {
            val entry = all.getJSONObject(i)
            if (entry.optString("id") != entryId) {
                remaining.put(entry)
            }
        }
        saveLocalEntries(remaining)
        // Tombstone the id so the merge sync propagates the deletion instead
        // of resurrecting the entry from Drive.
        addDeletedId(entryId)
        renderLocalData()
        syncWithDrive(silent = true)
        Toast.makeText(this, "Entry deleted", Toast.LENGTH_SHORT).show()
    }

    // --- Edit an entry's time (long-press on an entry) ---
    private fun showEditTimeDialog(entryId: String, currentTime: String) {
        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        builder.setTitle("Edit Time (HH:MM)")

        val input = EditText(builder.context).apply {
            setText(currentTime)
            setSelection(text.length)
            setTextColor(ContextCompat.getColor(context, android.R.color.white))
            setHintTextColor(ContextCompat.getColor(context, android.R.color.darker_gray))
        }
        builder.setView(input)

        builder.setPositiveButton("Set") { _, _ ->
            val parts = input.text.toString().trim().split(":")
            val hour = parts.getOrNull(0)?.toIntOrNull()
            val minute = parts.getOrNull(1)?.toIntOrNull()
            if (hour == null || minute == null || hour !in 0..23 || minute !in 0..59) {
                Toast.makeText(this, "Invalid time. Use HH:MM.", Toast.LENGTH_SHORT).show()
            } else {
                editSmokeEntryTime(entryId, hour, minute)
            }
        }
        // Hands off to the usual delete-confirmation dialog.
        builder.setNeutralButton("Delete") { _, _ ->
            showDeleteConfirmationDialog(entryId)
        }
        builder.setNegativeButton("Cancel") { dialog, _ -> dialog.cancel() }
        builder.show()
    }

    // Changes an entry's time-of-day (keeps its date and type). Because the
    // merge sync unions entries by id, an in-place edit would be overwritten
    // by the remote copy — so the edit tombstones the old id and inserts a
    // replacement entry with a new id, which propagates like a delete + add.
    private fun editSmokeEntryTime(entryId: String, hour: Int, minute: Int) {
        val all = loadLocalEntries()
        val wasLatestEntry = entryId == latestEntryId(all)
        val remaining = JSONArray()
        var replacement: JSONObject? = null
        var oldEntryMillis = 0L
        var newEntryMillis = 0L
        for (i in 0 until all.length()) {
            val entry = all.getJSONObject(i)
            if (entry.optString("id") == entryId && replacement == null) {
                try {
                    val createdAt = OffsetDateTime.parse(entry.getString("createdAt"))
                    val edited = createdAt.withHour(hour).withMinute(minute)
                    oldEntryMillis = createdAt.toInstant().toEpochMilli()
                    newEntryMillis = edited.toInstant().toEpochMilli()
                    replacement = JSONObject().apply {
                        put("id", UUID.randomUUID().toString())
                        put("type", entry.getString("type"))
                        put("createdAt", edited.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                    }
                } catch (e: Exception) {
                    remaining.put(entry) // malformed createdAt: leave untouched
                }
            } else {
                remaining.put(entry)
            }
        }
        if (replacement == null) return
        remaining.put(replacement)
        saveLocalEntries(remaining)
        addDeletedId(entryId)
        // Only an edit of the most recent entry moves the countdown; edits to
        // older entries never touch the timer.
        if (wasLatestEntry) {
            shiftTimerWithLastEntry(oldEntryMillis, newEntryMillis)
        }
        renderLocalData()
        syncWithDrive(silent = true)
    }

    // Id of the most recent entry in the log (null if empty).
    private fun latestEntryId(entries: JSONArray): String? {
        var latest = 0L
        var latestId: String? = null
        for (i in 0 until entries.length()) {
            try {
                val obj = entries.getJSONObject(i)
                val millis = OffsetDateTime.parse(obj.getString("createdAt")).toInstant().toEpochMilli()
                if (millis > latest) {
                    latest = millis
                    latestId = obj.getString("id")
                }
            } catch (e: Exception) {
                // malformed entry: ignore
            }
        }
        return latestId
    }

    // Shifts the timer end by the change in the last entry's time, retargets
    // the running countdown/overtime, and stamps the edit so the merge sync
    // propagates the shifted timer to the phone.
    private fun shiftTimerWithLastEntry(oldEntryMillis: Long, newEntryMillis: Long) {
        if (oldEntryMillis <= 0L || newEntryMillis <= 0L) return
        val delta = newEntryMillis - oldEntryMillis
        if (delta == 0L || endTimeMillis <= 0L) return
        val newEndTime = endTimeMillis + delta
        endTimeMillis = newEndTime
        saveEndTime(this, newEndTime, System.currentTimeMillis())
        updateEndTimeDisplay()
        if (isBound) {
            timerService?.setEndTime(newEndTime)
        }
    }

    // --- Google Drive sync ---
    // Merge-syncs the local log with the shared Drive JSON file: the union of
    // both entry sets (by id) minus tombstoned ids becomes the new truth on
    // both sides. Silent mode is used for automatic syncs; manual syncs show
    // toasts.
    private fun syncWithDrive(silent: Boolean) {
        if (!silent) Toast.makeText(this, "Syncing…", Toast.LENGTH_SHORT).show()
        DriveBackup.sync(loadLocalEntries(), loadLocalDeletedIds(), loadLocalTimer(), loadLocalPrices()) { entries, deletedIds, timer, prices, error ->
            runOnUiThread {
                if (entries != null && deletedIds != null) {
                    // Re-merge with the current local state: an entry logged or
                    // deleted while the sync was in flight must survive the
                    // save-back.
                    val mergedDeleted = DriveBackup.unionIds(loadLocalDeletedIds(), deletedIds)
                    val merged = DriveBackup.mergeEntries(loadLocalEntries(), entries, mergedDeleted)
                    saveLocalEntries(merged)
                    saveLocalDeletedIds(mergedDeleted)
                    applySyncedTimer(timer)
                    applySyncedPrices(prices)
                    renderLocalData()
                    if (!silent) Toast.makeText(this, "Sync complete", Toast.LENGTH_SHORT).show()
                } else if (!silent) {
                    Toast.makeText(this, "Sync failed: $error", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Initialize UI components
        progressBar = findViewById(R.id.progressBar)
        timerText = findViewById(R.id.timer_text)
        tvEndTime = findViewById(R.id.tvEndTime)
        btnCigarette = findViewById(R.id.btnCigarette)
        btnCbd = findViewById(R.id.btnCbd)
        btnWeed = findViewById(R.id.btnWeed)
        btnPolen = findViewById(R.id.btnPolen)
        btnReset = findViewById(R.id.btnReset)
        btnClearAll = findViewById(R.id.btnClearAll)
        tvTotalCost = findViewById(R.id.tvTotalCost)
        tvCigCount = findViewById(R.id.tvCigCount)
        tvCbdCount = findViewById(R.id.tvCbdCount)
        tvWeedCount = findViewById(R.id.tvWeedCount)
        tvPolenCount = findViewById(R.id.tvPolenCount)
        llCigEntries = findViewById(R.id.llCigEntries)
        llCbdEntries = findViewById(R.id.llCbdEntries)
        llWeedEntries = findViewById(R.id.llWeedEntries)
        llPolenEntries = findViewById(R.id.llPolenEntries)
        tvCigTitle = findViewById(R.id.tvCigTitle)
        tvCbdTitle = findViewById(R.id.tvCbdTitle)
        tvWeedTitle = findViewById(R.id.tvWeedTitle)
        tvPolenTitle = findViewById(R.id.tvPolenTitle)

        loadPrices()

        // --- Load entries from local storage for instant view ---
        renderLocalData()

        loadEndTime(this) // Load timer state
        checkAndResetCountersIfNeeded()
        updateEndTimeDisplay()

        val serviceIntent = Intent(this, TimerService::class.java)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        ContextCompat.registerReceiver(this, timerReceiver, IntentFilter(TimerService.TIMER_BR), ContextCompat.RECEIVER_NOT_EXPORTED)

        // Setup Click Listeners. The timer restart must happen BEFORE
        // postSmokeEntry: the entry save kicks off the Drive sync, which
        // snapshots the timer state and must see the fresh restart.
        btnCigarette.setOnClickListener {
            restartTimer()
            postSmokeEntry("cigarette")
        }

        btnCbd.setOnClickListener {
            restartTimer()
            postSmokeEntry("cbd_joint")
        }

        btnWeed.setOnClickListener {
            restartTimer()
            postSmokeEntry("weed_joint")
        }

        btnPolen.setOnClickListener {
            restartTimer()
            postSmokeEntry("polen_joint")
        }

        btnReset.setOnClickListener {
            showResetConfirmationDialog()
        }

        btnClearAll.setOnClickListener {
            showClearAllConfirmationDialog()
        }

        // Long-press a product button to edit its price.
        btnCigarette.setOnLongClickListener {
            showEditPriceDialog("Cigarette", "cigarette", cigarettePrice) { cigarettePrice = it }
            true
        }

        btnCbd.setOnLongClickListener {
            showEditPriceDialog("CBD", "cbd", cbdPrice) { cbdPrice = it }
            true
        }

        btnWeed.setOnLongClickListener {
            showEditPriceDialog("Weed", "weed", weedPrice) { weedPrice = it }
            true
        }

        btnPolen.setOnLongClickListener {
            showEditPriceDialog("Polen", "polen", polenPrice) { polenPrice = it }
            true
        }

        timerText.setOnLongClickListener {
            if (isBound && timerService != null) {
                showEditTimerDialog()
            }
            true
        }

        // Long-press the total cost to trigger a manual Drive sync.
        tvTotalCost.setOnLongClickListener {
            syncWithDrive(silent = false)
            true
        }
    }

    private fun updateUI() {
        if (!isBound) return
        timerService?.let {
            updateTimerDisplay(it.getRemainingTimeExplicitly(), it.isOvertime())
            updateButtonStates()
        }
    }

    private fun updateTimerDisplay(time: Long, isOvertime: Boolean) {
        val prefix = if (isOvertime) "+" else ""
        timerText.text = prefix + formatTime(time)
        // Countdown in red, positive (overtime) time in green — matches the phone app.
        timerText.setTextColor(
            android.graphics.Color.parseColor(if (isOvertime) "#4CAF50" else "#EF5350")
        )
    }

    private fun updateCounterUI() {
        tvCigCount.text = "Cigarettes: " + cigEntries.size.toString()
        tvCbdCount.text = "CBD: " + cbdEntries.size.toString()
        tvWeedCount.text = "Weed: " + weedEntries.size.toString()
        tvPolenCount.text = "Polen: " + polenEntries.size.toString()

        val totalCost = cigEntries.size * cigarettePrice +
            cbdEntries.size * cbdPrice +
            weedEntries.size * weedPrice +
            polenEntries.size * polenPrice
        tvTotalCost.text = "Total: " + String.format("%.2f€", totalCost).replace('.', ',')
    }


    private fun updateEntriesUI() {
        llCigEntries.removeAllViews()
        llCbdEntries.removeAllViews()
        llWeedEntries.removeAllViews()
        llPolenEntries.removeAllViews()

        // --- Cigarettes ---
        if (cigEntries.isNotEmpty()) {
            tvCigTitle.visibility = View.VISIBLE
            // Note: Assuming cigEntries is now a List of Objects with .id and .time
            cigEntries.forEach { entry ->
                val textView = TextView(this).apply {
                    text = entry.time // The HH:mm string
                    textSize = 18f
                    textAlignment = View.TEXT_ALIGNMENT_CENTER
                    setPadding(0, 8, 0, 8)
                    // Set a click listener to delete
                    setOnClickListener {
                        showDeleteConfirmationDialog(entry.id)
                    }
                    // Long-press to edit the entry's time (HH:MM).
                    setOnLongClickListener {
                        showEditTimeDialog(entry.id, entry.time)
                        true
                    }
                }
                llCigEntries.addView(textView)
            }
        } else {
            tvCigTitle.visibility = View.GONE
        }

        // --- CBD ---
        if (cbdEntries.isNotEmpty()) {
            tvCbdTitle.visibility = View.VISIBLE
            cbdEntries.forEach { entry ->
                val textView = TextView(this).apply {
                    text = entry.time
                    textSize = 18f
                    textAlignment = View.TEXT_ALIGNMENT_CENTER
                    setPadding(0, 8, 0, 8)
                    setOnClickListener {
                        showDeleteConfirmationDialog(entry.id)
                    }
                    // Long-press to edit the entry's time (HH:MM).
                    setOnLongClickListener {
                        showEditTimeDialog(entry.id, entry.time)
                        true
                    }
                }
                llCbdEntries.addView(textView)
            }
        } else {
            tvCbdTitle.visibility = View.GONE
        }

        // --- Weed Joints ---
        if (weedEntries.isNotEmpty()) {
            tvWeedTitle.visibility = View.VISIBLE
            weedEntries.forEach { entry ->
                val textView = TextView(this).apply {
                    text = entry.time
                    textSize = 18f
                    textAlignment = View.TEXT_ALIGNMENT_CENTER
                    setPadding(0, 8, 0, 8)
                    setOnClickListener {
                        showDeleteConfirmationDialog(entry.id)
                    }
                    // Long-press to edit the entry's time (HH:MM).
                    setOnLongClickListener {
                        showEditTimeDialog(entry.id, entry.time)
                        true
                    }
                }
                llWeedEntries.addView(textView)
            }
        } else {
            tvWeedTitle.visibility = View.GONE
        }

        // --- Polen ---
        if (polenEntries.isNotEmpty()) {
            tvPolenTitle.visibility = View.VISIBLE
            polenEntries.forEach { entry ->
                val textView = TextView(this).apply {
                    text = entry.time
                    textSize = 18f
                    textAlignment = View.TEXT_ALIGNMENT_CENTER
                    setPadding(0, 8, 0, 8)
                    setOnClickListener {
                        showDeleteConfirmationDialog(entry.id)
                    }
                    // Long-press to edit the entry's time (HH:MM).
                    setOnLongClickListener {
                        showEditTimeDialog(entry.id, entry.time)
                        true
                    }
                }
                llPolenEntries.addView(textView)
            }
        } else {
            tvPolenTitle.visibility = View.GONE
        }
    }

    private fun updateButtonStates() {
        // This function might not be needed anymore if buttons are always active
    }

    private fun restartTimer() {
        if (isBound) {
            // 1. Calculate new end time
            val newEndTime = System.currentTimeMillis() + TimerService.INITIAL_TIME_MS
            endTimeMillis = newEndTime
            // Stamp the restart so the merge sync propagates this timer to the phone.
            saveEndTime(this, newEndTime, System.currentTimeMillis())

            // 2. Explicitly START the service so it lives in the background
            val intent = Intent(this, TimerService::class.java).apply {
                action = TimerService.ACTION_RESTART
            }
            startService(intent) // This keeps it alive after app closure

            updateEndTimeDisplay()
        }
    }


    private fun startTimer() {
        if (isBound) {
            timerService?.startTimer()
        }
    }

    // --- DIALOGS and PERSISTENCE (Mostly unchanged, but local entry saving is removed) ---

    private fun showEditTimerDialog() {
        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        builder.setTitle("Set Timer (HH:MM)")

        val input = EditText(builder.context).apply {
            hint = "e.g., 01:15"
            setTextColor(ContextCompat.getColor(context, android.R.color.white))
            setHintTextColor(ContextCompat.getColor(context, android.R.color.darker_gray))
        }
        builder.setView(input)

        builder.setPositiveButton("Set") { _, _ ->
            val parts = input.text.toString().trim().split(":")
            var newTimeMs: Long? = null

            val hours = parts.getOrNull(0)?.toLongOrNull()
            val minutes = parts.getOrNull(1)?.toLongOrNull()
            if (hours == null || minutes == null || hours < 0 || minutes !in 0..59) {
                Toast.makeText(this, "Invalid time. Use HH:MM.", Toast.LENGTH_SHORT).show()
            } else {
                newTimeMs = TimeUnit.HOURS.toMillis(hours) + TimeUnit.MINUTES.toMillis(minutes)
            }

            newTimeMs?.let { time ->
                timerService?.setTimer(time)
                TimerService.INITIAL_TIME_MS = time // Update the default restart time
                val newEndTime = System.currentTimeMillis() + time
                endTimeMillis = newEndTime
                saveEndTime(this, newEndTime, System.currentTimeMillis())
                updateEndTimeDisplay()
                syncWithDrive(silent = true)
            }
        }
        builder.setNegativeButton("Cancel") { dialog, _ -> dialog.cancel() }
        builder.show()
    }

    private fun showEditPriceDialog(label: String, prefKey: String, currentPrice: Double, onPriceSet: (Double) -> Unit) {
        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        builder.setTitle("$label Price (€)")

        val input = EditText(builder.context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(Locale.US, "%.2f", currentPrice))
            setSelection(text.length)
            setTextColor(ContextCompat.getColor(context, android.R.color.white))
            setHintTextColor(ContextCompat.getColor(context, android.R.color.darker_gray))
        }
        builder.setView(input)

        builder.setPositiveButton("Set") { _, _ ->
            val price = input.text.toString().replace(',', '.').toDoubleOrNull()
            if (price == null || price < 0) {
                Toast.makeText(this, "Invalid price.", Toast.LENGTH_SHORT).show()
            } else {
                savePrice(prefKey, price)
                onPriceSet(price)
                updateCounterUI()
                // Propagate the new price to the phone.
                syncWithDrive(silent = true)
            }
        }
        builder.setNegativeButton("Cancel") { dialog, _ -> dialog.cancel() }
        builder.show()
    }

    // --- Price persistence ---
    // Prices are shared across devices through the Drive sync as
    // {"cigarette", "cbd", "weed", "polen", "updatedAt"}, merged
    // last-writer-wins by updatedAt (same scheme as the timer).
    private fun loadPrices() {
        val prefs = getSharedPreferences("PricePrefs", Context.MODE_PRIVATE)
        cigarettePrice = prefs.getString("cigarette", null)?.toDoubleOrNull() ?: DEFAULT_CIGARETTE_PRICE
        cbdPrice = prefs.getString("cbd", null)?.toDoubleOrNull() ?: DEFAULT_CBD_PRICE
        weedPrice = prefs.getString("weed", null)?.toDoubleOrNull() ?: DEFAULT_WEED_PRICE
        polenPrice = prefs.getString("polen", null)?.toDoubleOrNull() ?: DEFAULT_POLEN_PRICE
    }

    private fun savePrice(key: String, price: Double) {
        val prefs = getSharedPreferences("PricePrefs", Context.MODE_PRIVATE)
        // Stamp the edit so the merge sync propagates it to the phone.
        prefs.edit().putString(key, price.toString())
            .putLong("updatedAt", System.currentTimeMillis())
            .apply()
    }

    // The shared prices state for cross-device sync; null until prices have
    // been edited on this watch, so a never-edited device adopts the other's.
    private fun loadLocalPrices(): JSONObject? {
        val prefs = getSharedPreferences("PricePrefs", Context.MODE_PRIVATE)
        val updatedAt = prefs.getLong("updatedAt", 0L)
        if (updatedAt == 0L) return null
        return JSONObject().apply {
            put("cigarette", cigarettePrice)
            put("cbd", cbdPrice)
            put("weed", weedPrice)
            put("polen", polenPrice)
            put("updatedAt", updatedAt)
        }
    }

    // Applies prices merged from Drive when they're newer than what this
    // watch last saved: persists them, updates the in-memory values, and
    // refreshes the total cost.
    private fun applySyncedPrices(prices: JSONObject?) {
        prices ?: return
        val prefs = getSharedPreferences("PricePrefs", Context.MODE_PRIVATE)
        val updatedAt = prices.optLong("updatedAt")
        if (updatedAt <= prefs.getLong("updatedAt", 0L)) return

        cigarettePrice = prices.optDouble("cigarette", DEFAULT_CIGARETTE_PRICE)
        cbdPrice = prices.optDouble("cbd", DEFAULT_CBD_PRICE)
        weedPrice = prices.optDouble("weed", DEFAULT_WEED_PRICE)
        polenPrice = prices.optDouble("polen", DEFAULT_POLEN_PRICE)
        prefs.edit()
            .putString("cigarette", cigarettePrice.toString())
            .putString("cbd", cbdPrice.toString())
            .putString("weed", weedPrice.toString())
            .putString("polen", polenPrice.toString())
            .putLong("updatedAt", updatedAt)
            .apply()
        updateCounterUI()
    }

    private fun showResetConfirmationDialog() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Reset Counters")
            .setMessage("This will permanently delete all entries (synced to all devices). Are you sure?")
            .setPositiveButton("Reset") { _, _ -> performReset() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun performReset() {
        // Tombstone every stored entry so the merge sync propagates the reset
        // to the phone instead of resurrecting the entries from Drive.
        val all = loadLocalEntries()
        val ids = JSONArray()
        for (i in 0 until all.length()) {
            val id = all.getJSONObject(i).optString("id")
            if (id.isNotEmpty()) ids.put(id)
        }
        saveLocalDeletedIds(DriveBackup.unionIds(loadLocalDeletedIds(), ids))
        saveLocalEntries(JSONArray())
        cigEntries.clear()
        cbdEntries.clear()
        weedEntries.clear()
        polenEntries.clear()
        updateCounterUI()
        updateEntriesUI()
        syncWithDrive(silent = true)
    }

    // --- Clear everything: local database + Google Drive backup ---
    private fun showClearAllConfirmationDialog() {
        val entryCount = loadLocalEntries().length()
        val label = if (entryCount == 1) "entry" else "entries"
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Clear All Data")
            .setMessage("This will permanently delete $entryCount $label from this watch and from the Google Drive backup. Are you sure?")
            .setPositiveButton("Delete") { _, _ -> performClearAll() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun performClearAll() {
        // Full factory reset: wipe local entries AND tombstones, then delete
        // the Drive file itself so all devices start from a clean slate.
        saveLocalEntries(JSONArray())
        saveLocalDeletedIds(JSONArray())
        renderLocalData()
        Toast.makeText(this, "Local data cleared", Toast.LENGTH_SHORT).show()
        DriveBackup.delete { error ->
            runOnUiThread {
                if (error == null) {
                    Toast.makeText(this, "Drive backup deleted", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Drive delete failed: $error", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun updateEndTimeDisplay() {
        tvEndTime.visibility = View.GONE
    }

    // --- HELPER and PERSISTENCE functions ---

    private fun formatTime(millis: Long): String {
        val hours = TimeUnit.MILLISECONDS.toHours(millis)
        val minutes = TimeUnit.MILLISECONDS.toMinutes(millis) % 60
        val seconds = TimeUnit.MILLISECONDS.toSeconds(millis) % 60
        return String.format(Locale.getDefault(), "%02d:%02d:%02d", hours, minutes, seconds)
    }

    private fun formatTimestamp(millis: Long): String {
        val sdf = SimpleDateFormat("HH:mm", Locale.getDefault())
        return sdf.format(millis)
    }

    private fun saveEndTime(context: Context, endTime: Long, updatedAt: Long) {
        val prefs = context.getSharedPreferences("TimerPrefs", Context.MODE_PRIVATE)
        prefs.edit().putLong("endTime", endTime).putLong("timerUpdatedAt", updatedAt).apply()
    }

    private fun loadEndTime(context: Context) {
        val prefs = context.getSharedPreferences("TimerPrefs", Context.MODE_PRIVATE)
        endTimeMillis = prefs.getLong("endTime", 0L)
    }

    private fun loadTimerUpdatedAt(): Long {
        val prefs = getSharedPreferences("TimerPrefs", Context.MODE_PRIVATE)
        return prefs.getLong("timerUpdatedAt", 0L)
    }

    // The shared timer state for cross-device sync: {"endsAt", "updatedAt"}
    // in epoch millis, merged last-writer-wins by updatedAt.
    private fun loadLocalTimer(): JSONObject? {
        val updatedAt = loadTimerUpdatedAt()
        if (updatedAt == 0L) return null
        val prefs = getSharedPreferences("TimerPrefs", Context.MODE_PRIVATE)
        return JSONObject().apply {
            put("endsAt", prefs.getLong("endTime", 0L))
            put("updatedAt", updatedAt)
        }
    }

    // Applies a timer merged from Drive when it's newer than what this watch
    // last saved: adopts the end time and retargets the running countdown.
    private fun applySyncedTimer(timer: JSONObject?) {
        timer ?: return
        val updatedAt = timer.optLong("updatedAt")
        if (updatedAt <= loadTimerUpdatedAt()) return

        val endsAt = timer.optLong("endsAt")
        endTimeMillis = endsAt
        saveEndTime(this, endsAt, updatedAt)
        updateEndTimeDisplay()
        // Adopt the synced end time whether it's in the future (countdown) or
        // the past (positive overtime), so both devices show the same value.
        if (endsAt > 0 && isBound) {
            timerService?.setEndTime(endsAt)
        }
        // If the service isn't bound yet, onServiceConnected picks the new
        // endTimeMillis up.
    }

    // --- Local entry storage (source of truth) ---
    private fun loadLocalEntries(): JSONArray {
        val prefs = getSharedPreferences("SmokeLocal", Context.MODE_PRIVATE)
        val raw = prefs.getString("entries", null) ?: return JSONArray()
        return try {
            JSONArray(raw)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    private fun saveLocalEntries(entries: JSONArray) {
        val prefs = getSharedPreferences("SmokeLocal", Context.MODE_PRIVATE)
        prefs.edit().putString("entries", entries.toString()).apply()
    }

    // --- Tombstones: ids of deleted entries, so deletions survive the merge sync ---
    private fun loadLocalDeletedIds(): JSONArray {
        val prefs = getSharedPreferences("SmokeLocal", Context.MODE_PRIVATE)
        val raw = prefs.getString("deletedIds", null) ?: return JSONArray()
        return try {
            JSONArray(raw)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    private fun saveLocalDeletedIds(ids: JSONArray) {
        val prefs = getSharedPreferences("SmokeLocal", Context.MODE_PRIVATE)
        prefs.edit().putString("deletedIds", ids.toString()).apply()
    }

    private fun addDeletedId(id: String) {
        val ids = loadLocalDeletedIds()
        for (i in 0 until ids.length()) {
            if (ids.optString(i) == id) return
        }
        ids.put(id)
        saveLocalDeletedIds(ids)
    }


    // These functions below are less critical now but can be kept for other purposes.
    private fun checkAndResetCountersIfNeeded() { /* ... unchanged ... */ }
    private fun loadLastResetTime(context: Context, key: String): Long { /* ... unchanged ... */ return 0L }
    private fun saveLastResetTime(context: Context, key: String, time: Long) { /* ... unchanged ... */ }
    private fun loadAllData() { /* This is now replaced by fetchSmokeData */ }
    private fun saveEntryData(context: Context, countKey: String, count: Int, entriesKey: String, entries: Set<String>) { /* No longer the source of truth */ }

    // --- You will need to define these constants or remove their usage ---
    private val CIG_COUNT_KEY = "cig_count"
    private val CBD_COUNT_KEY = "cbd_count"
    private val CIG_ENTRIES_KEY = "cig_entries"
    private val CBD_ENTRIES_KEY = "cbd_entries"
    private val LAST_APP_OPEN_KEY = "last_open"
}
