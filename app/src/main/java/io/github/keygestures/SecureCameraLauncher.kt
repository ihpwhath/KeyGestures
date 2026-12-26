package io.github.keygestures

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.MediaStore
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * 安全相机启动器（兼容默认小米相机 com.android.camera/.AssistantCamera 与通用相机）：
 *
 * Intent 构造采用「通用安全 Intent 优先 + 小米相机定向兜底」策略：
 * 1. 首选：通用隐式 Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE)，
 *    并附加小米相机锁屏安全 Extra（ShowCameraWhenLocked / StartActivityWhenLocked）。
 *    - 只要系统能唯一解析到某个真实相机（非 ResolverActivity），就直接按通用 Intent 启动。
 * 2. 定向包名兜底：若安装了多款相机导致隐式 Intent 落到 android/ResolverActivity（锁屏上会弹解锁框），
 *    或未解析到目标，则先为 STILL_IMAGE_CAMERA_SECURE 指定 setPackage("com.android.camera") 重新解析。
 * 3. 显式组件兜底：若仍无法解析，且检测到 com.android.camera/.AssistantCamera 存在，则显式指定该组件启动。
 * 4. 最终兜底：回退至通用 STILL_IMAGE_CAMERA。
 */
class SecureCameraLauncher(
    private val context: Context,
    private val workerHandler: Handler
) {
    companion object {
        private const val TAG = "KeyGestures"

        // android.os.PowerManager.WAKE_REASON_CAMERA_LAUNCH = 5
        private const val WAKE_REASON_CAMERA_LAUNCH = 5

        // AOSP SystemUI 约定的相机启动来源 Extra
        private const val EXTRA_CAMERA_LAUNCH_SOURCE = "com.android.systemui.camera_launch_source"
        private const val CAMERA_LAUNCH_SOURCE_POWER_DOUBLE_TAP = 1

        // 小米相机（com.android.camera）在锁屏安全模式下识别的标志位
        private const val EXTRA_MIUI_SHOW_WHEN_LOCKED = "ShowCameraWhenLocked"
        private const val EXTRA_MIUI_START_WHEN_LOCKED = "StartActivityWhenLocked"

        private const val XIAOMI_CAMERA_PKG = "com.android.camera"
        private const val XIAOMI_ASSISTANT_CAMERA_CLS = "com.android.camera.AssistantCamera"
    }

    private val powerManager: PowerManager? =
        context.getSystemService(PowerManager::class.java)
    private val vibratorManager: VibratorManager? =
        context.getSystemService(VibratorManager::class.java)

    fun launchSecureCamera() {
        workerHandler.post {
            try {
                performHapticClick()
                // 仅在息屏状态下唤醒屏幕；亮屏锁屏界面直接启动安全相机即可
                if (powerManager?.isInteractive != true) {
                    wakeUpDisplay()
                }

                val intent = buildSecureCameraIntent()
                startActivityForCurrentUser(intent)
                XposedBridge.log(
                    "[$TAG] Launched secure camera: action=${intent.action}, " +
                        "pkg=${intent.`package`}, component=${intent.component}"
                )
            } catch (t: Throwable) {
                XposedBridge.log("[$TAG] Failed to launch secure camera: $t")
            }
        }
    }

    private fun buildSecureCameraIntent(): Intent {
        val pm = context.packageManager

        // 1) 首选通用隐式安全相机 Intent
        val implicitSecure = createBaseCameraIntent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE)
        val implicitResolved = pm.resolveActivity(implicitSecure, PackageManager.MATCH_DEFAULT_ONLY)
        if (implicitResolved != null && !isSystemResolver(implicitResolved.activityInfo?.packageName, implicitResolved.activityInfo?.name)) {
            return implicitSecure
        }

        // 2) 若命中多相机选择弹窗 (ResolverActivity) 或无解析结果，尝试限定到小米相机包名
        val miuiPkgSecure = createBaseCameraIntent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE).apply {
            setPackage(XIAOMI_CAMERA_PKG)
        }
        val miuiPkgResolved = pm.resolveActivity(miuiPkgSecure, PackageManager.MATCH_DEFAULT_ONLY)
        if (miuiPkgResolved != null && !isSystemResolver(miuiPkgResolved.activityInfo?.packageName, miuiPkgResolved.activityInfo?.name)) {
            XposedBridge.log("[$TAG] Constrained STILL_IMAGE_CAMERA_SECURE to $XIAOMI_CAMERA_PKG")
            return miuiPkgSecure
        }

        // 3) 显式回退到实测存在的小米相机入口 com.android.camera/.AssistantCamera
        val explicitComponent = ComponentName(XIAOMI_CAMERA_PKG, XIAOMI_ASSISTANT_CAMERA_CLS)
        val hasAssistantCamera = runCatching {
            pm.getActivityInfo(explicitComponent, 0) != null
        }.getOrDefault(false)
        if (hasAssistantCamera) {
            XposedBridge.log("[$TAG] Falling back to explicit component $explicitComponent")
            return createBaseCameraIntent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE).apply {
                component = explicitComponent
            }
        }

        // 4) 最终兜底：通用 STILL_IMAGE_CAMERA
        XposedBridge.log("[$TAG] Falling back to implicit STILL_IMAGE_CAMERA")
        return createBaseCameraIntent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
    }

    private fun createBaseCameraIntent(action: String): Intent {
        return Intent(action).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_CAMERA_LAUNCH_SOURCE, CAMERA_LAUNCH_SOURCE_POWER_DOUBLE_TAP)
            putExtra(EXTRA_MIUI_SHOW_WHEN_LOCKED, true)
            putExtra(EXTRA_MIUI_START_WHEN_LOCKED, true)
        }
    }

    private fun isSystemResolver(packageName: String?, className: String?): Boolean {
        if (packageName == "android") return true
        return className?.contains("ResolverActivity", ignoreCase = true) == true
    }

    @Suppress("DEPRECATION")
    private fun wakeUpDisplay() {
        val pm = powerManager ?: return
        val now = SystemClock.uptimeMillis()

        val wokeWithReason = runCatching {
            XposedHelpers.callMethod(
                pm,
                "wakeUp",
                now,
                WAKE_REASON_CAMERA_LAUNCH,
                "KeyGestures:VolDownCamera"
            )
            true
        }.getOrDefault(false)
        if (wokeWithReason) return

        val wokeLegacy = runCatching {
            XposedHelpers.callMethod(pm, "wakeUp", now, "KeyGestures:VolDownCamera")
            true
        }.getOrDefault(false)
        if (wokeLegacy) return

        runCatching {
            val wl = pm.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "KeyGestures:VolDownCamera"
            )
            wl.acquire(1500L)
        }
    }

    private fun startActivityForCurrentUser(intent: Intent) {
        val startedAsCurrent = runCatching {
            val currentUser = XposedHelpers.getStaticObjectField(UserHandle::class.java, "CURRENT")
            XposedHelpers.callMethod(context, "startActivityAsUser", intent, currentUser)
            true
        }.getOrDefault(false)

        if (!startedAsCurrent) {
            context.startActivity(intent)
        }
    }

    private fun performHapticClick() {
        runCatching {
            vibratorManager?.defaultVibrator?.vibrate(
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
            )
        }
    }
}
