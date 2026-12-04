# ====================================================================
# MuBox ProGuard Configuration
# 遵循最小权限原则: 仅保留必要的类和成员,允许混淆提高安全性
# ====================================================================

# General rules - 保留调试信息以便问题诊断
-keepattributes Signature,Exceptions,*Annotation*,SourceFile,LineNumberTable

# SnakeYAML rules - YAML 解析库
-dontwarn java.beans.**
# SnakeYAML 静态初始化会读取 class package name，不能被重打包到默认包
-keeppackagenames org.yaml.snakeyaml.**

# ====================================================================
# Native Libraries (JNI/Gomobile)
# ====================================================================

# Go (Gomobile) - gomobile 生成的 Go-Java 绑定代码
# 必须保留所有成员,因为 Go 代码通过反射调用
-keep class go.** { *; }
-dontwarn go.**

# sing-box (libbox) - 核心 VPN 库
# 必须保留所有成员,JNI 调用需要完整的类/方法签名
-keep class io.nekohasekai.libbox.** { *; }
-dontwarn io.nekohasekai.libbox.**

# ====================================================================
# Android Components (必须保留,系统通过反射调用)
# ====================================================================

# Application
-keep class com.mubox.app.SingBoxApplication { *; }

# MainActivity - 应用入口点
-keep class com.mubox.app.MainActivity { *; }

# Services - Android 系统通过 AndroidManifest 注册的服务
-keep class com.mubox.app.service.SingBoxService { *; }
-keep class com.mubox.app.service.ProxyOnlyService { *; }
-keep class com.mubox.app.ipc.SingBoxIpcService { *; }
-keep class com.mubox.app.service.VpnTileService { *; }

# BroadcastReceivers - 动态注册的 Receiver
-keep class com.mubox.app.service.SingBoxService$*Receiver { *; }

# WorkManager Workers - 后台任务调度
-keep class com.mubox.app.service.*Worker { *; }
-keep class com.mubox.app.worker.*Worker { *; }
-keepclassmembers class com.mubox.app.service.*Worker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keepclassmembers class com.mubox.app.worker.*Worker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# ====================================================================
# Data Models (JSON 序列化/反序列化)
# ====================================================================

# Sing-box 配置模型 - Gson 通过反射访问字段
# 保留所有字段名和 @SerializedName 注解,但允许混淆方法
-keep class com.mubox.app.model.** {
    <fields>;
    <init>(...);
}
-keepclassmembers class com.mubox.app.model.** {
    @com.google.gson.annotations.SerializedName <fields>;
}
# 禁止 repackage model 类，避免包名丢失导致的初始化错误
-keeppackagenames com.mubox.app.model.**

# TrafficRepository 数据类 - Gson 序列化需要保留字段名
-keep class com.mubox.app.repository.NodeTrafficStats {
    <fields>;
    <init>(...);
}
-keep class com.mubox.app.repository.DailyTrafficRecord {
    <fields>;
    <init>(...);
}
-keep class com.mubox.app.repository.TrafficSummary {
    <fields>;
    <init>(...);
}
-keep class com.mubox.app.repository.TrafficPeriod {
    <fields>;
    <init>(...);
}
# 快照文件 traffic_snapshot.json 的写方/读方/嵌套模型 - Gson 序列化需要保留字段名
# v1.1.4 正式版教训：这三个类当时没有 keep，被 R8 混淆字段名后
# gson.toJson(TrafficPersistenceSnapshot) 写出的文件用
# gson.fromJson(StoredSnapshot) 读不回来，统计页/节点卡片/首页全部为 0，
# 而 debug 预览版（无混淆）一直正常。字段上另有 @SerializedName 钉死 key，
# 与 keep 规则双保险。
-keep class com.mubox.app.repository.TrafficPersistenceSnapshot {
    <fields>;
    <init>(...);
}
-keep class com.mubox.app.repository.TrafficSnapshotFileStore$StoredSnapshot {
    <fields>;
    <init>(...);
}
-keep class com.mubox.app.repository.AppTrafficStats {
    <fields>;
    <init>(...);
}
# 快照文件存储类本身只通过方法调用，不走 Gson 反射；显式 keep 以防将来被误判为无用代码
-keep class com.mubox.app.repository.TrafficSnapshotFileStore {
    <fields>;
    <init>(...);
}

# ====================================================================
# AIDL Interfaces (进程间通信)
# ====================================================================

# AIDL 生成的接口和 Stub 类必须完整保留
-keep interface com.mubox.app.ipc.** { *; }
-keep class com.mubox.app.ipc.**$Stub { *; }
-keep class com.mubox.app.ipc.**$Stub$Proxy { *; }

# ====================================================================
# Gson (JSON 序列化库)
# ====================================================================

-keepattributes Signature, EnclosingMethod, InnerClasses

# Gson 核心类
-keep class com.google.gson.** { *; }
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# 泛型类型支持
-keep public class * implements java.lang.reflect.Type

# ====================================================================
# Kotlin (协程、反射)
# ====================================================================

# Kotlin 协程内部类 - 状态机需要保留
-keepclassmembernames class kotlinx.** {
    volatile <fields>;
}

# Kotlin 反射支持
-keep class kotlin.Metadata { *; }

# ====================================================================
# OkHttp / Retrofit (网络库)
# ====================================================================

# OkHttp 平台检测
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ====================================================================
# Suppress Warnings (已知安全的警告)
# ====================================================================

# Kotlin 内部类
-dontwarn d0.**

# Java 9+ 模块系统
-dontwarn java.lang.invoke.StringConcatFactory

# ====================================================================
# Optimization (优化选项)
# ====================================================================

# 启用代码优化(移除未使用代码)
-optimizations !code/simplification/arithmetic,!code/simplification/cast,!field/*,!class/merging/*

# 允许重新打包类到顶级包(减小 APK 体积)
# 注意：排除关键包避免 Package.getName() 返回 null 导致崩溃
# 完全禁用 repackage 以彻底解决包名丢失问题（增加约1-2MB APK大小）
# -repackageclasses ''
# -keeppackagenames com.mubox.app.**
# -keeppackagenames com.google.gson.**
# -keeppackagenames kotlin.**
# -keeppackagenames kotlinx.**

# 允许属性优化
-allowaccessmodification
