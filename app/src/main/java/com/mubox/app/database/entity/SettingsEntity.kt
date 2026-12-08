package com.mubox.app.database.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "settings")
data class SettingsEntity(
    @PrimaryKey
    val id: Int = 1,

    val version: Int = CURRENT_VERSION,

    val data: String,

    val updatedAt: Long = System.currentTimeMillis()
) {
    companion object {
        // L2: remote DNS fallback settings (remoteDnsFallbackEnabled /
        // remoteDnsFallbackUrl / dnsQueryTimeoutSec).
        // v16: default rule set bootstrap marker
        // (defaultRuleSetsBootstrappedTags).
        // v17: DNS query timeout default 5s -> 10s (dnsQueryTimeoutSec).
        const val CURRENT_VERSION = 17
    }
}

