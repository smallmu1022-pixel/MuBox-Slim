package com.mubox.app.core

import io.nekohasekai.libbox.ConnectionOwner

object LibboxCompat {
    fun connectionOwner(uid: Int, packageNames: Collection<String>): ConnectionOwner {
        val normalized = packageNames.map(String::trim).filter(String::isNotEmpty).distinct()
        return ConnectionOwner(
            userId = uid,
            userName = normalized.firstOrNull().orEmpty(),
            processPath = "",
            processPaths = emptyList(),
            androidPackageNames = normalized
        )
    }

    fun unknownConnectionOwner(): ConnectionOwner = connectionOwner(-1, emptyList())
}
