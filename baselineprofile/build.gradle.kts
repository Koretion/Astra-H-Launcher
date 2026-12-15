plugins {
    id("com.android.test")
    id("org.jetbrains.kotlin.android")
    id("androidx.baselineprofile")
}

// Genera el Baseline Profile del launcher en un emulador o dispositivo conectado (API 33+ sin
// root): ./gradlew :app:generateBaselineProfile -PtargetAbi=x86_64
// El resultado va a app/src/release/generated/baselineProfiles y se versiona. En el emulador hay
// que usar -gpu host: con swiftshader o guest el 3D del launcher tumba el emulador.
android {
    namespace = "com.ts10.inspector.baselineprofile"
    compileSdk = 34

    defaultConfig {
        minSdk = 29
        targetSdk = 34
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    targetProjectPath = ":app"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

baselineProfile {
    useConnectedDevices = true
}

dependencies {
    implementation("androidx.test.ext:junit:1.2.1")
    implementation("androidx.test.uiautomator:uiautomator:2.3.0")
    implementation("androidx.benchmark:benchmark-macro-junit4:1.2.4")
}
