# What R8 cannot see is needed: classes and members the libraries reach by name. What the launcher itself uses is added
# by the build (android-port-build's java_libraries.py traces its references).
-dontobfuscate
-keepattributes Signature,InnerClasses,EnclosingMethod,Exceptions,*Annotation*

# protobuf-java reads and writes fields through accessors it looks up by name; JavaSteam calls newBuilder the same way.
-keepclassmembers class * extends com.google.protobuf.GeneratedMessage { <fields>; <methods>; }
-keepclassmembers class * extends com.google.protobuf.GeneratedMessage$Builder { <fields>; <methods>; }
-keepclassmembers class * implements com.google.protobuf.ProtocolMessageEnum { <methods>; }
-keepclassmembers enum * { public static **[] values(); public static ** valueOf(java.lang.String); }

# JavaSteam creates message bodies, headers and services from their class objects.
-keepclassmembers class in.dragonbra.javasteam.** { <init>(...); }

# Bouncy Castle finds its algorithms by class name: only those Steam's protocol uses.
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { public *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.AES** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.RSA** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.rsa.** { *; }

# Optional parts that are not packaged: other TLS providers, a logging backend, depot decompression.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.openjsse.**
-dontwarn org.slf4j.impl.**
-dontwarn org.graalvm.**
-dontwarn com.oracle.svm.**
-dontwarn org.codehaus.mojo.**
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.spongycastle.**
-dontwarn java.lang.management.**
-dontwarn javax.naming.**
