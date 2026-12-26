package dev.steamshelf.data.server

import kotlinx.serialization.Serializable

/** Exact build identity for rollback/support and `/api/v1/meta` (never includes secrets or paths). */
@Serializable
data class ServerBuildInfo(
    val version: String,
    val commit: String,
    val imageTag: String = "latest",
    val imageRef: String = "",
    val assetVersion: String = "",
) {
    val shortCommit: String get() = if (commit == "unknown") commit else commit.take(12)
}
