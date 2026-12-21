# JNI (TProxyService, hev-socks5-tunnel), youtubedl-android and reflection
# inside YtdlpPatcher rely on names — keep everything.
-keep class hev.htproxy.** { *; }
-keep class com.yausername.** { *; }
-keep class ru.ytunblock.app.vpn.** { *; }
-dontwarn org.apache.**
