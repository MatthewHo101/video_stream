package com.matthewho101.vaultstream

data class VaultStatus(
    val locked: Boolean,
    val unlocked: Boolean,
    val idleTimeoutMinutes: Int,
    val activeStreams: Int,
    val readOnly: Boolean,
    val cipherConfigured: Boolean,
)

data class VaultItem(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val category: String,
    val size: Long,
    val mtime: Long,
    val mimeType: String,
    val hasSubtitle: Boolean,
    val hasThumbnail: Boolean = false,
)

data class DirectoryListing(
    val path: String,
    val parent: String,
    val items: List<VaultItem>,
)

data class StreamTokenResult(
    val token: String,
    val url: String,
)
