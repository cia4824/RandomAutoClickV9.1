package com.randomautoclicker

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.Method

/**
 * Low-latency MotionEvent injector backed by Shizuku (shell UID 2000),
 * similar to the Shizuku/ADB activation bridge used by Panda Touch Pro.
 */
object ShizukuTouchInjector {
    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private const val INJECT_MODE_ASYNC = 0
    private const val DEDICATED_POINTER_ID = 9

    const val SRC_TOUCHSCREEN = "touchscreen"
    const val SRC_MOUSE = "mouse"
    const val SRC_STYLUS = "stylus"

    @Volatile private var sourceMode: String = SRC_TOUCHSCREEN
    @Volatile private var bypassDone = false
    @Volatile private var cachedInputMgr: Any? = null
    @Volatile private var cachedInjectMethod: Method? = null
    @Volatile private var cachedParamCount = 0
    @Volatile private var setDisplayIdMethod: Method? = null

    @Volatile private var activeDownTime: Long? = null
    @Volatile private var activeX = 0f
    @Volatile private var activeY = 0f
    @Volatile private var activeSourceMode: String = SRC_TOUCHSCREEN
    @Volatile private var lastError: String? = null
    @Volatile private var lastErrorShown = false

    fun setSourceMode(mode: String) {
        val next = when (mode) {
            SRC_MOUSE -> SRC_MOUSE
            SRC_STYLUS -> SRC_STYLUS
            else -> SRC_TOUCHSCREEN
        }
        if (next != sourceMode) {
            releaseIfHeld()
            sourceMode = next
        }
    }

    fun activeSourceLabel(): String = when (sourceMode) {
        SRC_MOUSE -> "Mouse"
        SRC_STYLUS -> "Stylus"
        else -> "Touchscreen"
    }

    fun consumeLastError(): String? {
        val e = lastError ?: return null
        if (lastErrorShown) return null
        lastErrorShown = true
        return e
    }

