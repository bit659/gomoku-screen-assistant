# 目前 release 关着 minify，这个文件只是给将来开启混淆时留位。
# 真要开 isMinifyEnabled = true 时，下面这几条是必须的。

# OpenCV 的 Java 层靠 JNI 按类名/方法名反射，混淆会直接崩
-keep class org.opencv.** { *; }
-dontwarn org.opencv.**

# Rapfi 是通过进程 spawn 的本地可执行文件，不受混淆影响；
# 但它的配置/网络文件名是运行时拼的，别让 R8 改字符串常量
-keep class com.gomoku.assist.RapfiEngine { *; }

# 无障碍服务由系统按 manifest 里的类名实例化，不能被改名
-keep class com.gomoku.assist.CapService { *; }
-keep class com.gomoku.assist.AssistService { *; }

# Kotlin 协程/反射的常规兜底
-dontwarn kotlinx.**
-keepclassmembers class kotlin.Metadata { public <methods>; }
