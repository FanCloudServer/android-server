# Keep OkHttp / Okio / Kotlin Coroutines
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement

# Keep Manifest-referenced entry points explicitly
-keep public class com.fancloud.androidserver.AndroidServerApp
-keep public class com.fancloud.androidserver.MainActivity
-keep public class com.fancloud.androidserver.core.connection.UnifiedPushService
-keep public class com.fancloud.androidserver.core.connection.BootReceiver
-keep public class com.fancloud.androidserver.plugins.clipboard.ClipboardProxyActivity
-keep public class com.fancloud.androidserver.plugins.clipboard.ClipboardShareActivity
-keep public class com.fancloud.androidserver.plugins.clipboard.ClipboardTileService
