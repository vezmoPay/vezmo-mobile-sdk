# The card vault's encryption (com.evervault.sdk:evervault-core), as its own documentation asks: the BouncyCastle
# provider and the JCA classes it loads by name, and the SDK itself.
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.** { *; }
-keep class * extends javax.crypto.** { *; }
-keep class com.evervault.sdk.** { *; }
-dontwarn org.bouncycastle.**
