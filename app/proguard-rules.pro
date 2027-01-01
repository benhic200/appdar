# R8 release configuration. Libraries (Hilt, Room, Retrofit, Compose, Moshi,
# Play Services) provide their own consumer rules. Keep only dynamically
# accessed application contracts; never keep the complete app/package tree.

# Stack traces and reflective generic/annotation information.
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault
-keep class kotlin.Metadata { *; }

# Moshi Kotlin reflection: preserve the exact JSON field names and constructors.
-keep class com.benhic.appdar.data.remote.geocoding.GeocodingResponse { *; }
-keep class com.benhic.appdar.data.remote.geocoding.Address { *; }
-keep,allowoptimization interface com.benhic.appdar.data.remote.geocoding.GeocodingService { *; }

# Room resolves the generated implementation from the database class name.
# Preserve this specific database and implementation, not every entity/DAO.
-keep,allowoptimization class com.benhic.appdar.data.database.AppDatabase { *; }
-keep,allowoptimization class com.benhic.appdar.data.database.AppDatabase_Impl { *; }

# Existing launcher widget bindings and pending intents must retain component names.
# Manifest entry points also receive automatic Android Gradle Plugin keep rules.
-keep,allowoptimization class com.benhic.appdar.** extends android.appwidget.AppWidgetProvider { public <init>(); }
-keep,allowoptimization class com.benhic.appdar.** extends android.content.BroadcastReceiver { public <init>(); }
-keep,allowoptimization class com.benhic.appdar.** extends android.app.Service { public <init>(); }
-keep,allowoptimization class com.benhic.appdar.** extends android.app.Activity { public <init>(); }
-keep,allowoptimization class com.benhic.appdar.** extends android.app.Application { public <init>(); }

# Enum values are persisted in settings and regional asset filenames.
-keep,allowoptimization enum com.benhic.appdar.data.local.settings.DistanceUnit { *; }
-keep,allowoptimization enum com.benhic.appdar.data.local.settings.ThemeMode { *; }
-keep,allowoptimization enum com.benhic.appdar.data.local.settings.WidgetTheme { *; }
-keep,allowoptimization enum com.benhic.appdar.data.local.settings.RegionPreference { *; }
-keep,allowoptimization enum com.benhic.appdar.data.local.profiles.ProfileId { *; }
-keep,allowoptimization enum com.benhic.appdar.data.nearby.NearbyBranchFinder$Region { *; }

# Preserve Parcelable creator entry points (standard Android contract).
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
