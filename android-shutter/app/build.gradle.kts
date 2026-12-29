diff --git a/android-shutter/app/build.gradle.kts b/android-shutter/app/build.gradle.kts
index 3fa0d28..b2c3d4e 100644
--- a/android-shutter/app/build.gradle.kts
+++ b/android-shutter/app/build.gradle.kts
@@ -9,7 +9,7 @@ val snapbridgeBuildId = providers.gradleProperty("snapbridgeBuildId")
     .orNull?.trim().orEmpty().ifEmpty { "dev" }
 val snapbridgeVersionCode = providers.gradleProperty("snapbridgeVersionCode")
     .orNull?.toIntOrNull() ?: 6
-val snapbridgeVersionName = "2.0"
+val snapbridgeVersionName = "2.1"
 
 android {
     namespace = "com.snapbridge.shutter"
