# WorkManager 2.10.x depends on Room 2.6.1, whose consumer rule
# `-keep class * extends androidx.room.RoomDatabase` keeps the class but not
# its no-arg constructor. Under R8 full mode (the default since AGP 8) the
# constructor of androidx.work.impl.WorkDatabase_Impl is removed and a release
# build crashes at startup with
# NoSuchMethodException: androidx.work.impl.WorkDatabase_Impl.<init> [].
# Room 2.7 ships this exact rule; keep it here until WorkManager depends on it.
-keep class * extends androidx.room.RoomDatabase { void <init>(); }
