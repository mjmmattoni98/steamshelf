package dev.steamshelf.data.server

import kotlinx.serialization.Serializable

/** Public metadata for a scoped desktop-agent token. Never includes the secret. */
@Serializable
data class AgentTokenPublic(
    val id: String,
    val label: String,
    val createdAt: Long,
    val lastUsedAt: Long = 0,
)

@Serializable
data class AgentTokenList(val tokens: List<AgentTokenPublic> = emptyList())

@Serializable
data class AgentTokenCreateRequest(val label: String = "")

/** Returned once when a token is minted. [secret] is never stored in plaintext on the server. */
@Serializable
data class AgentTokenCreated(
    val token: AgentTokenPublic,
    val secret: String,
)
