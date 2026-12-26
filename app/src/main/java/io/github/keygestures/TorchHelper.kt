package io.github.keygestures

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.VibrationEffect
import android.os.VibratorManager
import de.robv.android.xposed.XposedBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 手电筒控制器（针对小米 14 多摄与实测 cameraId="0" 优化）：
 *
 * cameraId 选取优先级：
 * 1. 优先校验 id == "0"：若 "0" 存在且同时满足 LENS_FACING_BACK 与 FLASH_INFO_AVAILABLE == true，
 *    直接锁定 "0"（与目标机实测日志一致，不受 HAL 返回 cameraIdList 顺序影响）。
 * 2. 否则将 cameraIdList 按数值 ID 升序排列，选取最小 ID 的后置带闪光灯摄像头。
 * 3. 最终兜底：选取最小 ID 的任意带闪光灯摄像头。
 *
 * 同时注册 CameraManager.TorchCallback 实时同步真实手电筒状态，确保与系统快捷开关及
 * 系统自带的熄屏长按电源键手电筒（torch_power_button_gesture=1）状态完全一致。
 */
class TorchHelper(
    private val context: Context,
    private val workerHandler: Handler
) {
    companion object {
        private const val TAG = "KeyGestures"
        private const val PREFERRED_BACK_CAMERA_ID = "0"
    }

    private val cameraManager: CameraManager? =
        context.getSystemService(CameraManager::class.java)
    private val vibratorManager: VibratorManager? =
        context.getSystemService(VibratorManager::class.java)

    @Volatile
    private var targetCameraId: String? = null

    private val torchEnabled = AtomicBoolean(false)

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (targetCameraId == null || cameraId == targetCameraId) {
                torchEnabled.set(enabled)
            }
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId == targetCameraId) {
                torchEnabled.set(false)
            }
        }
    }

    init {
        workerHandler.post {
            val cm = cameraManager ?: return@post
            targetCameraId = resolveBackFlashCameraId(cm)
            runCatching {
                cm.registerTorchCallback(torchCallback, workerHandler)
            }.onFailure {
                XposedBridge.log("[$TAG] Failed to register TorchCallback: $it")
            }
            XposedBridge.log("[$TAG] TorchHelper initialized, selected cameraId=$targetCameraId")
        }
    }

    fun toggleTorch() {
        workerHandler.post {
            val cm = cameraManager
            if (cm == null) {
                XposedBridge.log("[$TAG] CameraManager unavailable")
                return@post
            }

            val cameraId = targetCameraId ?: resolveBackFlashCameraId(cm).also {
                targetCameraId = it
            }
            if (cameraId == null) {
                XposedBridge.log("[$TAG] No camera with flash unit found")
                return@post
            }

            val nextState = !torchEnabled.get()
            try {
                cm.setTorchMode(cameraId, nextState)
                torchEnabled.set(nextState)
                performHapticClick()
                XposedBridge.log("[$TAG] Torch set to $nextState (cameraId=$cameraId)")
            } catch (e: CameraAccessException) {
                XposedBridge.log("[$TAG] CameraAccessException when toggling torch: ${e.reason} - ${e.message}")
            } catch (t: Throwable) {
                XposedBridge.log("[$TAG] Unexpected error toggling torch: $t")
            }
        }
    }

    private fun resolveBackFlashCameraId(cm: CameraManager): String? {
        return try {
            val ids = cm.cameraIdList
            val flashCandidates = mutableListOf<String>()
            var backBest: String? = null
            var anyBest: String? = null

            // 按数值 ID 升序检查，保证在多颗后置镜头均上报闪光灯时稳定选中最小 ID（主摄 "0"）
            val sortedIds = ids.sortedWith(
                compareBy<String>({ it.toIntOrNull() ?: Int.MAX_VALUE }, { it })
            )

            // 1) 显式优先校验 "0"
            if (PREFERRED_BACK_CAMERA_ID in ids) {
                val chars0 = cm.getCameraCharacteristics(PREFERRED_BACK_CAMERA_ID)
                val hasFlash0 = chars0.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing0 = chars0.get(CameraCharacteristics.LENS_FACING)
                if (hasFlash0 && facing0 == CameraCharacteristics.LENS_FACING_BACK) {
                    XposedBridge.log("[$TAG] Confirmed preferred back flash cameraId=$PREFERRED_BACK_CAMERA_ID (all=${sortedIds.joinToString()})")
                    return PREFERRED_BACK_CAMERA_ID
                }
            }

            // 2) 数值升序遍历所有摄像头，优先后置带闪光灯，次选任意带闪光灯
            for (id in sortedIds) {
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                if (!hasFlash) continue

                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                flashCandidates.add("$id(facing=$facing)")
                if (anyBest == null) {
                    anyBest = id
                }
                if (backBest == null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    backBest = id
                }
            }

            val chosen = backBest ?: anyBest
            XposedBridge.log("[$TAG] Flash-capable cameras=${flashCandidates.joinToString()}, chosen=$chosen")
            chosen
        } catch (t: Throwable) {
            XposedBridge.log("[$TAG] Failed to enumerate cameraIdList: $t")
            null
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
