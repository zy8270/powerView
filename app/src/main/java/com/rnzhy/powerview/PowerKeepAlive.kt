package com.rnzhy.powerview

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import java.util.concurrent.TimeUnit

/**
 * 保活调度器。
 *
 * 分四层，逐层兜底：
 * 1. 前台服务（specialUse）+ START_STICKY：系统回收后自动重建；
 * 2. `JobScheduler` 周期任务：被强制停止/长时间后台后，Job 仍会被系统唤醒；
 * 3. `AlarmManager` 心跳闹钟：每 15 分钟一次精确闹钟，到点检查服务是否存活；
 * 4. `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` 广播：重启后自动拉起。
 */
object PowerKeepAlive {

    private const val HEARTBEAT_REQUEST = 0x9001
    private const val RESTART_REQUEST = 0x9002
    private const val JOB_ID = 0x9101
    private const val HEARTBEAT_INTERVAL_MS = 15L * 60 * 1000

    fun scheduleHeartbeat(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = heartbeatIntent(context)
        val triggerAt = SystemClock.elapsedRealtime() + HEARTBEAT_INTERVAL_MS
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                // 非精确闹钟：避免 Android 12+ 精确闹钟权限，15 分钟误差可接受
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }
    }

    fun scheduleRestart(context: Context, delayMs: Long) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = restartIntent(context)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }
    }

    fun scheduleJob(context: Context) {
        val js = context.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(context, PowerJobService::class.java)
        if (js.getPendingJob(JOB_ID) != null) return
        val info = JobInfo.Builder(JOB_ID, component)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
            .setPersisted(true)
            .setPeriodic(TimeUnit.MINUTES.toMillis(15))
            .build()
        runCatching { js.schedule(info) }
    }

    fun cancelAll(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java)
        runCatching { am?.cancel(heartbeatIntent(context)) }
        runCatching { am?.cancel(restartIntent(context)) }
        val js = context.getSystemService(JobScheduler::class.java)
        runCatching { js?.cancel(JOB_ID) }
    }

    private fun heartbeatIntent(context: Context): PendingIntent {
        val intent = Intent(context, PowerKeepAliveReceiver::class.java).apply {
            action = PowerKeepAliveReceiver.ACTION_HEARTBEAT
        }
        return PendingIntent.getBroadcast(
            context,
            HEARTBEAT_REQUEST,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun restartIntent(context: Context): PendingIntent {
        val intent = Intent(context, PowerKeepAliveReceiver::class.java).apply {
            action = PowerKeepAliveReceiver.ACTION_RESTART
        }
        return PendingIntent.getBroadcast(
            context,
            RESTART_REQUEST,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** 服务是否应该处于运行状态（用户没有主动停止，且至少还有一个数据源在记录）。 */
    fun shouldBeRunning(context: Context): Boolean {
        Prefs.init(context)
        PlugManager.init(context)
        val settings = Prefs.settings.value
        if (settings.userStopped) return false
        // 所有数据源的记录都关掉时**临时屏蔽保活**：没有东西要记了，
        // 让系统正常回收进程，APP 被杀掉也不再自动拉起（用户要求）。
        if (!settings.recordBattery &&
            settings.disabledPlugs.containsAll(PlugManager.devices.value.map { it.did })
        ) {
            return false
        }
        return settings.keepAlive
    }
}

/** 心跳/重启闹钟与开机广播的接收器。 */
class PowerKeepAliveReceiver : android.content.BroadcastReceiver() {

    companion object {
        const val ACTION_HEARTBEAT = "com.rnzhy.powerview.action.HEARTBEAT"
        const val ACTION_RESTART = "com.rnzhy.powerview.action.RESTART"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        Prefs.init(context)
        PowerRecorder.init(context)
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            ACTION_HEARTBEAT,
            ACTION_RESTART,
            -> {
                if (!PowerKeepAlive.shouldBeRunning(context)) return
                runCatching { ChargingPowerService.start(context) }
                PowerKeepAlive.scheduleHeartbeat(context)
                PowerKeepAlive.scheduleJob(context)
            }
        }
    }
}

/**
 * 周期 Job：即使进程被清掉、闹钟被 ROM 拦截，系统仍会按周期唤醒此 Job。
 * 这里只做一件事——确认前台服务活着。
 */
class PowerJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val context = applicationContext
        Prefs.init(context)
        if (PowerKeepAlive.shouldBeRunning(context) && !ChargingPowerService.isRunning) {
            runCatching { ChargingPowerService.start(context) }
        }
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}
