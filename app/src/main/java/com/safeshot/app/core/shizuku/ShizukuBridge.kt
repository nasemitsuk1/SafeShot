package com.safeshot.app.core.shizuku

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.util.concurrent.atomic.AtomicBoolean

enum class ShizukuState {
    NOT_INSTALLED,
    NOT_RUNNING,
    PERMISSION_REQUIRED,
    READY
}

object ShizukuBridge {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val REQUEST_CODE_SHIZUKU = 1001

    private val hiddenApiInitialized = AtomicBoolean(false)
    private val listenersRegistered = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    private val _state = MutableStateFlow(ShizukuState.NOT_RUNNING)
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        appContext?.let { refresh(it) }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        val ctx = appContext
        if (ctx != null) {
            refresh(ctx)
        } else {
            _state.value = ShizukuState.NOT_RUNNING
        }
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
            if (requestCode == REQUEST_CODE_SHIZUKU) {
                appContext?.let { refresh(it) }
            }
        }

    fun ensureHiddenApiBypassInitialized() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            hiddenApiInitialized.compareAndSet(false, true)
        ) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
        }
    }

    fun registerListeners(context: Context) {
        val applicationContext = context.applicationContext
        appContext = applicationContext
        ensureHiddenApiBypassInitialized()
        if (listenersRegistered.compareAndSet(false, true)) {
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            }
        }
        refresh(applicationContext)
    }

    fun refresh(context: Context): ShizukuState {
        val applicationContext = context.applicationContext
        appContext = applicationContext
        val nextState = computeState(applicationContext)
        _state.value = nextState
        return nextState
    }

    private fun computeState(context: Context): ShizukuState {
        val pingOk = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!pingOk) {
            return if (isShizukuInstalled(context)) {
                ShizukuState.NOT_RUNNING
            } else {
                ShizukuState.NOT_INSTALLED
            }
        }
        val supported = runCatching { !Shizuku.isPreV11() }.getOrDefault(false)
        if (!supported) {
            return ShizukuState.NOT_RUNNING
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        return if (granted) ShizukuState.READY else ShizukuState.PERMISSION_REQUIRED
    }

    fun isShizukuInstalled(context: Context): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    SHIZUKU_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            }
            true
        }.getOrDefault(false)
    }

    fun isReady(): Boolean {
        return runCatching {
            Shizuku.pingBinder() &&
                !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun requestPermission(): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return@runCatching false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                appContext?.let { refresh(it) }
                return@runCatching true
            }
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            true
        }.getOrDefault(false)
    }

    fun openShizukuApp(context: Context): Boolean {
        return runCatching {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
                ?: return@runCatching false
            launchIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
    }

    fun wrapSystemService(serviceName: String): IBinder? {
        ensureHiddenApiBypassInitialized()
        if (!isReady()) return null
        return runCatching {
            val binder = SystemServiceHelper.getSystemService(serviceName) ?: return@runCatching null
            ShizukuBinderWrapper(binder)
        }.getOrNull()
    }
}
