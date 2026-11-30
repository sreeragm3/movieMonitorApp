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
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var etMovieName: EditText
    private lateinit var etUrl: EditText
    private lateinit var tvStatus: TextView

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
        tvStatus = findViewById(R.id.tvStatus)

        val btnStart = findViewById<Button>(R.id.btnStart)
        val btnStop = findViewById<Button>(R.id.btnStop)
        val btnCheckNow = findViewById<Button>(R.id.btnCheckNow)

        askNotificationPermissionIfNeeded()
        loadSavedInputs()
        observeWorkerStatus()

        btnStart.setOnClickListener {
            if (!saveInputsIfValid()) return@setOnClickListener
            schedulePeriodicCheck()
            tvStatus.text = "Status: Scheduled every 15 minutes (minimum WorkManager interval)"
        }

        btnStop.setOnClickListener {
            WorkManager.getInstance(this).cancelUniqueWork(MonitorWorker.WORK_NAME)
            tvStatus.text = "Status: Stopped"
        }

        btnCheckNow.setOnClickListener {
            if (!saveInputsIfValid()) return@setOnClickListener
            val oneTimeRequest = OneTimeWorkRequestBuilder<MonitorWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()

            WorkManager.getInstance(this).enqueue(oneTimeRequest)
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
        val lastStatus = prefs.getString(MonitorWorker.KEY_LAST_STATUS, null)
        if (!lastStatus.isNullOrBlank()) {
            tvStatus.text = "Last result: $lastStatus"
        }
    }

    private fun saveInputsIfValid(): Boolean {
        val movie = etMovieName.text.toString().trim()
        val url = etUrl.text.toString().trim()

        if (movie.isEmpty()) {
            etMovieName.error = "Enter a movie name"
            return false
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            etUrl.error = "Enter a valid http:// or https:// URL"
            return false
        }

        val prefs = getSharedPreferences(MonitorWorker.PREFS_NAME, Context.MODE_PRIVATE)
        val previousKey = "${prefs.getString(MonitorWorker.KEY_MOVIE_NAME, "")}|${prefs.getString(MonitorWorker.KEY_URL, "")}"
        val newKey = "$movie|$url"

        prefs.edit()
            .putString(MonitorWorker.KEY_MOVIE_NAME, movie)
            .putString(MonitorWorker.KEY_URL, url)
            .apply {
                if (previousKey != newKey) {
                    putBoolean(MonitorWorker.KEY_ALREADY_NOTIFIED, false)
                    putString(MonitorWorker.KEY_LAST_NOTIFIED_KEY, newKey)
                }
            }
            .apply()

        return true
    }

    private fun schedulePeriodicCheck() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        // Android WorkManager enforces a minimum interval of 15 minutes
        val periodicRequest = PeriodicWorkRequestBuilder<MonitorWorker>(
            15, TimeUnit.MINUTES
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
        WorkManager.getInstance(this)
            .getWorkInfosForUniqueWorkLiveData(MonitorWorker.WORK_NAME)
            .observe(this) { workInfos ->
                val latest = workInfos?.lastOrNull() ?: return@observe
                val prefs = getSharedPreferences(MonitorWorker.PREFS_NAME, Context.MODE_PRIVATE)
                val lastMsg = prefs.getString(MonitorWorker.KEY_LAST_STATUS, "")
                val stateText = when (latest.state) {
                    WorkInfo.State.ENQUEUED -> "Scheduled (every ~15m)"
                    WorkInfo.State.RUNNING -> "Checking page now..."
                    WorkInfo.State.SUCCEEDED -> "Last run succeeded"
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
}