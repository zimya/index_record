package com.melonhu.indexrecord.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.melonhu.indexrecord.ObjectBox
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.repository.HomeRecordRepository
import com.melonhu.indexrecord.logic.DataProcessor
import com.melonhu.indexrecord.presentation.HomeQueryFilter
import com.melonhu.indexrecord.presentation.RecordContentPolicy
import com.melonhu.indexrecord.sync.HomeSyncCoordinator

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

    init {
        DataProcessor.requestProcessing(retryRetained = true)
        syncCoordinator.start()
    }

    fun dismissPendingRawData(throughId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            DataProcessor.dismissPendingRawData(throughId)
        }
    }

    private val _filter = MutableStateFlow(HomeFilter())
    private val pageLimit = MutableStateFlow(FIRST_PAGE_SIZE)

    private fun setFilter(next: HomeFilter) {
        if (next == _filter.value) return
        pageLimit.value = FIRST_PAGE_SIZE
        _filter.value = next
    }
    val filter: StateFlow<HomeFilter> = _filter.asStateFlow()

    fun updateTimeRange(startMillis: Long?, endMillis: Long?) {
        setFilter(_filter.value.copy(startMillis = startMillis, endMillis = endMillis))
    }

    fun updatePlatforms(platforms: Set<String>) {
        val validTypes = if (platforms.isEmpty()) emptySet() else {
            _filter.value.types.filter { RecordContentPolicy.platformFromFilterTypeKey(it) in platforms }.toSet()
        }
        setFilter(_filter.value.copy(platforms = platforms, types = validTypes))
    }

    fun updateTypes(types: Set<String>) {
        setFilter(_filter.value.copy(types = types))
    }

    fun clearFilters() {
        setFilter(HomeFilter())
    }

    val isRefreshing = syncCoordinator.isRefreshing
    val availablePlatformsFlow = repository.availablePlatforms
    val availableTypesFlow = repository.availableTypes
    internal val rawPending = repository.rawPending
    val syncProgress = DataProcessor.syncProgress


    private val _isInitialLoaded = MutableStateFlow(false)
    val isInitialLoaded: StateFlow<Boolean> = _isInitialLoaded.asStateFlow()

    internal data class HomePage(
        val items: List<com.melonhu.indexrecord.ui.home.HomeListItem> = emptyList(),
        val ids: List<Long> = emptyList(),
        val more: Boolean = false
    )
    private companion object { const val FIRST_PAGE_SIZE = 200 }

    fun loadMore(all: Boolean = false) {
        pageLimit.update { if (all || it > Int.MAX_VALUE / 2) Int.MAX_VALUE else it * 2 }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val homePage = combine(_filter, pageLimit) { current, limit -> current to limit }
        .flatMapLatest { (current, limit) ->
            repository.page(current.queryFilter(), limit)
        }.map { page ->
            HomePage(com.melonhu.indexrecord.ui.home.groupRecordsForHome(page.records), page.records.map { it.id }, page.more)
        }.flowOn(Dispatchers.Default)
        .onEach { _isInitialLoaded.value = true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), HomePage())

    suspend fun refreshData(): Int = withContext(Dispatchers.IO) {
        val beforeCount = recordBox.count()
        if (!syncCoordinator.refresh()) return@withContext 0
        (recordBox.count() - beforeCount).coerceAtLeast(0).toInt()
    }
}
