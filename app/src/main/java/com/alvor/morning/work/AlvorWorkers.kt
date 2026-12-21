package com.alvor.morning.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.alvor.morning.ai.AiService
import com.alvor.morning.data.AlvorRepository
import com.alvor.morning.generator.MorningGeneratorRepository
import com.alvor.morning.settings.SecureSettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

class EveningLedgerWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val settings = SecureSettingsManager(applicationContext)
        if (!settings.eveningRollupEnabled) return@withContext Result.success()

        val repo = AlvorRepository(applicationContext)
        val aiService = AiService(settings)
        val todayKey = LocalDate.now().toString()
        val folio = repo.loadFolio(todayKey) ?: return@withContext Result.success()

        val eligible = repo.getUndistilledThreadsWithAtLeastTwoTurns(todayKey)
        for ((regionId, _) in eligible) {
            runCatching {
                val fullThread = repo.getActiveThreadMessages(todayKey, regionId)
                if (fullThread.size < 2) return@runCatching
                val sec = folio.sections.firstOrNull { it.sectionId == regionId }
                val note = repo.getMarginNoteText(todayKey, regionId)
                val entry = aiService.distillThreadToLedgerEntry(
                    dateKey = todayKey,
                    regionId = regionId,
                    sectionTitle = sec?.title ?: regionId,
                    defaultBadge = sec?.eyebrow ?: "Colloquy",
                    marginNote = note,
                    messages = fullThread
                )
                repo.saveLedgerEntry(todayKey, entry)
            }
        }
        Result.success()
    }
}

class MorningFolioWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val settings = SecureSettingsManager(applicationContext)
        if (!settings.morningScheduleEnabled || !settings.hasApiKey()) {
            return@withContext Result.success()
        }
        val repo = AlvorRepository(applicationContext)
        val todayKey = LocalDate.now().toString()
        if (repo.loadFolio(todayKey) != null) {
            return@withContext Result.success()
        }
        val generator = MorningGeneratorRepository(applicationContext, repo, settings)
        return@withContext try {
            generator.generateDailyFolio(
                requestedDateKey = todayKey,
                forceRefresh = false,
                onStatus = { _, _, _ -> }
            )
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

object AlvorWorkScheduler {
    private const val WORK_EVENING = "alvor_evening_ledger_2100"
    private const val WORK_MORNING_LEGACY_0600 = "alvor_morning_folio_0600"
    private const val WORK_MORNING_0400 = "alvor_morning_folio_0400"
    private const val MORNING_HOUR = 4
    private const val MORNING_MINUTE = 0

    fun syncSchedules(
        context: Context,
        settings: SecureSettingsManager,
        replaceExisting: Boolean = false
    ) {
        val wm = WorkManager.getInstance(context.applicationContext)
        val policy = if (replaceExisting) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP

        // Always retire the legacy 06:00 schedule when upgrading to v0.4.1+
        wm.cancelUniqueWork(WORK_MORNING_LEGACY_0600)

        if (settings.eveningRollupEnabled) {
            val req = PeriodicWorkRequestBuilder<EveningLedgerWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(millisUntil(21, 0), TimeUnit.MILLISECONDS)
                .build()
            wm.enqueueUniquePeriodicWork(WORK_EVENING, policy, req)
        } else {
            wm.cancelUniqueWork(WORK_EVENING)
        }

        if (settings.morningScheduleEnabled) {
            // Use NetworkType.CONNECTED so metered Wi-Fi / hotspots on Daylight DC-1 do not silently skip 4 AM runs
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<MorningFolioWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(millisUntil(MORNING_HOUR, MORNING_MINUTE), TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .build()
            wm.enqueueUniquePeriodicWork(WORK_MORNING_0400, policy, req)
        } else {
            wm.cancelUniqueWork(WORK_MORNING_0400)
        }
    }

    /**
     * Catch-up safeguard: if Android Doze deferred the 04:00 AM periodic wakeup and the user opens
     * Alvor after 04:00 AM with no edition generated for today yet, enqueue an immediate one-time run.
     */
    fun enqueueCatchUpIfMissedToday(
        context: Context,
        settings: SecureSettingsManager,
        repo: AlvorRepository
    ) {
        if (!settings.morningScheduleEnabled || !settings.hasApiKey()) return
        val now = ZonedDateTime.now()
        if (now.hour < MORNING_HOUR) return
        val todayKey = LocalDate.now().toString()
        if (repo.loadFolio(todayKey) != null) return

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val catchUpReq = OneTimeWorkRequestBuilder<MorningFolioWorker>()
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "alvor_morning_catchup_$todayKey",
            ExistingWorkPolicy.KEEP,
            catchUpReq
        )
    }

    private fun millisUntil(hour: Int, minute: Int): Long {
        val now = ZonedDateTime.now()
        var next = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
        if (!next.isAfter(now)) next = next.plusDays(1)
        return Duration.between(now, next).toMillis().coerceAtLeast(60_000L)
    }
}
