package com.melonhu.indexrecord.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.repository.HOME_PAGE_SIZE
import com.melonhu.indexrecord.data.repository.HomeRecordRepository
import com.melonhu.indexrecord.logic.DataProcessor
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import com.melonhu.indexrecord.presentation.HomeQueryFilter
import com.melonhu.indexrecord.presentation.HomeRecordSummary
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.sync.HomeSyncCoordinator
import com.melonhu.indexrecord.ui.home.HomeSummaryListItem
import com.melonhu.indexrecord.ui.home.groupSummariesForHome

internal data class HomeFeedState(
    val items: List<HomeRecordSummary> = emptyList(),
    val listItems: List<HomeSummaryListItem> = emptyList(),
    val headIds: List<Long> = emptyList(),
    val nextRawOffset: Long = 0L,
    val hasMore: Boolean = false,
    val isInitialLoaded: Boolean = false,
    val isLoadingMore: Boolean = false
)

class HomeViewModel(application: Application) : AndroidViewModel(application) {

    data class HomeFilter(
        val startMillis: Long? = null,
        val endMillis: Long? = null,
        val platforms: Set<String> = emptySet(),
        val types: Set<String> = emptySet()
    ) {
        internal fun queryFilter() = HomeQueryFilter(startMillis, endMillis, platforms, types)
        val isActive: Boolean
            get() = queryFilter().isActive
    }

    private val repository = HomeRecordRepository()
    private val recordBox = ObjectBox.store.boxFor(UniversalRecord::class.java)
    private val syncCoordinator = HomeSyncCoordinator(
        application = application,
        scope = viewModelScope,
        drainPending = { retryRetained -> DataProcessor.processPendingData(retryRetained) }
    )

    private val _filter = MutableStateFlow(HomeFilter())
    val filter: StateFlow<HomeFilter> = _filter.asStateFlow()

    private val _feedState = MutableStateFlow(HomeFeedState())
    internal val feedState: StateFlow<HomeFeedState> = _feedState.asStateFlow()

    private var feedGeneration: Long = 0L
    private var loadJob: Job? = null

    init {
        DataProcessor.requestProcessing(retryRetained = true)
        syncCoordinator.start()
        val policyFlow = DynamicPlatformRegistry.snapshot
            .map(RecordContentPolicy::secondaryPlatformsByType)
            .distinctUntilChanged()

        viewModelScope.launch {
            combine(_filter, policyFlow) { filterState, _ -> filterState }
                .collectLatest { filterState ->
                    loadWindow(filterState.queryFilter(), targetSize = HOME_PAGE_SIZE, reset = true)
                }
        }
        viewModelScope.launch {
            repository.observeRecordChanges().collectLatest {
                delay(DB_CHANGE_COALESCE_MS)
                val targetSize = maxOf(HOME_PAGE_SIZE, _feedState.value.items.size)
                loadWindow(_filter.value.queryFilter(), targetSize = targetSize, reset = false)
            }
        }
    }

    private fun loadWindow(queryFilter: HomeQueryFilter, targetSize: Int, reset: Boolean) {
        val gen = ++feedGeneration
        loadJob?.cancel()
        if (reset) {
            _feedState.update { it.copy(isLoadingMore = false) }
        }
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            val page = repository.loadPage(queryFilter, startRawOffset = 0L, pageSize = targetSize)
            val grouped = groupSummariesForHome(page.items)
            val headIds = page.items.take(HOME_PAGE_SIZE).map(HomeRecordSummary::id)
            if (gen != feedGeneration) return@launch
            _feedState.value = HomeFeedState(
                items = page.items,
                listItems = grouped,
                headIds = headIds,
                nextRawOffset = page.nextRawOffset,
                hasMore = page.hasMore,
                isInitialLoaded = true,
                isLoadingMore = false
            )
        }
    }

    fun loadMore() {
        val current = _feedState.value
        if (!current.isInitialLoaded || !current.hasMore || current.isLoadingMore) return
        val gen = feedGeneration
        val queryFilter = _filter.value.queryFilter()
        val startOffset = current.nextRawOffset
        _feedState.update { state ->
            if (!state.hasMore || state.isLoadingMore) state else state.copy(isLoadingMore = true)
        }
        viewModelScope.launch(Dispatchers.IO) {
            val page = repository.loadPage(queryFilter, startRawOffset = startOffset, pageSize = HOME_PAGE_SIZE)
            if (gen != feedGeneration) return@launch
            val mergedItems = current.items + page.items
            val grouped = groupSummariesForHome(mergedItems)
            if (gen != feedGeneration) return@launch
            _feedState.value = HomeFeedState(
                items = mergedItems,
                listItems = grouped,
                headIds = current.headIds.ifEmpty { mergedItems.take(HOME_PAGE_SIZE).map(HomeRecordSummary::id) },
                nextRawOffset = page.nextRawOffset,
                hasMore = page.hasMore && page.nextRawOffset > startOffset,
                isInitialLoaded = true,
                isLoadingMore = false
            )
        }
    }

    suspend fun loadRecord(id: Long): UniversalRecord? = withContext(Dispatchers.IO) {
        repository.getRecordById(id)
    }

    fun dismissPendingRawData() {
        viewModelScope.launch(Dispatchers.IO) {
            DataProcessor.dismissPendingRawData()
        }
    }

    fun updateTimeRange(startMillis: Long?, endMillis: Long?) {
        _filter.value = _filter.value.copy(startMillis = startMillis, endMillis = endMillis)
    }

    fun updatePlatforms(platforms: Set<String>) {
        val validTypes = if (platforms.isEmpty()) emptySet() else {
            _filter.value.types.filter { RecordContentPolicy.platformFromFilterTypeKey(it) in platforms }.toSet()
        }
        _filter.value = _filter.value.copy(platforms = platforms, types = validTypes)
    }

    fun updateTypes(types: Set<String>) {
        _filter.value = _filter.value.copy(types = types)
    }

    fun clearFilters() {
        _filter.value = HomeFilter()
    }

    val isRefreshing = syncCoordinator.isRefreshing
    val availablePlatformsFlow = repository.availablePlatforms
    val availableTypesFlow = repository.availableTypes
    val rawPendingCountFlow = repository.rawPendingCount
    val syncProgress = DataProcessor.syncProgress

    suspend fun refreshData(): Int = withContext(Dispatchers.IO) {
        val beforeCount = recordBox.count()
        if (!syncCoordinator.refresh()) return@withContext 0
        (recordBox.count() - beforeCount).coerceAtLeast(0).toInt()
    }

    companion object {
        private const val DB_CHANGE_COALESCE_MS = 100L
    }
}
