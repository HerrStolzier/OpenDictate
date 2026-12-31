plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val generatedAssetsDir = layout.buildDirectory.dir("generated/opendictateAssets")
val generatedJniLibsDir = layout.buildDirectory.dir("generated/tinyasrJniLibs")

val buildTinyAsrJni by tasks.registering(Exec::class) {
    val buildScript = rootProject.file("../scripts/build_tinyasr_native.sh")
    val rustSrcDir = rootProject.file("../third_party/tinyasr/src")
    val jniSrcDir = rootProject.file("../third_party/tinyasr-jni/src")
    val outDir = generatedJniLibsDir.map { it.asFile }
    inputs.file(buildScript)
    inputs.dir(rustSrcDir)
    inputs.dir(jniSrcDir)
    outputs.dir(outDir)
    doFirst {
        outDir.get().mkdirs()
    }
    commandLine(
        "bash",
        buildScript.absolutePath,
        "--if-available",
        "--android-out",
        outDir.get().absolutePath
    )
}

val compileOddictLexicon by tasks.registering(Exec::class) {
    val scriptFile = rootProject.file("../scripts/build_dach_lexicon_v3.py")
    val tsvGzFile = rootProject.file("../ios/Keyboard/dach-lexicon-v3.tsv.gz")
    val outFile = generatedAssetsDir.map { it.file("dach-v3.oddict") }
    inputs.file(scriptFile)
    inputs.file(tsvGzFile)
    outputs.file(outFile)
    doFirst {
        outFile.get().asFile.parentFile.mkdirs()
    }
    commandLine(
        "python3",
        scriptFile.absolutePath,
        "--tsv-gz",
        tsvGzFile.absolutePath,
        "--compile-oddict",
        outFile.get().asFile.absolutePath
    )
}

val copySharedAssets by tasks.registering(Copy::class) {
    dependsOn(compileOddictLexicon)
    from(rootProject.file("../ios/Keyboard/wortschatz-de.txt"))
    from(rootProject.file("../ios/Keyboard/wortschatz-de-pairs.txt"))
    from(rootProject.file("../ios/Keyboard/dach-alltag.txt"))
    from(rootProject.file("../ios/Keyboard/emoji.txt"))
    from(rootProject.file("../ios/Keyboard/emoji-cldr-de.tsv.gz"))
    from(rootProject.file("../fixtures/local-models/manifest.json")) {
        rename { "local-models-manifest.json" }
    }
    into(generatedAssetsDir)
}

android {
    namespace = "app.opendictate.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.opendictate.android"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-alpha.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(generatedAssetsDir)
            jniLibs.srcDir(generatedJniLibsDir)
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

tasks.named("preBuild") {
    dependsOn(copySharedAssets)
    dependsOn(buildTinyAsrJni)
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.autofill:autofill:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
