import com.android.build.api.artifact.SingleArtifact

plugins {
    alias(libs.plugins.android.application)
    // No kotlin.android: AGP 9.0+ ships built-in Kotlin (see RadioCapullo).
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "tech.capullo.quantumcast"
    compileSdk = 36

    defaultConfig {
        applicationId = "tech.capullo.quantumcast"
        // minSdk 23 (Android 6), the floor CapulloTube and Telecloud already ship. java.time
        // (recording schedules, station zones, favorites export) is native only from API 26,
        // so it relies on the core-library desugaring enabled in compileOptions.
        minSdk = 23
        targetSdk = 36
        versionCode = 19
        versionName = "1.2"
        // Runner for the device-level smoke test (MainSmokeTest / EmulatorSmoke CI).
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release signing. Keystore + passwords come from env vars (CI secrets wired in Build.yml;
    // exported vars for a local release build on the Windows host). If the keystore isn't present (e.g. a
    // fork PR without secrets) the release build is left unsigned rather than failing, so CI still
    // validates the build.
    val releaseKeystore = System.getenv("RELEASE_KEYSTORE_FILE")
        ?.let(::file)
        ?.takeIf { it.exists() && it.length() > 0L }
    if (releaseKeystore == null) {
        // Configuration-time, so it prints on every invocation - including assembleDebug, where it
        // is expected and harmless. It matters for :app:assembleRelease (left unsigned) and for
        // :app:assembleRig, which silently falls back to the debug key: a rig APK built this way
        // cannot install over a release build, and the INSTALL_FAILED_UPDATE_INCOMPATIBLE that
        // follows reads like a signature bug rather than a missing secret.
        logger.warn(
            "RELEASE_KEYSTORE_FILE is unset or empty: release will be unsigned and the rig " +
                "variant will be debug-signed, so it will NOT install over a release build.",
        )
    }
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = System.getenv("RELEASE_STORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // Minify OFF for the 1.0.0 cut: keeps the release APK code-identical to the debug build
            // already device-verified. R8/shrinking is a separate, later hardening task (the
            // reflectively-loaded FFmpeg decoder needs keep-rules + a device check first).
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        // Rig build: debuggable, but signed with the RELEASE key so it installs straight over a
        // release build. That combination is the point, and Telecloud has the same type.
        //
        // The phones of the rig carry release builds. MainActivity's `--es dbg <name>` hooks return
        // unless the build is debuggable, and a debug build has another signer: it installs only
        // after an uninstall, which wipes the favorites, the playlists and the settings. Same key =
        // install -r just works, and isDebuggable enables the hooks and `run-as`.
        //
        // The same applicationId as release, deliberately: an applicationIdSuffix would install
        // side by side with empty data, which is exactly what we are avoiding.
        //
        // Falls back to the debug key when the keystore is absent (fork PRs, CI without secrets) so
        // the variant still builds; it just cannot install over a release build in that case. That
        // fallback warns at configuration time, and CI fails the build if a keystore IS present but
        // the rig APK did not end up carrying the release cert.
        //
        // Identity comes from versionName, not versionCode: a versionCode lives in defaultConfig
        // and would move release too, and the two builds have to share one so that install -r
        // works in BOTH directions without --allow-downgrade. So rig reports "1.2-rig" and release
        // reports "1.2" at the same versionCode - `dumpsys package tech.capullo.quantumcast` tells
        // them apart, and so does the apk-named filename.
        //
        // Never publish a rig APK: it upgrades a real install in place and `run-as` can then read
        // the app's data. Build.yml uploads the release APK only and fails if that ever changes.
        create("rig") {
            initWith(getByName("debug"))
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            isDebuggable = true
            versionNameSuffix = "-rig"
            // The sibling libraries (composite builds) have only debug and release.
            matchingFallbacks += listOf("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Backports java.time below API 26 for the app (recording schedules, station zones,
        // favorites export) and for NewPipeExtractor v0.24.2 inside capullo-source-radiobrowser.
        // The extractor also calls URLEncoder/URLDecoder with a Charset (API 33, read from its
        // jar with javap). CapulloTube enabled desugaring when its smoke matrix showed the
        // extractor failing on API 28 to 32 with NoSuchMethodError for another JDK call
        // (Collectors.toUnmodifiableList), and uses the same _nio flavour.
        isCoreLibraryDesugaringEnabled = true
    }

    // New DSL for Kotlin 2.3 / AGP 9.x (mirrors RadioCapullo). compilerOptions, NOT jvmToolchain(17):
    // the Windows host JBR is 21 with no standalone JDK 17 to provision.
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            // Kotlin 2.3 annotation-target opt-in (bears on serialization + Room annotations).
            freeCompilerArgs.add("-Xannotation-default-target=param-property")
        }
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        // The store failure paths log through android.util.Log, which the unit-test android.jar
        // only stubs: without this a test that reaches such a path fails on the log call.
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

// Self-identifying APK copies: quantumcast-v<versionName>-vc<versionCode>-<variant>.apk under
// build/outputs/apk-named/<variant>/, produced automatically after each assemble. Uses only the
// public artifacts API (SingleArtifact.APK) - no internal AGP classes - so it survives AGP upgrades.
// The standard app-<variant>.apk stays in place for installDebug and friends.
androidComponents {
    onVariants { variant ->
        // The variant's OWN versionName, not defaultConfig's, so a versionNameSuffix reaches the
        // filename: the rig APK is quantumcast-v1.2-rig-vc19-rig.apk.
        val vn = variant.outputs.first().versionName
        val vc = android.defaultConfig.versionCode
        val cap = variant.name.replaceFirstChar { it.uppercase() }
        val copyNamedApk = tasks.register<Copy>("copyNamedApk$cap") {
            from(variant.artifacts.get(SingleArtifact.APK)) {
                include("*.apk")
                rename { "quantumcast-v${vn.get()}-vc$vc-${variant.name}.apk" }
            }
            into(layout.buildDirectory.dir("outputs/apk-named/${variant.name}"))
        }
        afterEvaluate { tasks.named("assemble$cap").configure { finalizedBy(copyNamedApk) } }
    }
}

// Room schema history for the playlists database, checked in so a later version gets a tested migration.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    // The _nio flavour, as in CapulloTube: see compileOptions.isCoreLibraryDesugaringEnabled.
    coreLibraryDesugaring(pins.desugar.jdk.libs.nio)

    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.foundation)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    // Navigation3 (replaces the previously-unused navigation-compose 2.7.7)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)

    // Media session (lock screen controls, notification) - replaces Media3 MediaSessionService
    implementation(pins.androidx.media)

    // Media3/ExoPlayer - decodes radio streams; a TeeAudioProcessor in a custom
    // DefaultAudioSink chain writes 44100:16:2 PCM into the Snapcast FIFO
    // (replaces libvlc-all + its sout transcode hack; see VLC_ALTERNATIVES.md)
    // Media3/ExoPlayer - QC's PlaybackService still owns the ExoPlayer→FIFO glue (Strategy 1), so
    // media3 stays a DIRECT compile dep. The native .so decoders it needs are pulled transitively:
    // lib-snapcast-android (12 snapcast .so) and lib-media3-ffmpeg-android (libffmpegJNI.so, loaded
    // reflectively by FifoRenderersFactory) both come via capullo-audio's runtime deps - QC no longer
    // declares them directly (a later cleanup). The FFmpeg LGPL NOTICE / BUILD_FFMPEG.md stay in the
    // repo since QC's APK still redistributes libffmpegJNI.so.
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    // The player's HTTP goes through OkHttp for one reason: an OkHttp call can be cancelled from
    // another thread, so a stop ends an open connection at once (player/OpenCalls.kt). The platform
    // stack behind DefaultHttpDataSource cannot. Same version as the rest of Media3; the shared
    // catalog has no entry for this module. OkHttp itself comes with it (4.12.0, the version the
    // radio-browser source already brings into the APK).
    implementation("androidx.media3:media3-datasource-okhttp:${libs.versions.media3.get()}")

    // capullo-source-radiobrowser - the radio source: Radio Browser API, favorites Room DB,
    // Station/Country/TrackLookup models, PlaylistResolver, Shazam identification. The library recompose replaced QC's
    // local data/{api,model,db,repository} + shazam/* + PlaylistResolver copies with this library (single
    // source of truth). Its Retrofit/Gson/OkHttp/Room/NewPipe deps are internal to the lib (implementation
    // scope) and present at runtime transitively; QC's own now-redundant direct declarations of those are
    // left in place for this isolated commit and pruned in a later cleanup.
    implementation(pins.capullo.source.radiobrowser)

    // capullo-audio - the delivery engine's public transport classes: SnapserverProcess,
    // SnapclientProcess, SnapcastControlClient + JSON-RPC types, SnapcontrolPlugin (StateFlow<NowPlaying>
    // + PlaybackController), Nsd/Discovery, and the ExoPlayer→FIFO sink. The library recompose replaced QC's local
    // snapcast/* + player/FifoAudioSink copies with this library. QC keeps its own PlaybackService
    // orchestration and drives the plugin via an in-service NowPlaying adapter (Strategy 1 - the
    // CapulloAudioEngine facade is intentionally not used). Also the sole (transitive) provider of the
    // snapcast + ffmpeg native .so and of ktor (its SnapcastControlClient websocket) - QC references
    // none of those at compile time anymore, so their former direct declarations were dropped here.
    implementation(pins.capullo.audio)
    implementation(pins.capullo.audio.ui) // shared control sheet + QR dialog
    // Public-link tunnel: TunnelManager + the cloudflared .so per ABI, carried by the AAR. Opt-in,
    // hence a separate coordinate: it costs ~8 MB per ABI and an app is free not to have a tunnel.
    implementation(pins.capullo.tunnel)

    // Serialization runtime - Navigation3 `@Serializable data object … : NavKey` route keys.
    implementation(libs.kotlinx.serialization.json)

    // Hilt (DI) - @HiltAndroidApp / @HiltViewModel; drives KSP.
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)

    // Room - the playlists database: every song identified per station, kept until the user removes it.
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // Images
    implementation(pins.coil.compose)

    // Settings persistence
    implementation(libs.androidx.datastore.preferences)

    // Drag-to-reorder for LazyColumn
    implementation(pins.reorderable)

    // QR code generation (share listening address in Qcast tab)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    // UiAutomator for the device-level smoke test (MainSmokeTest / EmulatorSmoke CI): polls the
    // window hierarchy directly, unlike a Compose rule whose idle sync never settles under home's
    // infinite scanning-radar animation.
    androidTestImplementation(pins.androidx.test.uiautomator)
}
