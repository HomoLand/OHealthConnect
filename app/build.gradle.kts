import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
}

fun gitOutput(vararg args: String): String = runCatching {
    val execResult = providers.exec {
        workingDir = rootDir
        commandLine("git", *args)
        isIgnoreExitValue = true
    }
    if (execResult.result.get().exitValue == 0) {
        execResult.standardOutput.asText.get().trim()
    } else {
        ""
    }
}.getOrDefault("")

val explicitVersionCode = providers.gradleProperty("versionCode").orNull?.toIntOrNull()
val explicitVersionName = providers.gradleProperty("versionName").orNull?.takeIf { it.isNotBlank() }
val gitShortSha: String by lazy { gitOutput("rev-parse", "--short", "HEAD") }

val devVersionPair: Pair<Int, String> by lazy {
    val headCount = gitOutput("rev-list", "--count", "HEAD").toIntOrNull() ?: 1
    val latestTag = gitOutput("tag", "--merged", "HEAD", "--sort=-v:refname")
        .lineSequence()
        .firstOrNull()
        ?.trim()
        .orEmpty()
    val parts = latestTag.removePrefix("v").substringBefore('-').split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size == 3) {
        val tagCount = gitOutput("rev-list", "--count", "refs/tags/$latestTag").toIntOrNull() ?: 0
        val devCode = if (headCount > tagCount) headCount * 10 - 1 else tagCount * 10 + 1
        devCode.coerceAtLeast(1) to "${parts[0]}.${parts[1]}.${parts[2] + 1}-dev"
    } else {
        (headCount * 10 - 1).coerceAtLeast(1) to "1.0.1-dev"
    }
}

android {
    namespace = "io.github.homoland.ohealthconnect"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.homoland.ohealthconnect"
        minSdk = 33
        targetSdk = 36
        versionCode = explicitVersionCode ?: devVersionPair.first
        versionName = explicitVersionName ?: devVersionPair.second
        buildConfigField("String", "GIT_SHA", "\"$gitShortSha\"")
    }

    testOptions.unitTests.isReturnDefaultValues = true

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/AL2.0",
            "META-INF/LGPL2.1"
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")

    implementation("com.github.topjohnwu.libsu:core:6.0.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
}
