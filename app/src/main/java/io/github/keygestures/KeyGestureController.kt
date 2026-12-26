package io.github.keygestures

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * 按键双击状态机与边界处理控制器（面向 AOSP Android 17 / API 37）。
 *
 * 设计要点：
 * 1. KeyEvent 去重：若定制 ROM 的 PhoneWindowManager 子类覆写了 interceptKeyBeforeQueueing 并调用 super，
 *    通过 (downTime, eventTime, keyCode, action, repeatCount) 复用首次判定结果，避免同一按键重复计数。
 * 2. 手势 A（电源键双击 <= 400ms -> 切换手电筒）：
 *    - 亮屏与息屏均生效，单按电源键零延迟，长按 (>= 380ms，小于实测 long_press_timeout=400ms) 自动取消双击候选。
 * 3. 手势 B（息屏时，音量下键双击 <= 400ms -> 打开安全相机）：
 *    - 仅在息屏状态（!PowerManager.isInteractive）下触发，不区分媒体播放状态；亮屏时完全放行。
 * 4. 非阻塞执行：手电筒切换、屏幕唤醒与安全相机启动全部投递至独立 HandlerThread，不阻塞 InputDispatcher。
 */
class KeyGestureController {

    companion object {
        private const val TAG = "KeyGestures"

        /** 双击识别窗口：两次 ACTION_DOWN 间隔不超过 400ms */
        private const val DOUBLE_PRESS_WINDOW_MS = 400L

        /** 长按判定阈值：单次按住 >= 380ms（小于系统 long_press_timeout=400ms）即取消双击候选 */
        private const val LONG_PRESS_CANCEL_MS = 380L

        /** 双击触发后的防抖冷却期，避免三连击立刻再切一次 */
        private const val GESTURE_COOLDOWN_MS = 250L

        /** 双击电源键触发后，额外屏蔽系统相机手势的时间窗 */
        private const val POWER_CAMERA_BLOCK_WINDOW_MS = 650L

        /** WindowManagerPolicy.FLAG_INTERACTIVE = 0x20000000 */
        private const val POLICY_FLAG_INTERACTIVE = 0x20000000
    }

    private val lock = Any()

    private val workerThread = HandlerThread("KeyGesturesWorker").apply { start() }
    private val workerHandler = Handler(workerThread.looper)

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var powerManager: PowerManager? = null
    @Volatile
    private var torchHelper: TorchHelper? = null
    @Volatile
    private var cameraLauncher: SecureCameraLauncher? = null

    // ---- 同一 KeyEvent 在子类 -> super 调用链上的去重缓存 ----
    private var lastProcessedDownTime = -1L
    private var lastProcessedEventTime = -1L
    private var lastProcessedKeyCode = -1
    private var lastProcessedAction = -1
    private var lastProcessedRepeat = -1
    private var lastProcessedConsumed = false

    // ---- 电源键双击状态 ----
    private var powerFirstDownTime = 0L
    private var powerFirstTapValid = false
    private var powerCurrentlyDown = false
    private var suppressPowerUp = false
    @Volatile
    private var lastPowerDoubleTriggerTime = 0L

    // ---- 音量下键双击状态 ----
    private var volDownFirstDownTime = 0L
    private var volDownFirstTapValid = false
    private var volDownCurrentlyDown = false
    private var suppressVolDownUp = false
    private var lastVolDownDoubleTriggerTime = 0L

    fun attachContext(context: Context) {
        if (appContext != null) return
        synchronized(lock) {
            if (appContext != null) return
            appContext = context
            powerManager = context.getSystemService(PowerManager::class.java)
            torchHelper = TorchHelper(context, workerHandler)
            cameraLauncher = SecureCameraLauncher(context, workerHandler)
            XposedBridge.log("[$TAG] KeyGestureController initialized with system Context")
        }
    }

    fun ensureContext(phoneWindowManager: Any) {
        if (appContext != null) return
        runCatching {
            val ctx = XposedHelpers.getObjectField(phoneWindowManager, "mContext") as? Context
            if (ctx != null) attachContext(ctx)
        }
    }

    /**
     * 供 GestureLauncherService 兜底钩子查询：当前是否刚触发过电源键双击。
     */
    fun isWithinPowerCameraBlockWindow(): Boolean {
        val elapsed = SystemClock.uptimeMillis() - lastPowerDoubleTriggerTime
        return elapsed in 0..POWER_CAMERA_BLOCK_WINDOW_MS
    }

    /**
     * @return true 表示消费该按键事件（Hook 向系统返回 0）；false 表示放行给系统原逻辑。
     */
    fun onInterceptKeyBeforeQueueing(event: KeyEvent, policyFlags: Int): Boolean {
        if ((event.flags and KeyEvent.FLAG_FALLBACK) != 0) {
            return false
        }

        val keyCode = event.keyCode
        val action = event.action
        val downTime = event.downTime
        val eventTime = event.eventTime
        val repeatCount = event.repeatCount
        val isCanceled = (event.flags and KeyEvent.FLAG_CANCELED) != 0

        synchronized(lock) {
            if (downTime == lastProcessedDownTime &&
                eventTime == lastProcessedEventTime &&
                keyCode == lastProcessedKeyCode &&
                action == lastProcessedAction &&
                repeatCount == lastProcessedRepeat
            ) {
                return lastProcessedConsumed
            }

            val consumed = if (isCanceled) {
                resetStateOnCancel(keyCode)
                false
            } else {
                when (keyCode) {
                    KeyEvent.KEYCODE_POWER -> handlePowerKey(event, action)
                    KeyEvent.KEYCODE_VOLUME_DOWN -> handleVolumeDownKey(event, action, policyFlags)
                    else -> {
                        if (action == KeyEvent.ACTION_DOWN) {
                            powerFirstTapValid = false
                            volDownFirstTapValid = false
                        }
                        false
                    }
                }
            }

            lastProcessedDownTime = downTime
            lastProcessedEventTime = eventTime
            lastProcessedKeyCode = keyCode
            lastProcessedAction = action
            lastProcessedRepeat = repeatCount
            lastProcessedConsumed = consumed
            return consumed
        }
    }

