# SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
# SPDX-License-Identifier: Apache-2.0

# Commons Compress optional codecs not used by the ZIP-only HXP reader.
-dontwarn com.github.luben.zstd.ZstdInputStream
-dontwarn org.tukaani.xz.MemoryLimitException
-dontwarn org.tukaani.xz.SingleXZInputStream
-dontwarn org.tukaani.xz.XZInputStream

# Existing WorkManager rows contain this binary name across app upgrades.
-keep,allowoptimization class org.tsuyomi.android.UpdateWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
