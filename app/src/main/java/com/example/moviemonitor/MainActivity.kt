package com.example.moviemonitor

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var etMovieName: EditText
    private lateinit var etUrl: EditText
    private lateinit var etIntervalMinutes: EditText
    private lateinit var tvStatus: TextView
    private var awaitingManualCheck = false

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(
                    this,
                    "Notification permission denied; alerts may not show.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etMovieName = findViewById(R.id.etMovieName)
        etUrl = findViewById(R.id.etUrl)
        etIntervalMinutes = findViewById(R.id.etIntervalMinutes)
        tvStatus = findViewById(R.id.tvStatus)

        val btnStart = findViewById<Button>(R.id.btnStart)
        val btnStop = findViewById<Button>(R.id.btnStop)
        val btnCheckNow = findViewById<Button>(R.id.btnCheckNow)

        askNotificationPermissionIfNeeded()
        loadSavedInputs()
        observeWorkerStatus()

        btnStart.setOnClickListener {
            val intervalMinutes = saveInputsAndGetInterval() ?: return@setOnClickListener
            schedulePeriodicCheck(intervalMinutes)
            tvStatus.text = "Status: Scheduled every $intervalMinutes minutes"
        }

        btnStop.setOnClickListener {
            awaitingManualCheck = false
            val wm = WorkManager.getInstance(this)
            wm.cancelUniqueWork(MonitorWorker.WORK_NAME)
            wm.cancelUniqueWork(MonitorWorker.ONE_TIME_WORK_NAME)
            tvStatus.text = "Status: Stopped"
        }

        btnCheckNow.setOnClickListener {
            if (saveInputsAndGetInterval() == null) return@setOnClickListener
            awaitingManualCheck = true
            val oneTimeRequest = OneTimeWorkRequestBuilder<MonitorWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()

            WorkManager.getInstance(this).enqueueUniqueWork(
                MonitorWorker.ONE_TIME_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                oneTimeRequest
            )
            tvStatus.text = "Status: Running immediate check..."
        }
    }

    private fun askNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

            if (!granted) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun loadSavedInputs() {
        val prefs = getSharedPreferences(MonitorWorker.PREFS_NAME, Context.MODE_PRIVATE)
        etMovieName.setText(prefs.getString(MonitorWorker.KEY_MOVIE_NAME, ""))
        etUrl.setText(prefs.getString(MonitorWorker.KEY_URL, ""))
        val savedInterval = prefs.getLong(
            MonitorWorker.KEY_INTERVAL_MINUTES,
            MonitorWorker.DEFAULT_INTERVAL_MINUTES
        )
        etIntervalMinutes.setText(savedInterval.toString())

        val lastStatus = prefs.getString(MonitorWorker.KEY_LAST_STATUS, null)
        if (!lastStatus.isNullOrBlank()) {
            tvStatus.text = "Last result: $lastStatus (every ${savedInterval}m)"
        }
    }

    private fun saveInputsAndGetInterval(): Long? {
        val movie = etMovieName.text.toString().trim()
        val url = etUrl.text.toString().trim()
        val rawInterval = etIntervalMinutes.text.toString().trim()

        if (movie.isEmpty()) {
            etMovieName.error = "Enter a movie name"
            return null
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            etUrl.error = "Enter a valid http:// or https:// URL"
            return null
        }

        val parsedInterval = rawInterval.toLongOrNull()
        if (parsedInterval == null || parsedInterval <= 0L) {
            etIntervalMinutes.error = "Enter a positive number of minutes (min 15)"
            return null
        }

        val effectiveInterval = if (parsedInterval < MonitorWorker.MIN_INTERVAL_MINUTES) {
            etIntervalMinutes.setText(MonitorWorker.MIN_INTERVAL_MINUTES.toString())
            Toast.makeText(
                this,
                "Android WorkManager minimum interval is 15 minutes; set to 15m.",
                Toast.LENGTH_LONG
            ).show()
            MonitorWorker.MIN_INTERVAL_MINUTES
        } else {
            parsedInterval
        }

        val prefs = getSharedPreferences(MonitorWorker.PREFS_NAME, Context.MODE_PRIVATE)
        val previousKey = "${prefs.getString(MonitorWorker.KEY_MOVIE_NAME, "")}|${prefs.getString(MonitorWorker.KEY_URL, "")}"
        val newKey = "$movie|$url"

        prefs.edit()
            .putString(MonitorWorker.KEY_MOVIE_NAME, movie)
            .putString(MonitorWorker.KEY_URL, url)
            .putLong(MonitorWorker.KEY_INTERVAL_MINUTES, effectiveInterval)
            .apply {
                if (previousKey != newKey) {
                    putBoolean(MonitorWorker.KEY_ALREADY_NOTIFIED, false)
                    putString(MonitorWorker.KEY_LAST_NOTIFIED_KEY, newKey)
                }
            }
            .apply()

        return effectiveInterval
    }

    private fun schedulePeriodicCheck(intervalMinutes: Long) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val periodicRequest = PeriodicWorkRequestBuilder<MonitorWorker>(
            intervalMinutes, TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            MonitorWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            periodicRequest
        )
    }

    private fun observeWorkerStatus() {
        val workManager = WorkManager.getInstance(this)

        workManager.getWorkInfosForUniqueWorkLiveData(MonitorWorker.WORK_NAME)
            .observe(this) { workInfos ->
                val latest = workInfos?.lastOrNull() ?: return@observe
                if (awaitingManualCheck && latest.state == WorkInfo.State.ENQUEUED) {
                    return@observe
                }
                renderWorkState(latest, isOneTime = false)
            }

        workManager.getWorkInfosForUniqueWorkLiveData(MonitorWorker.ONE_TIME_WORK_NAME)
            .observe(this) { workInfos ->
                val latest = workInfos?.lastOrNull() ?: return@observe
                val isActive = latest.state == WorkInfo.State.RUNNING ||
                    latest.state == WorkInfo.State.ENQUEUED ||
                    latest.state == WorkInfo.State.BLOCKED
                if (isActive) {
                    renderWorkState(latest, isOneTime = true)
                } else if (awaitingManualCheck && latest.state.isFinished) {
                    awaitingManualCheck = false
                    renderWorkState(latest, isOneTime = true)
                }
            }
    }

    private fun renderWorkState(latest: WorkInfo, isOneTime: Boolean) {
        val prefs = getSharedPreferences(MonitorWorker.PREFS_NAME, Context.MODE_PRIVATE)
        val lastMsg = prefs.getString(MonitorWorker.KEY_LAST_STATUS, "")
        val intervalMinutes = prefs.getLong(
            MonitorWorker.KEY_INTERVAL_MINUTES,
            MonitorWorker.DEFAULT_INTERVAL_MINUTES
        )
        val stateText = when (latest.state) {
            WorkInfo.State.ENQUEUED ->
                if (isOneTime) "Immediate check queued..." else "Scheduled (every ${intervalMinutes}m)"
            WorkInfo.State.RUNNING -> "Checking page now..."
            WorkInfo.State.SUCCEEDED ->
                if (isOneTime) "Last check succeeded" else "Last run succeeded (every ${intervalMinutes}m)"
            WorkInfo.State.FAILED -> "Last run failed"
            WorkInfo.State.BLOCKED -> "Waiting for network/constraints"
            WorkInfo.State.CANCELLED -> "Stopped"
        }
        tvStatus.text = if (!lastMsg.isNullOrBlank()) {
            "$stateText — $lastMsg"
        } else {
            stateText
        }
    }
}