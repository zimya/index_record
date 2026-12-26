package com.melonhu.indexrecord.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.R
import com.melonhu.indexrecord.logic.DataProcessor
import com.melonhu.indexrecord.presentation.HomeRecordSummary
import com.melonhu.indexrecord.ui.components.RecordItem
import com.melonhu.indexrecord.ui.components.SyncPullRefreshContainer
import com.melonhu.indexrecord.viewmodel.HomeFeedState
import com.melonhu.indexrecord.viewmodel.HomeViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

private const val LOAD_MORE_THRESHOLD = 12

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PullToRefreshListScreen(
    feedState: HomeFeedState,
    filter: HomeViewModel.HomeFilter,
    onRefresh: suspend () -> Int,
    onOpenFilter: () -> Unit,
    onLoadMore: () -> Unit,
    listState: LazyListState,
    rawPendingCount: Long,
    syncProgress: DataProcessor.SyncProgress,
    onDismissPending: () -> Unit,
    onItemClick: (HomeRecordSummary) -> Unit
) {
    val listItems = feedState.listItems
    val scope = rememberCoroutineScope()
    val isAtTop by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        }
    }

    LaunchedEffect(listState, listItems.size, feedState.hasMore, feedState.isLoadingMore) {
        if (!feedState.hasMore || feedState.isLoadingMore || listItems.isEmpty()) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
            .distinctUntilChanged()
            .collect { lastVisible ->
                if (lastVisible >= listItems.lastIndex - LOAD_MORE_THRESHOLD) {
                    onLoadMore()
                }
            }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            HomeTopBar(
                filter = filter,
                onOpenFilter = onOpenFilter
            )
        }
    ) { padding ->
        SyncPullRefreshContainer(
            rawPendingCount = rawPendingCount,
            syncProgress = syncProgress,
            onRefresh = onRefresh,
            onDismissPending = onDismissPending,
            modifier = Modifier.padding(padding),
            suppressSyncUi = false,
            observedItemIds = feedState.headIds,
            observedItemsLoaded = feedState.isInitialLoaded,
            isAtTop = isAtTop,
            onScrollToTop = {
                scope.launch {
                    if (listState.firstVisibleItemIndex > 15) {
                        listState.scrollToItem(15)
                    }
                    listState.animateScrollToItem(0)
                }
            },
            overlayContent = {
                if (listItems.size >= 2) {
                    DateFastScroller(
                        items = listItems,
                        listState = listState,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight()
                            .padding(end = 0.dp, top = 10.dp, bottom = 10.dp)
                    )
                }
            }
        ) {
            if (listItems.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val emptyText = if (!feedState.isInitialLoaded) {
                        ""
                    } else {
                        stringResource(R.string.home_empty_prompt)
                    }
                    Text(
                        text = emptyText,
                        color = Color.Gray
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = listState
                ) {
                    items(listItems, key = { it.key }) { item ->
                        AnimatedVisibility(
                            visible = true,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            when (item) {
                                is RecordSummaryListItem -> {
                                    RecordItem(item.summary) {
                                        onItemClick(item.summary)
                                    }
                                }
                                is AnswerSummaryGroupListItem -> {
                                    RecordGroupCard(
                                        platform = item.platform,
                                        badgeText = item.badgeText,
                                        groupTitle = item.questionTitle,
                                        members = item.answers,
                                        searchQuery = "",
                                        showStatistics = true,
                                        onOpenRecord = onItemClick
                                    )
                                }
                                is InterestSummaryGroupListItem -> {
                                    RecordGroupCard(
                                        platform = item.platform,
                                        badgeText = item.badgeText,
                                        groupTitle = item.subjectTitle,
                                        members = item.interests,
                                        searchQuery = "",
                                        showStatistics = false,
                                        onOpenRecord = onItemClick
                                    )
                                }
                            }
                        }
                    }
                    if (feedState.isLoadingMore) {
                        item(key = "home_load_more_footer") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(22.dp),
                                    strokeWidth = 2.dp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
