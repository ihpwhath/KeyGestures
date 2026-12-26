# 保留 Xposed 入口类，防止 R8 混淆或裁剪导致 LSPosed 无法加载
-keep class io.github.keygestures.MainHook { *; }

# Xposed API 由运行时框架注入，忽略编译期未打包类的警告
-dontwarn de.robv.android.xposed.**
