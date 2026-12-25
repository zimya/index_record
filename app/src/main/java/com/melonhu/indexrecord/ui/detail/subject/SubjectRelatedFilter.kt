package com.melonhu.indexrecord.ui.detail.subject

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal data class SubjectFilterTab(
    val recordType: String,
    val label: String,
    val count: Int
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubjectRelatedFilter(
    totalCount: Int,
    tabs: List<SubjectFilterTab>,
    selectedType: String?,
    onSelectType: (String?) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "关联内容 ($totalCount)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Spacer(modifier = Modifier.height(8.dp))

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = selectedType == null,
                onClick = { onSelectType(null) },
                label = { Text("全部 ($totalCount)") }
            )
            for (tab in tabs) {
                if (tab.count > 0) {
                    FilterChip(
                        selected = selectedType == tab.recordType,
                        onClick = { onSelectType(tab.recordType) },
                        label = { Text("${tab.label} (${tab.count})") }
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
    }
}
