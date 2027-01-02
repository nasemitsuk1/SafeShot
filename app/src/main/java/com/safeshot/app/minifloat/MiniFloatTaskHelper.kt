package com.safeshot.app.minifloat

import android.annotation.SuppressLint
import android.content.ComponentName
import android.os.Bundle
import android.os.IBinder
import android.view.InputEvent
import com.safeshot.app.core.shizuku.ShizukuBridge

@SuppressLint("PrivateApi")
object MiniFloatTaskHelper {

    private fun getAtm(): Any? {
        val wrapped = ShizukuBridge.wrapSystemService("activity_task") ?: return null
        val stub = Class.forName("android.app.IActivityTaskManager\$Stub")
        return stub.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
    }

    private fun getAm(): Any? {
        val wrapped = ShizukuBridge.wrapSystemService("activity") ?: return null
        val stub = Class.forName("android.app.IActivityManager\$Stub")
        return stub.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
    }

    private fun getInputManager(): Any? {
        val wrapped = ShizukuBridge.wrapSystemService("input") ?: return null
        val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
        return stub.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
    }

    /**
     * Returns the topmost non-launcher, non-self taskId on the primary display (displayId = 0).
     */
    fun getTopMainTaskId(myPackageName: String): Int {
        val atm = getAtm() ?: return -1
        val methods = atm.javaClass.methods.filter { it.name == "getTasks" }
        var tasks: List<*>? = null

        for (m in methods) {
            try {
                tasks = when (m.parameterCount) {
                    1 -> m.invoke(atm, 10) as? List<*>
                    3 -> m.invoke(atm, 10, false, false) as? List<*>
                    4 -> m.invoke(atm, 10, false, false, 0) as? List<*>
                    else -> continue
                }
                if (tasks != null) break
            } catch (_: Throwable) {
            }
        }

        tasks?.forEach { task ->
            if (task == null) return@forEach
            val cls = task.javaClass
            val taskId = runCatching { cls.getField("taskId").getInt(task) }.getOrDefault(-1)
            val displayId = runCatching { cls.getField("displayId").getInt(task) }.getOrDefault(0)
            val topActivity = runCatching {
                cls.getField("topActivity").get(task) as? ComponentName
            }.getOrNull() ?: runCatching {
                cls.getField("baseActivity").get(task) as? ComponentName
            }.getOrNull()

            val pkg = topActivity?.packageName ?: ""
            if (displayId == 0 &&
                taskId > 0 &&
                pkg != myPackageName &&
                !pkg.contains("launcher", ignoreCase = true)
            ) {
                return taskId
            }
        }
        return -1
    }

    /**
     * Moves a task root to the target displayId.
     */
    fun moveTaskToDisplay(taskId: Int, displayId: Int): Boolean {
        if (taskId <= 0) return false
        return runCatching {
            val atm = getAtm() ?: return false
            val method = atm.javaClass.getMethod(
                "moveRootTaskToDisplay",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            method.invoke(atm, taskId, displayId)
            true
        }.getOrDefault(false)
    }

    /**
     * Restores the main display task to front so dismissing the floating task does not steal focus.
     */
    fun bringTaskToFront(taskId: Int): Boolean {
        if (taskId <= 0) return false

        val atm = getAtm()
        if (atm != null) {
            val started = runCatching {
                val method = atm.javaClass.getMethod(
                    "startActivityFromRecents",
                    Int::class.javaPrimitiveType,
                    Bundle::class.java
                )
                val res = method.invoke(atm, taskId, null) as? Int
                res != null && res >= 0
            }.getOrDefault(false)
            if (started) return true

            val focused = runCatching {
                val method = atm.javaClass.getMethod(
                    "setFocusedRootTask",
                    Int::class.javaPrimitiveType
                )
                method.invoke(atm, taskId)
                true
            }.getOrDefault(false)
            if (focused) return true
        }

        val am = getAm()
        if (am != null) {
            val moved = runCatching {
                val method = am.javaClass.methods.firstOrNull {
                    it.name == "moveTaskToFront" && it.parameterCount == 5
                } ?: return@runCatching false
                method.invoke(am, null, "com.android.shell", taskId, 0, null)
                true
            }.getOrDefault(false)
            if (moved) return true
        }

        return false
    }

    /**
     * Injects an input event onto the virtual display asynchronously.
     */
    fun injectInputEvent(event: InputEvent, displayId: Int) {
        runCatching {
            val setDisplayId = InputEvent::class.java.getMethod(
                "setDisplayId",
                Int::class.javaPrimitiveType
            )
            setDisplayId.invoke(event, displayId)

            val im = getInputManager() ?: return
            val inject = im.javaClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
            // 0 = INJECT_INPUT_EVENT_MODE_ASYNC
            inject.invoke(im, event, 0)
        }
    }
}
