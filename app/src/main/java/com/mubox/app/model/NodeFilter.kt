package com.mubox.app.model

import com.google.gson.annotations.SerializedName

enum class FilterMode {
    @SerializedName("NONE") NONE,
    @SerializedName("INCLUDE") INCLUDE,
    @SerializedName("EXCLUDE") EXCLUDE
}

data class NodeFilter(
    @SerializedName("filterMode") val filterMode: FilterMode = FilterMode.NONE,
    @SerializedName("includeKeywords") val includeKeywords: List<String> = emptyList(),
    @SerializedName("excludeKeywords") val excludeKeywords: List<String> = emptyList(),
    @Deprecated("Use includeKeywords/excludeKeywords instead")
    @SerializedName("keywords") val keywords: List<String> = emptyList()
) {

    val effectiveIncludeKeywords: List<String>
        get() = includeKeywords.ifEmpty {
            if (filterMode == FilterMode.INCLUDE) keywords else emptyList()
        }

    val effectiveExcludeKeywords: List<String>
        get() = excludeKeywords.ifEmpty {
            if (filterMode == FilterMode.EXCLUDE) keywords else emptyList()
        }

    /** Gson null recovery, same contract as AppSettings.normalized(). */
    fun normalized(): NodeFilter {
        val filterModeOrNull: FilterMode? = filterMode
        val includeKeywordsOrNull: List<String>? = includeKeywords
        val excludeKeywordsOrNull: List<String>? = excludeKeywords
        @Suppress("DEPRECATION")
        val keywordsOrNull: List<String>? = keywords
        return copy(
            filterMode = filterModeOrNull ?: FilterMode.NONE,
            includeKeywords = includeKeywordsOrNull.orEmpty(),
            excludeKeywords = excludeKeywordsOrNull.orEmpty(),
            keywords = keywordsOrNull.orEmpty()
        )
    }
}
