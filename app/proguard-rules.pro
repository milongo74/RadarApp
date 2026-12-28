# Keep Room entities, DAOs and WorkManager workers
-keep class com.radarapp.data.local.** { *; }
-keep class com.radarapp.data.sync.** { *; }

# Keep GMS location classes safe when GMS is absent on car head units
-dontwarn com.google.android.gms.**
