# Keep line numbers for readable crash reports.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Preserve every enum constant name and valueOf/values in domain models so R8 never
# breaks persisted DataStore / JSON settings across app updates.
-keepclassmembers enum com.littlekenzy.lumencam.domain.model.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keep enum com.littlekenzy.lumencam.domain.model.** { *; }
