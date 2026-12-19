// Pinned toolchain (JDK 17). AGP 8.13 supports compileSdk/targetSdk 36
// (Android 16, required by Google Play for new apps since 31 Aug 2026).
plugins {
    id("com.android.application") version "8.13.0" apply false
    id("org.jetbrains.kotlin.android") version "2.2.20" apply false
}
