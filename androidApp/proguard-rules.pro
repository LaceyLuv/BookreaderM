# BookReader Mobile Release R8 rules.
# Keep only runtime reflection, WebView JS bridges, Room KMP database construction,
# kotlinx.serialization models, and Readium 3.1.2 (which ships no consumer rules).

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable

# App entry points, Fragment reflection (AndroidFragment<EpubHostFragment>), and ViewModel
-keep class org.bookreader.mobile.MainActivity { *; }
-keep class org.bookreader.mobile.epub.EpubHostFragment { *; }
-keep class org.bookreader.mobile.ui.AppViewModel { *; }
-keep class * extends androidx.fragment.app.Fragment {
    public <init>();
}
-keep class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
-keep class * implements androidx.viewbinding.ViewBinding {
    public static * bind(android.view.View);
    public static * inflate(...);
}

# WebView @JavascriptInterface bridges (critical for Readium EPUB navigation/selection/taps)
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep @android.webkit.JavascriptInterface class * { *; }

# Room KMP 2.8.3 database construction & DAOs/entities
-keep class org.bookreader.mobile.database.BookReaderDatabase { *; }
-keep class org.bookreader.mobile.database.BookReaderDatabase_Impl { *; }
-keep class org.bookreader.mobile.database.BookReaderDatabaseConstructor { *; }
-keep class org.bookreader.mobile.database.**Entity { *; }
-keep class * extends androidx.room.RoomDatabase {
    <init>();
}
-keep class * implements androidx.room.RoomDatabaseConstructor { *; }

# kotlinx.serialization models and generated serializers
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keepclassmembers class org.bookreader.mobile.** {
    *** Companion;
}
-keepclasseswithmembers class org.bookreader.mobile.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class org.bookreader.mobile.**$$serializer { *; }

# Custom Readium Publication.Service looked up via KClass
-keep class org.bookreader.mobile.epub.BoundedEpubSearchService { *; }

# Readium 3.1.2 ships no consumer-rules.pro; preserve its EPUB Navigator/WebView/Publication API
# while allowing R8 to strip unused Media3/audiobook/PDF/LCP/OPDS code and shrink Compose/Kotlin.
-keep class org.readium.r2.navigator.R2BasicWebView { *; }
-keep class org.readium.r2.navigator.R2WebView { *; }
-keep class org.readium.r2.navigator.epub.** { *; }
-keep class org.readium.r2.navigator.html.** { *; }
-keep class org.readium.r2.navigator.pager.** { *; }
-keep class org.readium.r2.navigator.preferences.** { *; }
-keep class org.readium.r2.navigator.input.** { *; }
-keep class org.readium.r2.navigator.Decoration** { *; }
-keep class org.readium.r2.shared.publication.** { *; }
-keep class org.readium.r2.shared.util.Url { *; }
-keep class org.readium.r2.shared.util.AbsoluteUrl { *; }
-keep class org.readium.r2.shared.util.RelativeUrl { *; }
-keep class org.readium.r2.shared.util.mediatype.** { *; }
-keep class org.readium.r2.streamer.parser.epub.** { *; }

# Parcelable CREATOR fields (used by Readium Parcelize models and Android intents)
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# ProfileInstaller startup initializer
-keep class androidx.profileinstaller.ProfileInstallerInitializer { *; }
