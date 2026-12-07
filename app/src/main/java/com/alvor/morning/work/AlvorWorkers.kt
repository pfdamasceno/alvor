package com.alvor.morning.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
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
        val generator = MorningGeneratorRepository(applicationContext, repo, settings)
        return@withContext try {
            generator.generateDailyFolio(
                requestedDateKey = LocalDate.now().toString(),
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
    private const val WORK_MORNING = "alvor_morning_folio_0600"

    fun syncSchedules(context: Context, settings: SecureSettingsManager) {
        val wm = WorkManager.getInstance(context.applicationContext)

        if (settings.eveningRollupEnabled) {
            val req = PeriodicWorkRequestBuilder<EveningLedgerWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(millisUntil(21, 0), TimeUnit.MILLISECONDS)
                .build()
            wm.enqueueUniquePeriodicWork(WORK_EVENING, ExistingPeriodicWorkPolicy.UPDATE, req)
        } else {
            wm.cancelUniqueWork(WORK_EVENING)
        }

        if (settings.morningScheduleEnabled) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .build()
            val req = PeriodicWorkRequestBuilder<MorningFolioWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(millisUntil(6, 0), TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .build()
            wm.enqueueUniquePeriodicWork(WORK_MORNING, ExistingPeriodicWorkPolicy.UPDATE, req)
        } else {
            wm.cancelUniqueWork(WORK_MORNING)
        }
    }

    private fun millisUntil(hour: Int, minute: Int): Long {
        val now = ZonedDateTime.now()
        var next = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
        if (!next.isAfter(now)) next = next.plusDays(1)
        return Duration.between(now, next).toMillis().coerceAtLeast(60_000L)
    }
}
