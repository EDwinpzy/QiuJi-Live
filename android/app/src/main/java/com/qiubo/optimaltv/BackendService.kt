package com.qiubo.optimaltv

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.qiubo.optimaltv.hotupdate.HotUpdateManager
import kotlinx.coroutines.launch

/**
 * v1.20（2026-09-03）：内嵌 python 后端宿主进程（android:process=":backend"）。
 *
 * 为什么拆进程：Chaquopy 的 Python VM 无法在进程内重启，热更新后端生效必须换进程；
 * 而杀整个 app 再自动拉起在 Android 10+ 没有可靠通道（startActivity 同包复用旧进程、
 * AlarmManager PendingIntent 被 BAL 拦截，v1.20 两版方案 MuMu 实测均死）。
 * Service 的启停不受后台 Activity 启动限制 —— 热更新后 kill 本进程再 startService，
 * 系统重建 :backend 进程、python 以新后端目录重启，app 主进程全程在线。
 *
 * 本类自身几乎无逻辑：进程创建时 App.onCreate（按进程名分叉）已起 python；
 * 这里只提供「让系统拉起 :backend 进程」的组件与 ACTION_REBOOT 自毁入口。
 * START_NOT_STICKY：普通后台不主动销毁；用户明确退出后不允许系统自动拉起后端。
 */
class BackendService : Service() {

    private val binder = android.os.Binder()

    override fun onCreate() {
        super.onCreate()
        // App.onCreate 已按进程名启动 python；无额外工作
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REBOOT) {
            OtvLog.i("backend: 收到重启指令，kill :backend 进程（热更新生效）")
            stopSelf()
            android.os.Process.killProcess(android.os.Process.myPid())
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SHUTDOWN) {
            OtvLog.i("backend: 收到明确退出指令")
            stopSelf()
            android.os.Process.killProcess(android.os.Process.myPid())
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    /** A real binding keeps :backend above cached processes during memory pressure. */
    override fun onBind(intent: Intent?): IBinder = binder

    companion object {
        const val ACTION_REBOOT = "com.qiubo.optimaltv.backend.REBOOT"
        const val ACTION_SHUTDOWN = "com.qiubo.optimaltv.backend.SHUTDOWN"

        /** P2 修复（2026-09-04）：后台期间 reboot 指令被后台 Activity 启动限制拦下时置位，
         *  回前台 flushPendingReboot 补发——旧版静默吞掉，更新已下载但 :backend 不重启，
         *  UI 却报「已生效」，实际要等下次冷启动 */
        @Volatile private var pendingReboot = false
        @Volatile private var bound = false
        @Volatile private var shuttingDown = false
        private var appContext: android.content.Context? = null
        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                bound = true
                OtvLog.i("backend: 主进程已绑定 :backend")
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                // LOW_MEMORY may kill the unbound :backend process while the player keeps running.
                // Rebind immediately so Android recreates the process and Python listener.
                bound = false
                OtvLog.w("backend: :backend 连接断开 → 重新绑定")
                rebind()
            }

            override fun onBindingDied(name: ComponentName?) {
                bound = false
                OtvLog.w("backend: :backend 绑定失效 → 重新绑定")
                rebind()
            }
        }

        /** 主进程调：拉起（或重建）:backend 进程。前台调用，startService 合法 */
        fun ensure(ctx: android.content.Context) {
            runCatching {
                val appCtx = ctx.applicationContext
                appContext = appCtx
                shuttingDown = false
                appCtx.startService(Intent(appCtx, BackendService::class.java))
                rebind()
            }.onFailure { OtvLog.w("backend: startService 失败: ${it.message}") }
        }

        private fun rebind() {
            val ctx = appContext ?: return
            if (bound || shuttingDown) return
            runCatching {
                bound = ctx.bindService(
                    Intent(ctx, BackendService::class.java),
                    connection,
                    android.content.Context.BIND_AUTO_CREATE,
                )
            }.onFailure {
                bound = false
                OtvLog.w("backend: bindService 失败: ${it.message}")
            }
            if (!bound) {
                // bindService can reject while Android is still tearing down the old process.
                // Retry from the main looper without blocking the caller.
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (!bound && !shuttingDown) rebind()
                }, 1_000L)
            }
        }

        /** Explicit exit must not let a binding recreate the backend after SHUTDOWN. */
        fun unbind() {
            val ctx = appContext
            shuttingDown = true
            if (ctx != null && bound) {
                runCatching { ctx.unbindService(connection) }
                    .onFailure { OtvLog.w("backend: unbindService 失败: ${it.message}") }
            }
            bound = false
            appContext = null
        }

        /** 热更新生效：杀 :backend → 稍候重建（新进程读新后端目录） */
        fun reboot(ctx: android.content.Context, scope: kotlinx.coroutines.CoroutineScope) {
            val delivered = runCatching {
                ctx.startService(
                    Intent(ctx, BackendService::class.java).setAction(ACTION_REBOOT))
            }.onFailure { OtvLog.w("backend: reboot 指令下发失败: ${it.message}") }.isSuccess
            if (!delivered) {
                pendingReboot = true
                OtvLog.w("backend: 应用在后台无法下发重启指令，回前台后自动补发")
                return   // 不假报「已生效」
            }
            pendingReboot = false
            scope.launch {
                kotlinx.coroutines.delay(1200)
                ensure(ctx)
                OtvLog.i("backend: :backend 进程已重建，新后端生效")
                HotUpdateManager.onBackendRebooted()
            }
        }

        /** 主进程回前台时调（HotUpdateManager.onForegroundChanged）：补发搁置的 :backend 重启 */
        fun flushPendingReboot(ctx: android.content.Context, scope: kotlinx.coroutines.CoroutineScope) {
            if (!pendingReboot) return
            OtvLog.i("backend: 回前台，补发热更重启指令")
            reboot(ctx, scope)
        }
    }
}
