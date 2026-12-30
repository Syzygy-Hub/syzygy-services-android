buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21") }
}

// syzygy-services-android — a single-module Android library, published to JitPack
// as com.github.Syzygy-Hub:syzygy-services-android.

plugins {
    alias(libs.plugins.android.library)
    id("maven-publish")
}

// Single canonical version source — bump only this value on each release.
val syzygyVersion = "3.5.7"

group = "com.github.Syzygy-Hub"
version = syzygyVersion

android {
    namespace = "com.syzygy.services"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        minSdk = 29
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

kotlin {
    jvmToolchain(17)
    coreLibrariesVersion = "2.2.10"
    compilerOptions {
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
    }
}

dependencies {
    // api(): Foundation types, Flow/StateFlow and OkHttpClient appear in the public API.
    api(libs.syzygy.foundation)
    api(libs.kotlinx.coroutines.core)
    api(libs.okhttp)

    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
    // org.json is part of Android; local JVM tests need a real implementation.
    testImplementation(libs.org.json)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}

tasks.withType<Test> {
    useJUnitPlatform()
    // The version test reads these files, so a change to them must re-run tests.
    inputs.files("syzygy.yml", "build.gradle.kts")
}

publishing {
    publications {
        create<MavenPublication>("release") {
            groupId = "com.github.Syzygy-Hub"
            artifactId = "syzygy-services-android"
            version = syzygyVersion
            pom {
                developers {
                    developer {
                        id.set("aks5686")
                        name.set("Ayush Kumar Sethi")
                        url.set("https://github.com/aks5686")
                    }
                }
            }
            afterEvaluate { from(components["release"]) }
        }
    }
}

// ktlint: run ktlint-cli directly.
val ktlintCli: Configuration by configurations.creating

dependencies {
    ktlintCli(libs.ktlint.cli)
}

val ktlintCheck by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Runs ktlint against src/main/**/*.kt"
    classpath = ktlintCli
    mainClass.set("com.pinterest.ktlint.Main")
    args = listOf("src/main/**/*.kt")
    workingDir = project.projectDir
}

val ktlintFormat by tasks.registering(JavaExec::class) {
    group = "formatting"
    description = "Auto-fixes ktlint violations in src/main/**/*.kt"
    classpath = ktlintCli
    mainClass.set("com.pinterest.ktlint.Main")
    args = listOf("-F", "src/main/**/*.kt")
    workingDir = project.projectDir
}

tasks.named("check") {
    dependsOn(ktlintCheck)
}
