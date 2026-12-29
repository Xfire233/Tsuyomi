# SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
# SPDX-License-Identifier: Apache-2.0

# throwStable in tsuyomi_quickjs_jni.cpp calls FindClass and ThrowNew.
-keep class org.tsuyomi.source.quickjsruntime.QuickJsNativeException {
    <init>(java.lang.String);
}
