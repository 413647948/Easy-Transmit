# JNA finds native methods, structure fields and callbacks by reflection.
-dontwarn java.awt.**
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class * extends com.sun.jna.** { *; }
-keep class uniffi.easy_transmit_ffi.** { *; }
