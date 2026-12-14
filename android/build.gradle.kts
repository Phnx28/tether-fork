plugins {
    id("com.android.application") version "8.13.2" apply false
    id("com.android.library") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.21" apply false
    id("org.jetbrains.dokka") version "2.3.1" apply false
}

subprojects {
    if (name in listOf("core", "app", "helper", "client")) {
        apply(from = rootProject.file("gradle/jacoco.gradle.kts"))
    }
}
