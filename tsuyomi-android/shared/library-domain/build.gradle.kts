// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0

plugins {
    id("tsuyomi.kotlin.jvm")
}

dependencies {
    implementation(project(":shared:model"))
    implementation(project(":shared:locator"))
    implementation(project(":shared:source-contract"))
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}
