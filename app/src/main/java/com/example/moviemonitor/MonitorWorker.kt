package com.example.moviemonitor

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MonitorWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val movieName = prefs.getString(KEY_MOVIE_NAME, "")?.trim().orEmpty()
        val url = prefs.getString(KEY_URL, "")?.trim().orEmpty()

        if (movieName.isEmpty() || url.isEmpty()) {
            return@withContext Result.failure()
        }

        try {
            val fetchResult = WebViewPageFetcher.fetchPageHtml(applicationContext, url)
            if (fetchResult is WebViewPageFetcher.FetchResult.Error) {
                prefs.edit().putString(KEY_LAST_STATUS, "Error: ${fetchResult.message}").apply()
                return@withContext if (fetchResult.isBlocked) {
                    Result.failure()
                } else {
                    Result.retry()
                }
            }

            val html = (fetchResult as WebViewPageFetcher.FetchResult.Success).html

            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(applicationContext))
            }

            val py = Python.getInstance()
            val scraperModule = py.getModule("scraper")
            val resultObj = scraperModule.callAttr("check_movie_in_html", movieName, html)
            val resultMap = resultObj.asMap()

            val error = resultMap[py.getBuiltins().callAttr("str", "error")]?.toString().orEmpty()
            if (error.isNotEmpty()) {
                prefs.edit().putString(KEY_LAST_STATUS, "Error: $error").apply()
                val isBlocked = "403" in error || "Cloudflare" in error || "Access denied" in error
                return@withContext if (isBlocked) Result.failure() else Result.retry()
            }

            val found = resultMap[py.getBuiltins().callAttr("str", "found")]?.toBoolean() ?: false
            val targetKey = "$movieName|$url"
            val lastNotifiedKey = prefs.getString(KEY_LAST_NOTIFIED_KEY, "")
            val alreadyNotified = prefs.getBoolean(KEY_ALREADY_NOTIFIED, false)

            if (found) {
                if (!alreadyNotified || lastNotifiedKey != targetKey) {
                    NotificationHelper.showMovieFoundNotification(
                        context = applicationContext,
                        movieName = movieName,
                        url = url
                    )
                    prefs.edit()
                        .putBoolean(KEY_ALREADY_NOTIFIED, true)
                        .putString(KEY_LAST_NOTIFIED_KEY, targetKey)
                        .apply()
                }
                prefs.edit().putString(KEY_LAST_STATUS, "FOUND \"$movieName\" on page").apply()
            } else {
                // Reset notification flag when no longer present so future appearances alert again
                if (lastNotifiedKey == targetKey) {
                    prefs.edit().putBoolean(KEY_ALREADY_NOTIFIED, false).apply()
                }
                prefs.edit().putString(KEY_LAST_STATUS, "Not found yet").apply()
            }

            Result.success()
        } catch (e: Exception) {
            prefs.edit()
                .putString(KEY_LAST_STATUS, "Worker exception: ${e.message}")
                .apply()
            Result.retry()
        }
    }

    companion object {
        const val WORK_NAME = "movie_monitor_periodic_work"
        const val ONE_TIME_WORK_NAME = "movie_monitor_one_time_work"
        const val PREFS_NAME = "movie_monitor_prefs"
        const val KEY_MOVIE_NAME = "movie_name"
        const val KEY_URL = "target_url"
        const val KEY_INTERVAL_MINUTES = "interval_minutes"
        const val KEY_ALREADY_NOTIFIED = "already_notified"
        const val KEY_LAST_NOTIFIED_KEY = "last_notified_key"
        const val KEY_LAST_STATUS = "last_status"
        const val MIN_INTERVAL_MINUTES = 15L
        const val DEFAULT_INTERVAL_MINUTES = 15L
    }
}