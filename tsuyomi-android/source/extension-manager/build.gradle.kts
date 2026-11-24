// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0

plugins {
    id("tsuyomi.android.library")
}

android {
    namespace = "org.tsuyomi.source.extensionmanager"
    providers.environmentVariable("EXTENSION_PAIR_ASSETS").orNull?.let { fixture ->
        sourceSets.getByName("androidTest").assets.directories += fixture
        defaultConfig.testInstrumentationRunnerArguments["releasePairSha256"] =
            providers.environmentVariable("EXTENSION_PAIR_RECEIPT_SHA256").get()
        testOptions.resultsDir = providers.environmentVariable("EXTENSION_PAIR_RESULTS").get()
    }
    sourceSets.getByName("androidTest").assets.directories += "../../../tsuyomi-protocol/fixtures/host-api"
}

dependencies {
    implementation(project(":core:database"))
    implementation(project(":core:files"))
    implementation(project(":core:network"))
    implementation(project(":core:security"))
    api(project(":shared:source-contract"))
    implementation(project(":shared:model"))
    implementation(project(":shared:locator"))
    implementation(project(":source:quickjs-runtime"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.bouncycastle.provider)
    implementation(libs.json.canonicalization)
    implementation(libs.commons.compress)
    testImplementation(libs.junit)
}
