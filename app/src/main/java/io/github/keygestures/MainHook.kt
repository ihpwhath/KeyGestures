package io.github.keygestures

import android.content.Context
import android.view.KeyEvent
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LSPosed / Xposed 模块入口（面向 Android 17 / API 37 类原生 AOSP 框架，services.jar）。
 *
 * Hook 策略（仅作用于 system_server，即 packageName == "android"）：
 * 1. 主路径 — PhoneWindowManager：
 *    - Hook PhoneWindowManager#init：获取系统 Context，并检查实际运行时子类；
 *      若定制 ROM 继承了 PhoneWindowManager 且覆写了 interceptKeyBeforeQueueing，则自动补挂 Hook
 *      （配合 KeyGestureController 的 KeyEvent 去重机制，避免 super 调用链重复计数）。
 *    - Hook PhoneWindowManager#interceptKeyBeforeQueueing：在按键入队前识别电源键双击与息屏时的
 *      音量下键双击，命中后返回 0 消费第二次 DOWN/UP。
 * 2. 拦截系统写死的「双击电源键开相机」（多路兜底，缺失自动跳过并打日志）：
 *    - 主防线：interceptKeyBeforeQueueing 消费第二次电源键。
 *    - 纵深防线 A：GestureLauncherService#handleCameraGesture（仅拦截 source == 1 即电源键双击，保留 5 连击 SOS）。
 *    - 纵深防线 B：PhoneWindowManager$PowerKeyRule#onMultiPress(count == 2)。
 */
class MainHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "KeyGestures"
        private const val TARGET_PACKAGE = "android"

        private const val CLASS_PHONE_WINDOW_MANAGER =
            "com.android.server.policy.PhoneWindowManager"
        private const val CLASS_POWER_KEY_RULE =
            "com.android.server.policy.PhoneWindowManager\$PowerKeyRule"
        private const val CLASS_GESTURE_LAUNCHER_SERVICE =
            "com.android.server.GestureLauncherService"

        // android.app.StatusBarManager.CAMERA_LAUNCH_SOURCE_POWER_DOUBLE_TAP = 1
        private const val CAMERA_LAUNCH_SOURCE_POWER_DOUBLE_TAP = 1

        private val initialized = AtomicBoolean(false)
    }

    private val controller = KeyGestureController()
    private val hookedInterceptClasses: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap())

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return
        if (!initialized.compareAndSet(false, true)) return

        XposedBridge.log("[$TAG] Loading AOSP hooks into system_server (android)")
        val classLoader = lpparam.classLoader

        hookPhoneWindowManager(classLoader)
        hookGestureLauncherService(classLoader)
        hookPowerKeyRuleFallback(classLoader)
    }

    private fun hookPhoneWindowManager(classLoader: ClassLoader) {
        val pwmClass = findClassOrNull(CLASS_PHONE_WINDOW_MANAGER, classLoader) ?: return

        // 1) 在 PhoneWindowManager.init 执行后提取 mContext，并检查定制 ROM 是否使用了覆写子类
        val initHooks = XposedBridge.hookAllMethods(pwmClass, "init", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val instance = param.thisObject ?: return
                runCatching {
                    val context = XposedHelpers.getObjectField(instance, "mContext") as? Context
                    if (context != null) {
                        controller.attachContext(context)
                    }
                }.onFailure {
                    XposedBridge.log("[$TAG] Error attaching Context in PhoneWindowManager.init: $it")
                }

                // 若实际运行实例是定制 ROM 的子类，检查其是否覆写了 interceptKeyBeforeQueueing 并补挂
                val runtimeClass = instance.javaClass
                if (runtimeClass != pwmClass && runtimeClass.name !in hookedInterceptClasses) {
                    hookInterceptKeyOnClass(runtimeClass, isRuntimeSubclass = true)
                }
            }
        })
        XposedBridge.log("[$TAG] Hooked PhoneWindowManager.init (${initHooks.size} method(s))")

        // 2) 主 Hook 点：PhoneWindowManager.interceptKeyBeforeQueueing(KeyEvent, int)
        hookInterceptKeyOnClass(pwmClass, isRuntimeSubclass = false)
    }

    private fun hookInterceptKeyOnClass(clazz: Class<*>, isRuntimeSubclass: Boolean) {
        if (!hookedInterceptClasses.add(clazz.name)) return

        val declaredTargets = clazz.declaredMethods.filter { it.name == "interceptKeyBeforeQueueing" }
        if (declaredTargets.isEmpty()) {
            if (isRuntimeSubclass) {
                XposedBridge.log("[$TAG] Runtime subclass ${clazz.name} inherits PhoneWindowManager.interceptKeyBeforeQueueing")
            }
            return
        }

        var count = 0
        for (method in declaredTargets) {
            runCatching {
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val event = param.args.getOrNull(0) as? KeyEvent ?: return
                        val policyFlags = param.args.getOrNull(1) as? Int ?: return

                        controller.ensureContext(param.thisObject)

                        val consumed = runCatching {
                            controller.onInterceptKeyBeforeQueueing(event, policyFlags)
                        }.onFailure {
                            XposedBridge.log("[$TAG] Error handling key ${event.keyCode}: $it")
                        }.getOrDefault(false)

                        if (consumed) {
                            // 返回 0：不传递 ACTION_PASS_TO_USER，也不附带 ACTION_WAKE_UP
                            param.result = 0
                        }
                    }
                })
                count++
            }.onFailure {
                XposedBridge.log("[$TAG] Failed to hook ${clazz.name}.${method.name}: $it")
            }
        }

        val note = if (isRuntimeSubclass) " [runtime subclass]" else ""
        XposedBridge.log("[$TAG] Hooked ${clazz.name}.interceptKeyBeforeQueueing ($count method(s))$note")
    }

    /**
     * 纵深防线 A：拦截 AOSP GestureLauncherService 的双击电源键开相机。
     * 仅拦截 source == 1 (CAMERA_LAUNCH_SOURCE_POWER_DOUBLE_TAP) 或刚触发电源双击的屏蔽窗，
     * 保留 5 连击紧急呼叫 (SOS) 及其他手势。
     */
    private fun hookGestureLauncherService(classLoader: ClassLoader) {
        val glsClass = findClassOrNull(CLASS_GESTURE_LAUNCHER_SERVICE, classLoader) ?: return

        val hooks = XposedBridge.hookAllMethods(
            glsClass,
            "handleCameraGesture",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val isPowerDoubleTapSource = param.args.any { arg ->
                        arg is Int && arg == CAMERA_LAUNCH_SOURCE_POWER_DOUBLE_TAP
                    }
                    if (isPowerDoubleTapSource || controller.isWithinPowerCameraBlockWindow()) {
                        XposedBridge.log("[$TAG] Blocked GestureLauncherService.handleCameraGesture")
                        param.result = false
                    }
                }
            }
        )
        XposedBridge.log("[$TAG] Hooked GestureLauncherService.handleCameraGesture (${hooks.size} method(s))")
    }

    /**
     * 纵深防线 B：拦截 Android 15~17 PhoneWindowManager$PowerKeyRule#onMultiPress(count == 2)。
     */
    private fun hookPowerKeyRuleFallback(classLoader: ClassLoader) {
        val ruleClass = findClassOrNull(CLASS_POWER_KEY_RULE, classLoader) ?: return

        val hooks = XposedBridge.hookAllMethods(
            ruleClass,
            "onMultiPress",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val count = param.args.getOrNull(1) as? Int ?: return
                    if (count == 2) {
                        XposedBridge.log("[$TAG] Blocked PowerKeyRule.onMultiPress(count=2)")
                        param.result = null
                    }
                }
            }
        )
        XposedBridge.log("[$TAG] Hooked PowerKeyRule.onMultiPress (${hooks.size} method(s))")
    }

    private fun findClassOrNull(className: String, classLoader: ClassLoader): Class<*>? {
        return runCatching {
            XposedHelpers.findClass(className, classLoader)
        }.onFailure {
            XposedBridge.log("[$TAG] Optional class not found (skipped): $className")
        }.getOrNull()
    }
}
