plugins {
    id("com.android.application")
}

// The game's public key (pk_…, from the Ludport dashboard; not a secret) and the API, for this check app only:
//   ./gradlew :example:installDebug -Pludport.publicKey=pk_… [-Pludport.baseUrl=http://localhost:8787]
// A stack on this computer: run `adb reverse tcp:8787 tcp:8787` and `adb reverse tcp:7777 tcp:7777` first, then use
// localhost. The library refuses plain http:// to any other address, 10.0.2.2 included (INSECURE_CONNECTION).
// or pass them when launching: adb shell am start -n com.ludport.check/.MainActivity --es publicKey pk_… --es baseUrl …
val publicKey = (findProperty("ludport.publicKey") as String?) ?: "pk_YOUR_GAME_PUBLIC_KEY"
val baseUrl = (findProperty("ludport.baseUrl") as String?) ?: "https://api.ludport.com"

android {
    namespace = "com.ludport.check"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.ludport.check"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "LUDPORT_PUBLIC_KEY", "\"$publicKey\"")
        buildConfigField("String", "LUDPORT_BASE_URL", "\"$baseUrl\"")
    }
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes {
        release {
            // Shrunk like a shipped game, to check the library needs no R8 rules. Signed with the debug key so it
            // installs on an emulator; a real release uses your own signing config.
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
        // The shrunk release build, but able to reach a local stack like the debug build: for checking R8 on an emulator.
        create("minified") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
        }
    }
    sourceSets {
        getByName("minified") {
            manifest.srcFile("src/debug/AndroidManifest.xml")
            res.srcDir("src/debug/res")
        }
    }
}

dependencies {
    implementation(project(":ludport"))
}
