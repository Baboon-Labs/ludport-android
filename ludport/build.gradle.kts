plugins {
    id("com.android.library")
    `maven-publish`
}

// The version lives in one place, Ludport.VERSION in the source; the publication uses the same value.
val ludportVersion: String = Regex("""const val VERSION: String = "([^"]+)"""")
    .find(file("src/main/kotlin/com/ludport/Ludport.kt").readText())
    ?.groupValues?.get(1)
    ?: error("Ludport.VERSION not found in Ludport.kt")

android {
    namespace = "com.ludport"
    compileSdk = 37
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        // JVM unit tests touch android.util / android.os only through stubs that return defaults.
        unitTests.isReturnDefaultValues = true
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

kotlin {
    explicitApi()
}

// Gradle does not track a test's environment variables. Without this, asking for the integration tests right after a
// plain test run is "up to date" and silently skips them.
tasks.withType<Test>().configureEach {
    for (name in listOf("LUDPORT_TEST_BASE_URL", "LUDPORT_TEST_PUBLIC_KEY", "LUDPORT_TEST_LINE_PUBLIC_KEY", "LUDPORT_TEST_MAP_PUBLIC_KEY")) {
        inputs.property(name, providers.environmentVariable(name).orElse(""))
    }
}

dependencies {
    api("com.squareup.okhttp3:okhttp:5.5.1")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.lifecycle:lifecycle-process:2.11.1")
    implementation("androidx.annotation:annotation:1.9.1")

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            // JitPack serves this as com.github.Baboon-Labs:ludport-android:<version>.
            groupId = "com.github.Baboon-Labs"
            artifactId = "ludport-android"
            version = ludportVersion
            afterEvaluate { from(components["release"]) }
            pom {
                name.set("Ludport for Android")
                description.set("Online multiplayer for Android apps and games: rooms, players, shared state and events.")
                url.set("https://github.com/Baboon-Labs/ludport-android")
                licenses {
                    // The game's developer chooses one of the two.
                    license {
                        name.set("Ludport Library License 1.0")
                        url.set("https://ludport.com/license/")
                    }
                    license {
                        name.set("GPL-2.0-or-later")
                        url.set("https://www.gnu.org/licenses/old-licenses/gpl-2.0.html")
                    }
                }
                developers {
                    developer {
                        name.set("Baboon Labs")
                    }
                }
                scm {
                    url.set("https://github.com/Baboon-Labs/ludport-android")
                    connection.set("scm:git:https://github.com/Baboon-Labs/ludport-android.git")
                }
            }
        }
    }
}
