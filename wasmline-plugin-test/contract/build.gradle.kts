@file:Suppress("OPT_IN_USAGE")

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

kotlin {
    jvm()
    wasmWasi {
        nodejs()
        binaries.library()
    }

    sourceSets {
        commonMain.dependencies {
            api(libs.wasmline)
        }
    }
}
