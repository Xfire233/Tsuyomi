// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0

plugins {
    id("tsuyomi.android.library")
}

android {
    namespace = "org.tsuyomi.core.security"
}


dependencies {
    implementation(libs.kotlinx.coroutines.android)
    implementation(project(":shared:source-contract"))
}