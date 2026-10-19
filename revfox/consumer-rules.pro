# kotlinx.serialization keeps generated serializers reachable through the
# companion; R8 needs to be told for the SDK's wire and cache models.
-keepclassmembers @kotlinx.serialization.Serializable class com.revfox.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class com.revfox.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# The advertising ID is read by name from Google's ads identifier library, when the app has it.
-keep class com.google.android.gms.ads.identifier.AdvertisingIdClient {
    public static ** getAdvertisingIdInfo(android.content.Context);
}
-keep class com.google.android.gms.ads.identifier.AdvertisingIdClient$Info {
    public java.lang.String getId();
    public boolean isLimitAdTrackingEnabled();
}
-dontwarn com.google.android.gms.ads.identifier.**
