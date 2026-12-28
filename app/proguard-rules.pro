# Keep Room entities and DAOs
-keep class com.radarapp.data.local.** { *; }

# Keep GMS location classes safe when GMS is absent on car head units
-dontwarn com.google.android.gms.**
