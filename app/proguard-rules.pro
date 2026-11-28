# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile
# 混合时不使用大小写混合，混合后的类名为小写
-dontusemixedcaseclassnames

# 这句话能够使我们的项目混淆后产生映射文件
# 包含有类名->混淆后类名的映射关系
-verbose

# 保留Annotation不混淆
-keepattributes *Annotation*,InnerClasses

# 避免混淆泛型
-keepattributes Signature

# 指定混淆是采用的算法，后面的参数是一个过滤器
# 这个过滤器是谷歌推荐的算法，一般不做更改
-optimizations !code/simplification/cast,!field/*,!class/merging/*

-flattenpackagehierarchy

#############################################
#
# Android开发中一些需要保留的公共部分
#
#############################################
# 屏蔽错误Unresolved class name
#noinspection ShrinkerUnresolvedReference

# 移除Log类打印各个等级日志的代码，打正式包的时候可以做为禁log使用，这里可以作为禁止log打印的功能使用
# 记得proguard-android.txt中一定不要加-dontoptimize才起作用
# 另外的一种实现方案是通过BuildConfig.DEBUG的变量来控制
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int i(...);
    public static int w(...);
    public static int d(...);
    public static int e(...);
}

# 保持js引擎调用的java类
-keep class * extends io.legado.app.help.JsExtensions{*;}
# 数据类
-keep class **.data.entities.**{*;}
# hutool-core hutool-crypto
-keep class
!cn.hutool.core.util.RuntimeUtil,
!cn.hutool.core.util.ClassLoaderUtil,
!cn.hutool.core.util.ReflectUtil,
!cn.hutool.core.util.SerializeUtil,
!cn.hutool.core.util.ClassUtil,
cn.hutool.core.codec.**,
cn.hutool.core.util.**{*;}
-keep class cn.hutool.crypto.**{*;}
-dontwarn cn.hutool.**
# 缓存 Cookie
-keep class **.help.http.CookieStore{*;}
-keep class **.help.CacheManager{*;}
# StrResponse
-keep class **.help.http.StrResponse{*;}

# markwon
-dontwarn org.commonmark.ext.gfm.**

-keep class okhttp3.*{*;}
-keep class okio.*{*;}
-keep class com.jayway.jsonpath.*{*;}

# LiveEventBus
-keepclassmembers class androidx.lifecycle.LiveData {
    *** mObservers;
    *** mActiveCount;
}
-keepclassmembers class androidx.arch.core.internal.SafeIterableMap {
    *** size();
    *** putIfAbsent(...);
}

## ChangeBookSourceDialog initNavigationView
-keepclassmembers class androidx.appcompat.widget.Toolbar {
    *** mNavButtonView;
}

# MenuExtensions applyOpenTint
-keepnames class androidx.appcompat.view.menu.SubMenuBuilder
-keep class androidx.appcompat.view.menu.MenuBuilder {
    *** setOptionalIconsVisible(...);
    *** getNonActionItems();
}

# FileDocExtensions.kt treeDocumentFileConstructor
-keep class androidx.documentfile.provider.TreeDocumentFile {
    <init>(...);
}

# JsoupXpath
-keep,allowobfuscation class * implements org.seimicrawler.xpath.core.AxisSelector{*;}
-keep,allowobfuscation class * implements org.seimicrawler.xpath.core.NodeTest{*;}
-keep,allowobfuscation class * implements org.seimicrawler.xpath.core.Function{*;}

## JSOUP
-keep class org.jsoup.**{*;}
-dontwarn org.jspecify.annotations.NullMarked

## ExoPlayer 反射设置ua 保证该私有变量不被混淆
-keepclassmembers class androidx.media3.datasource.cache.CacheDataSource$Factory {
    *** upstreamDataSourceFactory;
}
## ExoPlayer 如果还不能播放就取消注释这个
# -keep class com.google.android.exoplayer2.** {*;}

## 对外提供api
-keep class io.legado.app.api.ReturnData{*;}

# Cronet
-keepclassmembers class org.chromium.net.X509Util {
    *** sDefaultTrustManager;
    *** sTestTrustManager;
}

# Throwable
-keepnames class * extends java.lang.Throwable
-keepclassmembernames,allowobfuscation class * extends java.lang.Throwable{*;}

# Sora Editor
-keep class org.eclipse.tm4e.** { *; }
-keep class org.joni.** { *; }

# GSYVideoPlayer
-keep class com.shuyu.gsyvideoplayer.** { *; }
-dontwarn com.shuyu.gsyvideoplayer.**

# TTS 插件 UI 控件类和编辑器 session（通过 JS 反射调用，不能被 R8 优化）
-keep class io.legado.app.help.audiobook.plugin.** { *; }
-keep class io.legado.app.help.audiobook.PluginEditorSession { *; }
-keep class io.legado.app.help.audiobook.PluginEditorSession$* { *; }
-keep class io.legado.app.help.audiobook.JReadVoicePluginRuntime { *; }
-keep class io.legado.app.help.audiobook.JReadVoicePluginRuntime$* { *; }
#-keep class com.shuyu.gsyvideoplayer.video.** { *; }
#-dontwarn com.shuyu.gsyvideoplayer.video.**
#-keep class com.shuyu.gsyvideoplayer.video.base.** { *; }
#-dontwarn com.shuyu.gsyvideoplayer.video.base.**
#-keep class com.shuyu.gsyvideoplayer.utils.** { *; }
#-dontwarn com.shuyu.gsyvideoplayer.utils.**
#-keep class com.shuyu.gsyvideoplayer.player.** {*;}
#-dontwarn com.shuyu.gsyvideoplayer.player.**
#-keep class tv.danmaku.ijk.** { *; }
#-dontwarn tv.danmaku.ijk.**
#-keep class androidx.media3.** {*;}
#-keep interface androidx.media3.**
#-keep class com.shuyu.alipay.** {*;}
#-keep interface com.shuyu.alipay.**
-keep public class * extends android.view.View{
    *** get*();
    void set*(***);
    public <init>(android.content.Context);
    public <init>(android.content.Context, java.lang.Boolean);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}


# Ktor missing classes
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean

# Ktor
-keep class io.ktor.** { *; }
-keep class kotlinx.serialization.** { *; }
-keep class io.legado.app.help.hunyuan.** { *; }
# KTOR-7298 双保险：embeddedServer 经 ServiceLoader 发现 engine factory，
# 混淆/裁剪 META-INF/services 或 factory 类会导致 release 包启动失败。
-keepattributes RuntimeVisibleAnnotations, AnnotationDefault
-keep class * implements io.ktor.server.engine.ApplicationEngineFactory { *; }
-keep class * implements io.ktor.client.engine.HttpClientEngineFactory { *; }
-keep class META-INF.services.** { *; }
-dontwarn io.ktor.**
-dontwarn kotlinx.serialization.**


-dontwarn com.sun.nio.file.SensitivityWatchEventModifier
-dontwarn org.slf4j.**


# ── Ktor 3.x 模块 lambda 反射启动修复（混元太极启动崩溃）────────────────────
# 症状：ProxyService.onStartCommand → ProxyServer.start → EmbeddedServer.start
#       抛 java.lang.IllegalArgumentException: Array has more than one element.
# 成因（ktor 3.0.3 源码）：
#   EmbeddedServerJvm.kt 对 rootConfig.modules 里每个 lambda 调 module.methodName()，
#   普通 lambda 不是 KFunction，methodName() 直接返回 "${javaClass.name}.invoke"；
#   随后 executeModuleFunction() 用这个混淆名反射加载，走到
#       val constructor = clazz.declaredConstructors.single()
#   R8 优化后该 lambda 类带有多个构造函数（合成的 + 原 Kotlin 生成的），single() 抛
#   IllegalArgumentException。ktor 只用 catch (ReloadingException) 兜底回退直接调用，
#   接不住 IllegalArgumentException，于是整个服务启动失败。
# 修法：把 ProxyServer 及其所有内部/lambda 类整体 keep 住。
#   R8 的 lambda group 优化会把多个同签名 lambda 合并成一个类、每个对应一个构造函数；
#   被 keep 的类不参与该合并，ProxyServer$start$1 这类模块 lambda 因此保持「只有自己那一个
#   构造函数」，clazz.declaredConstructors.single() 不再抛异常。
-keep class io.legado.app.help.hunyuan.proxy.ProxyServer { *; }
-keep class io.legado.app.help.hunyuan.proxy.ProxyServer$* { *; }
# ktor 用 kotlin-reflect 按名字反查模块函数，反射元数据与构造器不能被裁掉
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations, InnerClasses, Signature, Exceptions
-keep class io.ktor.server.engine.** { *; }
-keep class io.ktor.server.application.** { *; }
# KTOR-7298 双保险（摘上游 34b2b26）：ktor 3.1.3 虽为官方修复版本，
# 但 embeddedServer 仍经 ServiceLoader 发现 engine factory——混淆/裁剪
# META-INF/services 或 factory 实现类同样会让 release 包启动即失败。
-keep class * implements io.ktor.server.engine.ApplicationEngineFactory { *; }
-keep class * implements io.ktor.client.engine.HttpClientEngineFactory { *; }
-keep class META-INF.services.** { *; }
-dontwarn io.ktor.**
-dontwarn kotlinx.serialization.**
