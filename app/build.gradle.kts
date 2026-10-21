import java.util.Properties
import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Secrets live in local.properties (never committed): GEMINI_API_KEY=..., optional GEMINI_MODEL=..., AI_RELAY_URL=...,
// and the release signing key: RELEASE_STORE_FILE, RELEASE_STORE_PASSWORD, RELEASE_KEY_ALIAS, RELEASE_KEY_PASSWORD.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use(::load)
}
fun localProp(name: String, default: String = ""): String = (localProps.getProperty(name) ?: default).replace("\"", "")
val debugRelayOverride = providers.gradleProperty("echoflow.debugRelayUrl").orNull.orEmpty().trim().trimEnd('/')

android {
    namespace = "com.echoflow.app"
    compileSdk = 35

    defaultConfig {
        minSdk = 30 // AccessibilityAction.ACTION_IME_ENTER
        targetSdk = 35
        buildConfigField("String", "GEMINI_API_KEY", "\"${localProp("GEMINI_API_KEY")}\"")
        buildConfigField("String", "GEMINI_MODEL", "\"${localProp("GEMINI_MODEL", "gemini-flash-lite-latest")}\"")
        // Optional: EchoFlow's Claude relay (relay/, Worker echoflow-ai), so AI help works with no key in the app.
        // Empty until that Worker is deployed; the app then runs without shared AI help.
        buildConfigField("String", "AI_RELAY_URL", "\"${localProp("AI_RELAY_URL").trimEnd('/')}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    // One codebase, two apps. `prism`: the Samsung PRISM hackathon app (com.echoflow, the identity the
    // jury judged), continued as v1.3 for the final demo. `beta`: the startup build (app.tryechoflow),
    // which installs next to it. Turn on only one of the two accessibility services at a time.
    flavorDimensions += "edition"
    productFlavors {
        create("prism") {
            dimension = "edition"
            applicationId = "com.echoflow"
            versionCode = 18
            versionName = "1.3.0"
        }
        create("beta") {
            dimension = "edition"
            applicationId = "app.tryechoflow" // tryechoflow.app reversed
            versionCode = 17
            versionName = "2.0.0-beta.2"
        }
    }

    testOptions {
        unitTests.all { it.useJUnitPlatform() }
    }

    // The beta's release key lives outside the repo; local.properties points to it. Without those
    // entries a release build comes out unsigned, so it can never ship signed with the debug key.
    val releaseStore = localProp("RELEASE_STORE_FILE")
    signingConfigs {
        if (releaseStore.isNotBlank()) {
            create("release") {
                storeFile = file(releaseStore)
                storePassword = localProp("RELEASE_STORE_PASSWORD")
                keyAlias = localProp("RELEASE_KEY_ALIAS")
                keyPassword = localProp("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            if (debugRelayOverride.isNotBlank()) {
                val uri = runCatching { URI(debugRelayOverride) }.getOrNull()
                require(uri != null && uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") &&
                    uri.port == 8787 && uri.rawPath.isNullOrEmpty() && uri.userInfo == null &&
                    uri.rawQuery == null && uri.rawFragment == null) {
                    "echoflow.debugRelayUrl must be http://127.0.0.1:8787 or http://localhost:8787"
                }
                buildConfigField("String", "AI_RELAY_URL", "\"$debugRelayOverride\"")
            }
        }
        release {
            isMinifyEnabled = false
            if (releaseStore.isNotBlank()) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.3")
}
