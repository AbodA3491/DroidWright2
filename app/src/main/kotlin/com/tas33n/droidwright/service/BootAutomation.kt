package com.tas33n.droidwright.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.tas33n.droidwright.data.repository.ScriptRepository
import com.tas33n.droidwright.domain.ScriptMetadataParser
import com.tas33n.droidwright.domain.UIAutomatorEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

object BootAutomationSettings {
    const val PREFS_NAME = "boot_automation"
    const val KEY_ENABLED = "enabled"
    const val UNIQUE_WORK_NAME = "droidwright_boot_automation"
}

/**
 * Schedules opted-in scripts after Android has completed booting.
 *
 * Android restricts apps from opening activities in the background, so this
 * receiver deliberately schedules script execution rather than force-opening
 * the DroidWright UI.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        val prefs = context.getSharedPreferences(
            BootAutomationSettings.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        if (!prefs.getBoolean(BootAutomationSettings.KEY_ENABLED, false)) return

        val request = OneTimeWorkRequestBuilder<BootAutomationWorker>()
            .setInitialDelay(20, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            BootAutomationSettings.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }
}

/**
 * Runs scripts whose DroidScript header contains: // @runOnBoot true
 * Scripts are executed sequentially and only when the accessibility service
 * is already enabled and has reconnected after boot.
 */
class BootAutomationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences(
            BootAutomationSettings.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        if (!prefs.getBoolean(BootAutomationSettings.KEY_ENABLED, false)) {
            return Result.success()
        }

        ScriptRepository.initialize(applicationContext)
        UIAutomatorEngine.initialize(applicationContext)

        val serviceReady = withTimeoutOrNull(90_000L) {
            while (!com.tas33n.droidwright.service.AutomationAccessibilityService.isConnected()) {
                if (isStopped) return@withTimeoutOrNull false
                delay(1_000L)
            }
            true
        } ?: false

        if (!serviceReady) {
            Log.w(TAG, "Accessibility service did not reconnect after boot; retrying.")
            return Result.retry()
        }

        val scripts = ScriptRepository.getAllScripts()
        val startupScripts = scripts.filter { script ->
            ScriptMetadataParser.parse(script.code)["runOnBoot"]
                ?.equals("true", ignoreCase = true) == true
        }

        if (startupScripts.isEmpty()) {
            Log.i(TAG, "No scripts are marked @runOnBoot true.")
            return Result.success()
        }

        for (script in startupScripts) {
            if (isStopped) return Result.success()
            Log.i(TAG, "Running startup script: ${script.name}")
            val result = UIAutomatorEngine.executeScript(script)
            if (result.status != "ok") {
                Log.e(TAG, "Startup script '${script.name}' failed: ${result.note}")
            }
        }

        return Result.success()
    }

    private companion object {
        const val TAG = "DroidWrightBoot"
    }
}
