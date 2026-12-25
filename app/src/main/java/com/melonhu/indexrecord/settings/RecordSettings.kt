package com.melonhu.indexrecord.settings

import android.content.Context
import android.content.SharedPreferences
import com.melonhu.indexrecord.logic.DistributionRange
import com.melonhu.indexrecord.logic.StatsChartMetric
import com.melonhu.indexrecord.logic.StatsWeekStart
import com.melonhu.indexrecord.search.TextIndexMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

object RecordSettings {
    private const val ROOT_MODE_ENABLED = "root_mode_enabled"
    private val _rootModeEnabled = MutableStateFlow(false)
    val rootModeEnabled = _rootModeEnabled.asStateFlow()
    private const val INCLUDE_REPLIES_AND_COMMENTS_IN_STATS = "include_replies_and_comments_in_stats"
    private val _includeRepliesAndCommentsInStats = MutableStateFlow(false)
    val includeRepliesAndCommentsInStats = _includeRepliesAndCommentsInStats.asStateFlow()
    private const val STATS_DISTRIBUTION_RANGE = "stats_distribution_range"
    private val _statsDistributionRange = MutableStateFlow(DistributionRange.LAST_30_DAYS)
    val statsDistributionRange = _statsDistributionRange.asStateFlow()
    private const val STATS_CHART_METRIC = "stats_chart_metric"
    private val _statsChartMetric = MutableStateFlow(StatsChartMetric.RECORD_COUNT)
    val statsChartMetric = _statsChartMetric.asStateFlow()
    private const val STATS_WEEK_START = "stats_week_start"
    private val _statsWeekStart = MutableStateFlow(StatsWeekStart.SUNDAY)
    val statsWeekStart = _statsWeekStart.asStateFlow()
    private const val COLLAPSE_MULTIPLE_ITEMS = "collapse_multiple_items"
    private val _collapseMultipleItems = MutableStateFlow(true)
    val collapseMultipleItems = _collapseMultipleItems.asStateFlow()
    private const val APP_LANGUAGE = "app_language"
    private val _appLanguage = MutableStateFlow(AppLanguage.SYSTEM)
    val appLanguage = _appLanguage.asStateFlow()
    private const val FAST_TEXT_INDEX = "fast_text_index"
    private val _textIndexMode = MutableStateFlow(TextIndexMode.QUALITY)
    internal val textIndexMode = _textIndexMode.asStateFlow()
    private const val SEMANTIC_AUTO_INDEX_MODE = "semantic_auto_index_mode"
    private val _semanticAutoIndexMode = MutableStateFlow(SemanticAutoIndexMode.OFF)
    val semanticAutoIndexMode = _semanticAutoIndexMode.asStateFlow()
    private const val IMAGE_AUTO_INDEX_MODE = "image_auto_index_mode"
    private val _imageAutoIndexMode = MutableStateFlow(ImageAutoIndexMode.OFF)
    val imageAutoIndexMode = _imageAutoIndexMode.asStateFlow()
    private const val SEMANTIC_BACKEND_MODE = "semantic_backend_mode"
    private val _semanticBackendMode = MutableStateFlow(SemanticBackendMode.AUTO)
    val semanticBackendMode = _semanticBackendMode.asStateFlow()
    private const val SEMANTIC_AUTO_RESOLVED_BACKEND = "semantic_auto_resolved_backend"
    private val _resolvedAutoBackend = MutableStateFlow<String?>(null)
    val resolvedAutoBackend = _resolvedAutoBackend.asStateFlow()
    private const val IMAGE_CACHE_LIMIT_BYTES = "image_cache_limit_bytes"
    private val _imageCacheLimitBytes = MutableStateFlow(SearchSettingsDefaults.DEFAULT_IMAGE_CACHE_LIMIT_BYTES)
    val imageCacheLimitBytes = _imageCacheLimitBytes.asStateFlow()
    private const val REMEMBER_SEARCH_FILTERS = "remember_search_filters"
    private val _rememberSearchFilters = MutableStateFlow(false)
    val rememberSearchFilters = _rememberSearchFilters.asStateFlow()
    private const val SEARCH_RESULT_LIMIT = "search_result_limit"
    private val _searchResultLimit = MutableStateFlow(SearchSettingsDefaults.DEFAULT_SEARCH_RESULT_LIMIT)
    val searchResultLimit = _searchResultLimit.asStateFlow()
    private const val SAVED_SEARCH_FILTER = "saved_search_filter"
    @Volatile
    private var inMemorySavedSearchFilter: SavedSearchFilter? = null
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        val appContext = context.applicationContext ?: context
        prefs = appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
        _collapseMultipleItems.value = prefs.getBoolean(COLLAPSE_MULTIPLE_ITEMS, true)
        _rootModeEnabled.value = prefs.getBoolean(ROOT_MODE_ENABLED, false)
        _includeRepliesAndCommentsInStats.value = prefs.getBoolean(INCLUDE_REPLIES_AND_COMMENTS_IN_STATS, false)
        _statsDistributionRange.value = DistributionRange.fromStoredValue(prefs.all[STATS_DISTRIBUTION_RANGE])
        _statsChartMetric.value = StatsChartMetric.fromStoredValue(prefs.all[STATS_CHART_METRIC])
        _statsWeekStart.value = StatsWeekStart.fromStoredValue(prefs.all[STATS_WEEK_START])
        _appLanguage.value = AppLanguage.fromCode(prefs.getString(APP_LANGUAGE, ""))
        _textIndexMode.value = if (prefs.getBoolean(FAST_TEXT_INDEX, false)) TextIndexMode.FAST else TextIndexMode.QUALITY
        _semanticAutoIndexMode.value = SemanticAutoIndexMode.fromStoredValue(prefs.all[SEMANTIC_AUTO_INDEX_MODE])
        _imageAutoIndexMode.value = ImageAutoIndexMode.fromStoredValue(prefs.all[IMAGE_AUTO_INDEX_MODE])
        _semanticBackendMode.value = SemanticBackendMode.fromStoredValue(prefs.all[SEMANTIC_BACKEND_MODE])
        _resolvedAutoBackend.value = SemanticBackendDisplay.normalizeResolvedBackend(
            prefs.all[SEMANTIC_AUTO_RESOLVED_BACKEND]
        )
        val storedCacheLimit = (prefs.all[IMAGE_CACHE_LIMIT_BYTES] as? Number)?.toLong()
            ?: SearchSettingsDefaults.DEFAULT_IMAGE_CACHE_LIMIT_BYTES
        _imageCacheLimitBytes.value = SearchSettingsDefaults.normalizeImageCacheLimitBytes(storedCacheLimit)
        _rememberSearchFilters.value = prefs.getBoolean(REMEMBER_SEARCH_FILTERS, false)
        val storedResultLimit = (prefs.all[SEARCH_RESULT_LIMIT] as? Number)?.toInt()
            ?: SearchSettingsDefaults.DEFAULT_SEARCH_RESULT_LIMIT
        _searchResultLimit.value = SearchSettingsDefaults.normalizeSearchResultLimit(storedResultLimit)
        inMemorySavedSearchFilter = decodeSavedSearchFilter(prefs.getString(SAVED_SEARCH_FILTER, null))
    }

    fun getLanguage(context: Context): AppLanguage {
        if (!::prefs.isInitialized) {
            init(context)
        }
        return _appLanguage.value
    }

    fun setAppLanguage(language: AppLanguage) {
        prefs.edit().putString(APP_LANGUAGE, language.code).apply()
        _appLanguage.value = language
    }

    fun setRootModeEnabled(enabled: Boolean) {
        if (::prefs.isInitialized) {
            prefs.edit().putBoolean(ROOT_MODE_ENABLED, enabled).apply()
        }
        _rootModeEnabled.value = enabled
    }

    fun setIncludeRepliesAndCommentsInStats(enabled: Boolean) {
        prefs.edit().putBoolean(INCLUDE_REPLIES_AND_COMMENTS_IN_STATS, enabled).apply()
        _includeRepliesAndCommentsInStats.value = enabled
    }

    fun setStatsDistributionRange(range: DistributionRange) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(STATS_DISTRIBUTION_RANGE, range.name).apply()
        }
        _statsDistributionRange.value = range
    }

    fun setStatsChartMetric(metric: StatsChartMetric) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(STATS_CHART_METRIC, metric.name).apply()
        }
        _statsChartMetric.value = metric
    }

    fun setStatsWeekStart(weekStart: StatsWeekStart) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(STATS_WEEK_START, weekStart.name).apply()
        }
        _statsWeekStart.value = weekStart
    }

    fun setCollapseMultipleItems(enabled: Boolean) {
        prefs.edit().putBoolean(COLLAPSE_MULTIPLE_ITEMS, enabled).apply()
        _collapseMultipleItems.value = enabled
    }

    fun setFastTextIndex(enabled: Boolean) {
        if (::prefs.isInitialized) prefs.edit().putBoolean(FAST_TEXT_INDEX, enabled).apply()
        _textIndexMode.value = if (enabled) TextIndexMode.FAST else TextIndexMode.QUALITY
    }

    fun setSemanticAutoIndexMode(mode: SemanticAutoIndexMode) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(SEMANTIC_AUTO_INDEX_MODE, mode.name).apply()
        }
        _semanticAutoIndexMode.value = mode
    }

    fun setImageAutoIndexMode(mode: ImageAutoIndexMode) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(IMAGE_AUTO_INDEX_MODE, mode.name).apply()
        }
        _imageAutoIndexMode.value = mode
    }

    fun setSemanticBackendMode(mode: SemanticBackendMode) {
        if (::prefs.isInitialized) {
            prefs.edit().putString(SEMANTIC_BACKEND_MODE, mode.name).apply()
        }
        _semanticBackendMode.value = mode
    }

    fun setResolvedAutoBackend(backend: String?) {
        val normalized = SemanticBackendDisplay.normalizeResolvedBackend(backend)
        if (::prefs.isInitialized) {
            val editor = prefs.edit()
            if (normalized != null) {
                editor.putString(SEMANTIC_AUTO_RESOLVED_BACKEND, normalized)
            } else {
                editor.remove(SEMANTIC_AUTO_RESOLVED_BACKEND)
            }
            editor.apply()
        }
        _resolvedAutoBackend.value = normalized
    }

    fun setImageCacheLimitBytes(limitBytes: Long) {
        val normalized = SearchSettingsDefaults.normalizeImageCacheLimitBytes(limitBytes)
        if (::prefs.isInitialized) {
            prefs.edit().putLong(IMAGE_CACHE_LIMIT_BYTES, normalized).apply()
        }
        _imageCacheLimitBytes.value = normalized
    }

    fun setRememberSearchFilters(enabled: Boolean) {
        if (::prefs.isInitialized) {
            val editor = prefs.edit().putBoolean(REMEMBER_SEARCH_FILTERS, enabled)
            if (!enabled) {
                editor.remove(SAVED_SEARCH_FILTER)
            }
            editor.apply()
        }
        if (!enabled) {
            inMemorySavedSearchFilter = null
        }
        _rememberSearchFilters.value = enabled
    }

    fun setSearchResultLimit(limit: Int) {
        val normalized = SearchSettingsDefaults.normalizeSearchResultLimit(limit)
        if (::prefs.isInitialized) {
            prefs.edit().putInt(SEARCH_RESULT_LIMIT, normalized).apply()
        }
        _searchResultLimit.value = normalized
    }

    internal fun getSavedSearchFilter(): SavedSearchFilter? =
        if (::prefs.isInitialized) {
            decodeSavedSearchFilter(prefs.getString(SAVED_SEARCH_FILTER, null))
        } else {
            inMemorySavedSearchFilter
        }

    internal fun saveSearchFilter(filter: SavedSearchFilter) {
        inMemorySavedSearchFilter = filter
        if (::prefs.isInitialized) {
            prefs.edit().putString(SAVED_SEARCH_FILTER, encodeSavedSearchFilter(filter)).apply()
        }
    }

    internal fun encodeSavedSearchFilter(filter: SavedSearchFilter): String {
        val obj = JSONObject()
        obj.put("platforms", JSONArray(filter.platforms.toList()))
        obj.put("types", JSONArray(filter.types.toList()))
        obj.put("sources", JSONArray(filter.sources.toList()))
        return obj.toString()
    }

    internal fun decodeSavedSearchFilter(raw: String?): SavedSearchFilter? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            fun readSet(key: String): Set<String> {
                val arr = obj.optJSONArray(key) ?: return emptySet()
                val set = LinkedHashSet<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty()) set.add(v)
                }
                return set
            }
            SavedSearchFilter(
                platforms = readSet("platforms"),
                types = readSet("types"),
                sources = readSet("sources")
            )
        }.getOrNull()
    }
}
