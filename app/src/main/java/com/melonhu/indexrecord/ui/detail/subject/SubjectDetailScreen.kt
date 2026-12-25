package com.melonhu.indexrecord.ui.detail.subject

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.toEntity
import com.melonhu.indexrecord.plugin.DynamicPlatformRegistry
import com.melonhu.indexrecord.presentation.resolveRecordSourceLink
import com.melonhu.indexrecord.ui.components.DetailTopAppBar
import com.melonhu.indexrecord.ui.components.ImageViewerDialog
import com.melonhu.indexrecord.ui.components.SourceLinkAction
import com.melonhu.indexrecord.ui.detail.DetailLoadContent
import com.melonhu.indexrecord.ui.detail.history.RecordHistoryAction
import com.melonhu.indexrecord.ui.theme.isAppInDarkTheme

/**
 * Platform-agnostic SUBJECT_COLLECTION archetype screen
 * (e.g., books, movies, TV, games, music, courses, products).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubjectDetailScreen(
    record: UniversalRecord,
    onBack: () -> Unit,
    onOpenRecord: (UniversalRecord) -> Unit,
    listState: LazyListState = rememberLazyListState()
) {
    val viewModel = rememberSubjectDetailViewModel(record)
    val data by viewModel.state.collectAsState()
    val isRetrying by viewModel.isRetrying.collectAsState()
    val subject = data.subject
    val relatedRecords = data.snapshot.relatedRecords
    val subjectRecord = data.snapshot.record

    var viewerUrls by remember { mutableStateOf<List<String>>(emptyList()) }
    var viewerIndex by remember { mutableStateOf(0) }
    var isIntroExpanded by rememberSaveable { mutableStateOf(false) }
    var selectedType by rememberSaveable { mutableStateOf<String?>(null) }

    val filterTabs = remember(subjectRecord.platform, relatedRecords) {
        val countsByType = LinkedHashMap<String, Int>()
        for (item in relatedRecords) {
            countsByType[item.recordType] = (countsByType[item.recordType] ?: 0) + 1
        }
        val declared = DynamicPlatformRegistry.relatedFilterTabsFor(subjectRecord.platform)
        val ordered = LinkedHashMap<String, SubjectFilterTab>()
        for (tab in declared) {
            val count = countsByType[tab.recordType] ?: 0
            if (count > 0) {
                ordered[tab.recordType] = SubjectFilterTab(tab.recordType, tab.label, count)
            }
        }
        for ((type, count) in countsByType) {
            if (count > 0 && type !in ordered) {
                ordered[type] = SubjectFilterTab(
                    recordType = type,
                    label = PlatformCatalog.typeLabel(subjectRecord.platform, type),
                    count = count
                )
            }
        }
        ordered.values.toList()
    }

    val filteredList = remember(relatedRecords, selectedType) {
        val type = selectedType
        if (type == null) relatedRecords else relatedRecords.filter { it.recordType == type }
    }

    val isDark = isAppInDarkTheme()
    val animatedBgColor = rememberSubjectBackgroundColor(subject.coverUrl, subject.accentColor)
    val sourceLink = remember(subjectRecord) { resolveRecordSourceLink(subjectRecord) }
    val platformTitle = remember(subjectRecord.platform, subject.subtypeLabel) {
        "${PlatformCatalog.displayName(subjectRecord.platform)} · ${subject.subtypeLabel}"
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        containerColor = animatedBgColor,
        topBar = {
            DetailTopAppBar(
                title = platformTitle,
                onBack = onBack,
                containerColor = animatedBgColor,
                fontWeight = FontWeight.SemiBold,
                actions = {
                    RecordHistoryAction(record)
                    SourceLinkAction(sourceLink, subjectRecord.platform)
                }
            )
        }
    ) { innerPadding ->
        DetailLoadContent(data.loadState, isRetrying, viewModel::retry, Modifier.padding(innerPadding)) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .background(animatedBgColor)
                    .padding(horizontal = 16.dp),
                state = listState
            ) {
                item {
                    SubjectHeader(subject, onCoverClick = { url ->
                        viewerUrls = listOf(url)
                        viewerIndex = 0
                    })
                }
                item { SubjectRatingCard(subject, isDark) }
                if (subject.infoRows.isNotEmpty()) {
                    item { SubjectMetadataCard(subject, isDark) }
                }
                if (subject.intro.isNotBlank()) {
                    item {
                        SubjectIntroduction(
                            intro = subject.intro,
                            isExpanded = isIntroExpanded,
                            onToggle = { isIntroExpanded = !isIntroExpanded },
                            onImageClick = { urls, idx ->
                                viewerUrls = urls
                                viewerIndex = idx
                            }
                        )
                    }
                }
                item {
                    SubjectRelatedFilter(
                        totalCount = relatedRecords.size,
                        tabs = filterTabs,
                        selectedType = selectedType,
                        onSelectType = { selectedType = it }
                    )
                }
                if (filteredList.isEmpty()) {
                    item { SubjectRelatedEmptyState(platform = subjectRecord.platform) }
                } else {
                    items(filteredList, key = { it.id }) { item ->
                        SubjectRelatedRecordItem(record = item, onClick = { onOpenRecord(item.toEntity()) })
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }
                item { Spacer(modifier = Modifier.height(32.dp)) }
            }
        }
    }

    if (viewerUrls.isNotEmpty()) {
        ImageViewerDialog(
            urls = viewerUrls,
            initialIndex = viewerIndex,
            onDismiss = { viewerUrls = emptyList() }
        )
    }
}