    private fun resetStateOnCancel(keyCode: Int) {
        when (keyCode) {
            KeyEvent.KEYCODE_POWER -> {
                powerCurrentlyDown = false
                powerFirstTapValid = false
                suppressPowerUp = false
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                volDownCurrentlyDown = false
                volDownFirstTapValid = false
                suppressVolDownUp = false
            }
        }
    }

    // =========================================================================
    // 手势 A：连按两次电源键 (<= 400ms) -> 切换手电筒（亮屏/息屏均生效）
    // =========================================================================
    private fun handlePowerKey(event: KeyEvent, action: Int): Boolean {
        when (action) {
            KeyEvent.ACTION_DOWN -> {
                // 边界 1：长按重复事件（电源菜单 / 熄屏长按电源键手电筒 torch_power_button_gesture=1）
                if (event.repeatCount > 0) {
                    powerFirstTapValid = false
                    return false
                }

                powerCurrentlyDown = true

                // 边界 2：组合键冲突（电源键 + 音量下键 截屏）
                if (volDownCurrentlyDown) {
                    powerFirstTapValid = false
                    volDownFirstTapValid = false
                    return false
                }

                val now = event.eventTime

                // 边界 3：防抖冷却期
                if (now - lastPowerDoubleTriggerTime in 0..GESTURE_COOLDOWN_MS) {
                    powerFirstTapValid = false
                    return false
                }

                val delta = now - powerFirstDownTime
                if (powerFirstTapValid && delta in 1..DOUBLE_PRESS_WINDOW_MS) {
                    powerFirstTapValid = false
                    powerFirstDownTime = 0L
                    lastPowerDoubleTriggerTime = now
                    suppressPowerUp = true

                    XposedBridge.log("[$TAG] Power double-press detected (${delta}ms) -> toggling torch")
                    torchHelper?.toggleTorch()
                    return true
                }

                // 第一次按下：立即放行（单按电源键零延迟）
                powerFirstDownTime = now
                powerFirstTapValid = true
                return false
            }

            KeyEvent.ACTION_UP -> {
                powerCurrentlyDown = false

                if (suppressPowerUp) {
                    suppressPowerUp = false
                    return true
                }

                // 边界 4：按住时间 >= 380ms（长按释放）取消双击候选
                if (powerFirstTapValid && (event.eventTime - powerFirstDownTime) >= LONG_PRESS_CANCEL_MS) {
                    powerFirstTapValid = false
                    powerFirstDownTime = 0L
                }
                return false
            }

            else -> return false
        }
    }

    // =========================================================================
    // 手势 B：息屏时，连按两次音量下键 (<= 400ms) -> 打开安全相机
    // =========================================================================
    private fun handleVolumeDownKey(event: KeyEvent, action: Int, policyFlags: Int): Boolean {
        // 关键边界：第二次音量下键触发安全相机并唤醒屏幕后，紧随的 ACTION_UP 到达时屏幕可能已亮；
        // 优先消费该配对 UP，避免多余音量下调或误触快门。
        if (action == KeyEvent.ACTION_UP && suppressVolDownUp) {
            volDownCurrentlyDown = false
            suppressVolDownUp = false
            return true
        }

        // 仅在息屏状态下识别双击；亮屏状态完全不拦截
        if (isScreenInteractive(policyFlags)) {
            volDownFirstTapValid = false
            if (action == KeyEvent.ACTION_UP) volDownCurrentlyDown = false
            return false
        }

        when (action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount > 0) {
                    volDownFirstTapValid = false
                    return false
                }

                volDownCurrentlyDown = true

                if (powerCurrentlyDown) {
                    powerFirstTapValid = false
                    volDownFirstTapValid = false
                    return false
                }

                val now = event.eventTime

                if (now - lastVolDownDoubleTriggerTime in 0..GESTURE_COOLDOWN_MS) {
                    volDownFirstTapValid = false
                    return false
                }

                val delta = now - volDownFirstDownTime
                if (volDownFirstTapValid && delta in 1..DOUBLE_PRESS_WINDOW_MS) {
                    volDownFirstTapValid = false
                    volDownFirstDownTime = 0L
                    lastVolDownDoubleTriggerTime = now
                    suppressVolDownUp = true

                    XposedBridge.log("[$TAG] Screen-off VolDown double-press (${delta}ms) -> launching secure camera")
                    cameraLauncher?.launchSecureCamera()
                    return true
                }

                volDownFirstDownTime = now
                volDownFirstTapValid = true
                return false
            }

            KeyEvent.ACTION_UP -> {
                volDownCurrentlyDown = false
                if (volDownFirstTapValid && (event.eventTime - volDownFirstDownTime) >= LONG_PRESS_CANCEL_MS) {
                    volDownFirstTapValid = false
                    volDownFirstDownTime = 0L
                }
                return false
            }

            else -> return false
        }
    }

    private fun isScreenInteractive(policyFlags: Int): Boolean {
        val pm = powerManager
        if (pm != null) {
            return pm.isInteractive
        }
        return (policyFlags and POLICY_FLAG_INTERACTIVE) != 0
    }
}
