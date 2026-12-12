package ru.govorun.intercom

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
import java.time.Instant

internal object Diagnostics {
    private var log:CrashJournal?=null
    val journal get()=checkNotNull(log)
    val available get()=log!=null
    fun event(stage:String,error:Throwable?=null) { log?.event(stage,error);DeviceReports.local(stage,error) }

    fun install(app:Application) {
        val journal=CrashJournal(File(app.noBackupFilesDir,"diagnostics"))
        log=journal
        DeviceReports.install(app)
        DeviceReports.event("app.start",Build.VERSION.SDK_INT)
        Thread.getDefaultUncaughtExceptionHandler()?.let {
            val local=journal.handler(it)
            Thread.setDefaultUncaughtExceptionHandler { thread,error ->
                try { DeviceReports.event("app.crash",error=DeviceReports.category(error),cause=error) }
                finally {local.uncaughtException(thread,error)}
            }
        }
        event("app.start "+deviceInfo())
        if(Build.VERSION.SDK_INT>=30) runCatching { previousExit(app) }
            .onFailure { event("exit.unavailable",it) }
    }

    fun deviceInfo()="Govorun ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) Android " +
        "${Build.VERSION.RELEASE} SDK ${Build.VERSION.SDK_INT} ${Build.MANUFACTURER} ${Build.MODEL} ${Build.SUPPORTED_ABIS.firstOrNull()}"

    @RequiresApi(30)
    internal fun previousExit(app:Application) {
        val am=app.getSystemService(ActivityManager::class.java)
        val state=app.getSharedPreferences("journal",0)
        val since=state.getLong("lastExit",0L)
        val exits=am.getHistoricalProcessExitReasons(app.packageName,0,12)
            .filter { it.processName==app.packageName && it.timestamp>since }.sortedBy { it.timestamp }
        if(exits.isEmpty()) return
        for(exit in exits) {
            val reason=when(exit.reason) {
                ApplicationExitInfo.REASON_CRASH -> "crash"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "native_crash"
                ApplicationExitInfo.REASON_ANR -> "anr"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
                ApplicationExitInfo.REASON_SIGNALED -> "signal"
                else -> "other"
            }
            if(reason=="other") continue
            val fatal=reason=="crash" || reason=="native_crash" || reason=="anr"
            DeviceReports.event("app.exit",exit.reason,exit.status)
            journal.event("previous.exit ${Instant.ofEpochMilli(exit.timestamp)} $reason status=${exit.status} pssKiB=${exit.pss}",fatal=fatal)
        }
        state.edit().putLong("lastExit",exits.last().timestamp).apply()
    }
}

class GovorunApplication:Application() {
    internal val projectSession by lazy { Session(this) }
    override fun onCreate() {
        super.onCreate()
        runCatching { Diagnostics.install(this) }
    }
}
