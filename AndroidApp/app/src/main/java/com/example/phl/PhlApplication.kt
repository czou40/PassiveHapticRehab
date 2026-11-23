package com.example.phl

import android.app.Application
import android.util.Log
import com.example.phl.sync.ScoreSyncScheduler
import com.example.phl.sync.VideoSyncScheduler

class PhlApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Score sync (SCORE-DB §6.2): keep the periodic sync job alive across
        // app updates/launches. Never let this take the app down — the
        // after-game one-shot and the next launch will reschedule.
        runCatching { ScoreSyncScheduler.schedulePeriodic(this) }
            .onFailure { Log.w("PhlApplication", "Could not schedule score sync: ${it.message}") }
        runCatching { VideoSyncScheduler.schedulePeriodic(this) }
            .onFailure { Log.w("PhlApplication", "Could not schedule video sync: ${it.message}") }
    }
}
