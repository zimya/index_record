package com.melonhu.indexrecord.ui.home

import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.presentation.HomeRecordGroupKind
import com.melonhu.indexrecord.presentation.HomeRecordGroupPresentation
import com.melonhu.indexrecord.presentation.HomeRecordSummary
import com.melonhu.indexrecord.presentation.homeRecordGroupPresentation

internal sealed interface HomeListItem {
    val key: String
}

internal data class RecordListItem(val record: UniversalRecord) : HomeListItem {
    override val key: String = "record_${record.id}"
}

internal data class AnswerGroupListItem(
    val questionKey: String,
    val questionTitle: String,
    val answers: List<UniversalRecord>,
    val firstId: Long,
    val platform: String = answers.firstOrNull()?.platform.orEmpty(),
    val badgeText: String = ""
) : HomeListItem {
    override val key: String = "answer_group_${questionKey}_$firstId"
}

internal data class InterestGroupListItem(
    val subjectKey: String,
    val subjectTitle: String,
    val typeLabel: String,
    val interests: List<UniversalRecord>,
    val firstId: Long,
    val platform: String = interests.firstOrNull()?.platform.orEmpty(),
    val badgeText: String = ""
) : HomeListItem {
    override val key: String = "interest_group_${subjectKey}_$firstId"
}

internal sealed interface HomeSummaryListItem {
    val key: String
    val captureTime: Long
}

internal data class RecordSummaryListItem(val summary: HomeRecordSummary) : HomeSummaryListItem {
    override val key: String = "record_${summary.id}"
    override val captureTime: Long = summary.captureTime
}

internal data class AnswerSummaryGroupListItem(
    val questionKey: String,
    val questionTitle: String,
    val answers: List<HomeRecordSummary>,
    val firstId: Long,
    val platform: String,
    val badgeText: String
) : HomeSummaryListItem {
    override val key: String = "answer_group_${questionKey}_$firstId"
    override val captureTime: Long = answers.firstOrNull()?.captureTime ?: 0L
}

internal data class InterestSummaryGroupListItem(
    val subjectKey: String,
    val subjectTitle: String,
    val typeLabel: String,
    val interests: List<HomeRecordSummary>,
    val firstId: Long,
    val platform: String,
    val badgeText: String
) : HomeSummaryListItem {
    override val key: String = "interest_group_${subjectKey}_$firstId"
    override val captureTime: Long = interests.firstOrNull()?.captureTime ?: 0L
}

internal fun groupRecordsForHome(records: List<UniversalRecord>): List<HomeListItem> =
    groupConsecutive(
        items = records,
        groupOf = ::homeRecordGroupPresentation,
        single = ::RecordListItem,
        grouped = { group, members ->
            val firstId = members.first().id
            when (group.kind) {
                HomeRecordGroupKind.ANSWERS -> AnswerGroupListItem(
                    questionKey = group.target.contentId,
                    questionTitle = group.title,
                    answers = members,
                    firstId = firstId,
                    platform = group.platform,
                    badgeText = group.badgeText
                )
                HomeRecordGroupKind.INTERESTS -> InterestGroupListItem(
                    subjectKey = group.target.contentId,
                    subjectTitle = group.title,
                    typeLabel = group.typeLabel,
                    interests = members,
                    firstId = firstId,
                    platform = group.platform,
                    badgeText = group.badgeText
                )
            }
        }
    )

internal fun groupSummariesForHome(summaries: List<HomeRecordSummary>): List<HomeSummaryListItem> =
    groupConsecutive(
        items = summaries,
        groupOf = HomeRecordSummary::group,
        single = ::RecordSummaryListItem,
        grouped = { group, members ->
            val firstId = members.first().id
            when (group.kind) {
                HomeRecordGroupKind.ANSWERS -> AnswerSummaryGroupListItem(
                    questionKey = group.target.contentId,
                    questionTitle = group.title,
                    answers = members,
                    firstId = firstId,
                    platform = group.platform,
                    badgeText = group.badgeText
                )
                HomeRecordGroupKind.INTERESTS -> InterestSummaryGroupListItem(
                    subjectKey = group.target.contentId,
                    subjectTitle = group.title,
                    typeLabel = group.typeLabel,
                    interests = members,
                    firstId = firstId,
                    platform = group.platform,
                    badgeText = group.badgeText
                )
            }
        }
    )

private inline fun <T, R> groupConsecutive(
    items: List<T>,
    groupOf: (T) -> HomeRecordGroupPresentation?,
    single: (T) -> R,
    grouped: (HomeRecordGroupPresentation, List<T>) -> R
): List<R> {
    if (items.isEmpty()) return emptyList()
    val result = ArrayList<R>(items.size)
    val groups = items.map(groupOf)
    var i = 0
    while (i < items.size) {
        val group = groups[i]
        var end = i + 1
        if (group != null) {
            while (end < items.size && group.sameGroupAs(groups[end])) end++
        }
        if (group != null && end - i >= 2) {
            result.add(grouped(group, items.subList(i, end).toList()))
        } else {
            result.add(single(items[i]))
        }
        i = end
    }
    return result
}
