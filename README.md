# KeyGestures (LSPosed 模块)

面向 Android 17 (API 37) 类原生（AOSP 系）定制 ROM 的轻量级 LSPosed 按键手势模块（作用于 `/system/framework/services.jar` / `system_server`），无桌面图标、无第三方运行时依赖。

## 功能概览

1. **双击电源键（间隔 ≤ 400ms）→ 切换手电筒**
   - 亮屏与息屏状态均生效，手电筒开变关、关变开，并与系统快捷开关及熄屏长按电源键手电筒（`torch_power_button_gesture=1`）实时同步。
   - 三层拦截系统写死的「双击电源键打开相机」（`double_tap_power_button_gesture_enabled=1`），双击时只切换手电筒、不拉起相机。
   - 单按电源键（亮屏/熄屏）与长按电源键（`long_press_timeout=400`）零延迟、不受影响。
2. **息屏时，双击音量下键（间隔 ≤ 400ms）→ 打开安全相机**
   - 仅在息屏（`!PowerManager.isInteractive`）状态下触发，不区分是否正在播放媒体；亮屏状态下完全放行，保持系统原生音量调节。
   - 优先使用通用 `MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE`（附带移植版小米相机锁屏安全 Extra），命中系统多相机弹窗或无法解析时自动兜底至 `com.android.camera` / `.AssistantCamera`。

## Hook 架构（AOSP 主路径 + 轻量兜底）

| 模块组件 | Hook 目标（缺失自动跳过并打日志） | 设计理由 |
| :--- | :--- | :--- |
| 按键拦截 | `com.android.server.policy.PhoneWindowManager#interceptKeyBeforeQueueing` + `init` 后对定制子类动态检查补挂 | 按 AOSP 标准路径拦截物理按键；若定制 ROM 继承了 `PhoneWindowManager` 且覆写该方法，运行时自动补挂，配合 `KeyGestureController` 的 `KeyEvent` 去重避免重复计数。 |
| 拦截双击电源开相机 | 1) 消费第二次电源键 `DOWN`/`UP`；2) `GestureLauncherService#handleCameraGesture(source==1)`；3) `PhoneWindowManager$PowerKeyRule#onMultiPress(count==2)` | 三层纵深拦截 AOSP 双击电源开相机路径，同时保留 5 连击紧急呼叫 (SOS)。 |
| 手电筒控制 | 标准 `CameraManager.setTorchMode(cameraId, enabled)` + `TorchCallback` | 显式优先校验并锁定后置主摄 `cameraId = "0"`（再按数值 ID 升序兜底），并实时同步快捷开关与长按手电筒状态。 |
| 安全相机启动 | `PowerManager.wakeUp` + `STILL_IMAGE_CAMERA_SECURE`（规避 `ResolverActivity` 并兜底 `com.android.camera/.AssistantCamera`）+ `startActivityAsUser(..., UserHandle.CURRENT)` | 息屏唤醒后直接锁屏拍照、退出回到锁屏，兼容内置小米相机与后续更换默认相机。 |

## 构建环境与编译步骤

- **JDK**：OpenJDK 17+
- **Gradle**：9.6.0（`gradle/wrapper/gradle-wrapper.properties` 已固定）
- **AGP**：9.5.0（支持最高 API 37，默认内置 Kotlin，无需 `org.jetbrains.kotlin.android`）
- **Android SDK**：`platforms;android-37` + `build-tools;36.0.0` 或 `37.x`

```bash
# 确保已设置 ANDROID_HOME 或在根目录创建 local.properties (sdk.dir=...)
gradle wrapper --gradle-version 9.6.0
./gradlew assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。安装后在 LSPosed 勾选 **系统框架 (`android`)** 并重启生效；排查日志：

```bash
adb logcat -s LSPosed-Bridge:I | grep KeyGestures
```