    fun isShizukuInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
        true
    }.getOrDefault(false)

    fun isBinderReady(): Boolean = runCatching {
        Shizuku.pingBinder()
    }.getOrDefault(false)

    fun hasPermission(): Boolean = runCatching {
        if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return@runCatching false
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun isReady(): Boolean = isBinderReady() && hasPermission()

    fun requestPermission(requestCode: Int): Boolean = runCatching {
        if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return@runCatching false
        Shizuku.requestPermission(requestCode)
        true
    }.getOrDefault(false)

    fun statusLabel(context: Context): String {
        if (!isShizukuInstalled(context)) return "Chua cai app Shizuku"
        if (!isBinderReady()) return "Chua khoi dong (bam Start trong app Shizuku)"
        if (!hasPermission()) return "Da chay, chua cap quyen"
        return "Da san sang (UID 2000 · ${activeSourceLabel()})"
    }

    @Synchronized
    fun reset() {
        cachedInputMgr = null
        cachedInjectMethod = null
        cachedParamCount = 0
    }

    private fun ensureHiddenApiBypass() {
        if (bypassDone) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("L") }
        }
        bypassDone = true
    }

    @Synchronized
    private fun ensureInjector(): Pair<Any, Method>? {
        if (!isReady()) {
            reset()
            return null
        }
        val existingMgr = cachedInputMgr
        val existingMethod = cachedInjectMethod
        if (existingMgr != null && existingMethod != null) {
            return Pair(existingMgr, existingMethod)
        }

        ensureHiddenApiBypass()
        return runCatching {
            val rawBinder = SystemServiceHelper.getSystemService("input")
                ?: throw IllegalStateException("Khong lay duoc Input service")
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val mgr = asInterface.invoke(null, wrapped)
                ?: throw IllegalStateException("IInputManager asInterface null")

            val methods = mgr.javaClass.methods
            val method = methods.firstOrNull {
                it.name == "injectInputEvent" && it.parameterTypes.size == 2 &&
                    InputEvent::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            } ?: methods.firstOrNull {
                it.name == "injectInputEvent" && it.parameterTypes.size == 3 &&
                    InputEvent::class.java.isAssignableFrom(it.parameterTypes[0])
            } ?: methods.firstOrNull {
                it.name == "injectInputEventToTarget" && it.parameterTypes.size == 3 &&
                    InputEvent::class.java.isAssignableFrom(it.parameterTypes[0])
            } ?: throw NoSuchMethodException("Khong tim thay injectInputEvent")

            method.isAccessible = true
            if (setDisplayIdMethod == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setDisplayIdMethod = runCatching {
                    MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
                }.getOrNull()
            }

            cachedInputMgr = mgr
            cachedInjectMethod = method
            cachedParamCount = method.parameterTypes.size
            Pair(mgr, method)
        }.onFailure { t ->
            lastError = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            reset()
        }.getOrNull()
    }

    private fun buildTouchEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float,
        mode: String
    ): MotionEvent {
        val toolType = when (mode) {
            SRC_MOUSE -> MotionEvent.TOOL_TYPE_MOUSE
            SRC_STYLUS -> MotionEvent.TOOL_TYPE_STYLUS
            else -> MotionEvent.TOOL_TYPE_FINGER
        }
        val source = when (mode) {
            SRC_MOUSE -> InputDevice.SOURCE_MOUSE
            SRC_STYLUS -> InputDevice.SOURCE_STYLUS
            else -> InputDevice.SOURCE_TOUCHSCREEN
        }
        val pointerId = if (mode == SRC_TOUCHSCREEN) DEDICATED_POINTER_ID else 0
        val deviceId = if (mode == SRC_TOUCHSCREEN) 0 else -1
        val buttonState = if (mode == SRC_MOUSE && action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) {
            MotionEvent.BUTTON_PRIMARY
        } else {
            0
        }
        val props = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = pointerId
                this.toolType = toolType
            }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = if (action == MotionEvent.ACTION_UP) 0f else 1.0f
                size = 0.05f
            }
        )
        val ev = MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            1,
            props,
            coords,
            0,
            buttonState,
            1.0f,
            1.0f,
            deviceId,
            0,
            source,
            0
        )
        runCatching { setDisplayIdMethod?.invoke(ev, 0) }
        return ev
    }

    private fun inject(ev: MotionEvent): Boolean {
        val (mgr, method) = ensureInjector() ?: return false
        return runCatching {
            val res = when {
                cachedParamCount == 2 -> method.invoke(mgr, ev, INJECT_MODE_ASYNC)
                method.name == "injectInputEventToTarget" -> method.invoke(mgr, ev, INJECT_MODE_ASYNC, -1)
                else -> method.invoke(mgr, ev, INJECT_MODE_ASYNC, 0)
            }
            val ok = (res as? Boolean) ?: true
            if (!ok) {
                lastError = "injectInputEvent tra ve false"
            } else {
                lastError = null
                lastErrorShown = false
            }
            ok
        }.onFailure { t ->
            lastError = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            reset()
        }.getOrDefault(false)
    }

    fun dispatchDown(x: Float, y: Float): Long? {
        // Never send two ACTION_DOWNs without an intervening ACTION_UP (prevents ACTION_CANCEL freezes)
        if (activeDownTime != null) {
            releaseIfHeld()
        }
        val mode = sourceMode
        val now = SystemClock.uptimeMillis()
        val ev = buildTouchEvent(now, now, MotionEvent.ACTION_DOWN, x, y, mode)
        return try {
            val ok = inject(ev)
            if (ok) {
                activeDownTime = now
                activeX = x
                activeY = y
                activeSourceMode = mode
                now
            } else {
                null
            }
        } finally {
            ev.recycle()
        }
    }

    fun dispatchMove(downTime: Long, x: Float, y: Float): Boolean {
        if (activeDownTime != downTime) return false
        val mode = activeSourceMode
        val now = SystemClock.uptimeMillis().coerceAtLeast(downTime)
        val ev = buildTouchEvent(downTime, now, MotionEvent.ACTION_MOVE, x, y, mode)
        return try {
            val ok = inject(ev)
            if (ok) {
                activeX = x
                activeY = y
            }
            ok
        } finally {
            ev.recycle()
        }
    }

    fun dispatchUp(downTime: Long, x: Float, y: Float): Boolean {
        val mode = activeSourceMode
        val now = SystemClock.uptimeMillis().coerceAtLeast(downTime)
        val ev = buildTouchEvent(downTime, now, MotionEvent.ACTION_UP, x, y, mode)
        return try {
            inject(ev)
        } finally {
            ev.recycle()
            if (activeDownTime == downTime) {
                activeDownTime = null
            }
        }
    }

    fun releaseIfHeld() {
        val dt = activeDownTime ?: return
        val x = activeX
        val y = activeY
        val mode = activeSourceMode
        activeDownTime = null
        val now = SystemClock.uptimeMillis().coerceAtLeast(dt)
        val ev = buildTouchEvent(dt, now, MotionEvent.ACTION_UP, x, y, mode)
        try {
            inject(ev)
        } finally {
            ev.recycle()
        }
    }
}
