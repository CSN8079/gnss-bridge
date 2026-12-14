# GNSS Bridge R8 rules.
# The app does not use reflection for anything user-facing, but the embedded QR scanner
# and zxing look up a few classes by name.

# zxing-android-embedded keeps its decoder classes reachable via resources/reflection.
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**

# JCE lookups by algorithm name ("EC", "ECDH", "AES/GCM/NoPadding", "HmacSHA256") are string based.
-keep class io.github.csn8079.gnssbridge.proto.Crypto { *; }
-keep class io.github.csn8079.gnssbridge.proto.SecureChannel { *; }

# Keep line numbers for readable stack traces in diagnostics.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
