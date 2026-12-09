import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.homoland.ohealthscalebridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.homoland.ohealthscalebridge"
        minSdk = 33
        targetSdk = 36
        versionCode = providers.gradleProperty("versionCode").orElse("1").get().toInt()
        versionName = providers.gradleProperty("versionName").orElse("1.0.0").get()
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
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
