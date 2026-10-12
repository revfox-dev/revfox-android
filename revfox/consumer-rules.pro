# kotlinx.serialization keeps generated serializers reachable through the
# companion; R8 needs to be told for the SDK's wire and cache models.
-keepclassmembers @kotlinx.serialization.Serializable class com.revfox.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class com.revfox.** {
    kotlinx.serialization.KSerializer serializer(...);
}
