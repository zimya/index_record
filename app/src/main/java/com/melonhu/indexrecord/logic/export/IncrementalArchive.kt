package com.melonhu.indexrecord.logic.export

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 上次导出走到哪一行。当前记录使用 changeMark，快照和原文按各自的主键递增。
 */
internal data class BackupCursor(
    val version: Int = CURRENT_VERSION,
    val lastExportAt: Long = 0,
    val recordMark: Long = 0,
    val snapshotMark: Long = 0,
    val rawMark: Long = 0,
    val changeMark: Long = 0,
    val archiveId: String = java.util.UUID.randomUUID().toString()
) {
    companion object {
        const val CURRENT_VERSION = 2
    }
}

/** 游标落盘。损坏或缺失都当作「首次导出」，不阻断备份。 */
internal class BackupCursorStore(private val file: File) {
    companion object {
        fun forChain(directory: File, automatic: Boolean): BackupCursorStore {
            val name = if (automatic) "automatic-cursor.json" else "manual-cursor.json"
            return BackupCursorStore(File(directory, name))
        }
    }

    // A manual backup may be on a document provider we cannot list. The automatic
    // chain is local, so require its predecessor before extending that chain.
    fun automaticBase(directory: File): BackupCursor? = load()?.takeIf { last ->
        directory.listFiles()?.any {
            it.name.endsWith("_${last.archiveId}.zip") && it.isFile && it.length() > 0L
        } == true
    }

    fun load(): BackupCursor? = runCatching {
        val json = JsonParser.parseString(file.readText()).asJsonObject
        fun number(name: String): Long {
            val field = json.getAsJsonPrimitive(name)
            require(field.isNumber)
            return field.asString.toLong().also { require(it >= 0) }
        }
        require(number("version") == BackupCursor.CURRENT_VERSION.toLong())
        BackupCursor(
            lastExportAt = number("lastExportAt"), recordMark = number("recordMark"),
            snapshotMark = number("snapshotMark"), rawMark = number("rawMark"),
            changeMark = number("changeMark"), archiveId = java.util.UUID.fromString(json.get("archiveId").asString).toString()
        )
    }.getOrNull()

    fun save(cursor: BackupCursor) {
        val payload = JsonObject().apply {
            addProperty("version", BackupCursor.CURRENT_VERSION)
            addProperty("lastExportAt", cursor.lastExportAt)
            addProperty("recordMark", cursor.recordMark)
            addProperty("snapshotMark", cursor.snapshotMark)
            addProperty("rawMark", cursor.rawMark)
            addProperty("changeMark", cursor.changeMark)
            addProperty("archiveId", cursor.archiveId)
        }
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.writeText(payload.toString(), Charsets.UTF_8)
        try {
            java.nio.file.Files.move(temporary.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    fun clear() {
        java.nio.file.Files.deleteIfExists(file.toPath())
    }

}

internal data class ArchiveExportResult(
    val recordsWritten: Int,
    val snapshotsWritten: Int,
    val rawDataWritten: Int,
    val recordsSkipped: Int,
    val snapshotsSkipped: Int,
    val incremental: Boolean,
    val cursor: BackupCursor
)

/**
 * 写一个位置无关的备份归档（zip + manifest.json + 三份 jsonl）。
 *
 * 归档格式与 DatabaseBackup 的 v1 完全一致：只在 manifest 里追加几个旧版本会忽略的键，
 * 因此增量包仍能被旧版本导入，也不需要数据库迁移。manifest 最后写入——zip 条目顺序不影响读取。
 *
 * 当前记录以本库修改序号跟踪补丁和关系回写。快照及原文使用各自主键水位。
 */
internal class IncrementalArchiveWriter(private val source: ExportSource) {
    fun write(
        outputStream: OutputStream,
        base: BackupCursor?,
        includeRawData: Boolean,
        appVersionName: String,
        appVersionCode: Int,
        now: Long = System.currentTimeMillis(),
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): ArchiveExportResult {
        val incremental = base != null
        val captureFloor = base?.lastExportAt?.let { it - CAPTURE_MARGIN_MS } ?: Long.MIN_VALUE
        val recordMark = base?.recordMark ?: 0L
        val snapshotMark = base?.snapshotMark ?: 0L
        val rawMark = base?.rawMark ?: 0L

        var recordsWritten = 0
        var snapshotsWritten = 0
        var rawDataWritten = 0
        var recordsSkipped = 0
        var snapshotsSkipped = 0
        val archiveId = java.util.UUID.randomUUID().toString()
        var changeMark = base?.changeMark ?: 0L
        var maxRecordId = recordMark
        var maxSnapshotId = snapshotMark
        var maxRawId = rawMark
        var processed = 0

        ZipOutputStream(BufferedOutputStream(outputStream, 64 * 1024)).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)
            val writer = BufferedWriter(OutputStreamWriter(zip, Charsets.UTF_8))

            source.readTx {
                val expectedTotal = (
                    source.countRecords() +
                        source.countSnapshots() +
                        (if (includeRawData) source.countRawData() else 0L)
                    ).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                onProgress(0, expectedTotal)

                zip.putNextEntry(ZipEntry(ENTRY_RECORDS))
                source.forEachChangedRecord(base) { record ->
                    changeMark = maxOf(changeMark, record.changeId)
                    if (record.id > maxRecordId) maxRecordId = record.id
                    val included = !incremental || record.captureTime > captureFloor || record.id > recordMark ||
                        record.changeId > (base?.changeMark ?: 0L) || record.modifiedAt > captureFloor
                    if (included) {
                        writer.write(BackupArchiveFormat.encodeRecord(record))
                        writer.write("\n")
                        recordsWritten++
                    } else {
                        recordsSkipped++
                    }
                    processed++
                    onProgress(processed, maxOf(expectedTotal, processed))
                }
                writer.flush()
                zip.closeEntry()

                zip.putNextEntry(ZipEntry(ENTRY_SNAPSHOTS))
                source.forEachNewSnapshot(snapshotMark) { snapshot ->
                    if (snapshot.id > maxSnapshotId) maxSnapshotId = snapshot.id
                    val included = !incremental || snapshot.captureTime > captureFloor || snapshot.id > snapshotMark
                    if (included) {
                        writer.write(BackupArchiveFormat.encodeSnapshot(snapshot))
                        writer.write("\n")
                        snapshotsWritten++
                    } else {
                        snapshotsSkipped++
                    }
                    processed++
                    onProgress(processed, maxOf(expectedTotal, processed))
                }
                writer.flush()
                zip.closeEntry()

                if (includeRawData) {
                    zip.putNextEntry(ZipEntry(ENTRY_RAW_DATA))
                    source.forEachNewRaw(rawMark) { raw ->
                        if (raw.id > maxRawId) maxRawId = raw.id
                        val included = !incremental || raw.timestamp > captureFloor || raw.id > rawMark
                        if (included) {
                            writer.write(BackupArchiveFormat.encodeRawData(raw))
                            writer.write("\n")
                            rawDataWritten++
                        }
                        processed++
                        onProgress(processed, maxOf(expectedTotal, processed))
                    }
                    writer.flush()
                    zip.closeEntry()
                }
                recordsSkipped = (source.countRecords() - recordsWritten).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                snapshotsSkipped = (source.countSnapshots() - snapshotsWritten).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                onProgress(expectedTotal, expectedTotal)
            }

            zip.putNextEntry(ZipEntry(ENTRY_MANIFEST))
            writer.write(
                BackupArchiveFormat.encodeManifest(
                    exportedAt = now,
                    appVersionName = appVersionName,
                    appVersionCode = appVersionCode,
                    recordsCount = recordsWritten.toLong(),
                    snapshotsCount = snapshotsWritten.toLong(),
                    rawDataCount = rawDataWritten.toLong(),
                    incremental = incremental,
                    base = base,
                    archiveId = archiveId
                )
            )
            writer.flush()
            zip.closeEntry()
        }

        return ArchiveExportResult(
            recordsWritten = recordsWritten,
            snapshotsWritten = snapshotsWritten,
            rawDataWritten = rawDataWritten,
            recordsSkipped = recordsSkipped,
            snapshotsSkipped = snapshotsSkipped,
            incremental = incremental,
            cursor = BackupCursor(
                lastExportAt = now,
                recordMark = maxRecordId,
                snapshotMark = maxSnapshotId,
                rawMark = maxRawId,
                changeMark = changeMark,
                archiveId = archiveId
            )
        )
    }

    companion object {
        const val ARCHIVE_FORMAT = BackupArchiveFormat.ARCHIVE_FORMAT
        const val ARCHIVE_VERSION = BackupArchiveFormat.ARCHIVE_VERSION
        const val ENTRY_MANIFEST = BackupArchiveFormat.ENTRY_MANIFEST
        const val ENTRY_RECORDS = BackupArchiveFormat.ENTRY_RECORDS
        const val ENTRY_SNAPSHOTS = BackupArchiveFormat.ENTRY_SNAPSHOTS
        const val ENTRY_RAW_DATA = BackupArchiveFormat.ENTRY_RAW_DATA

        /** 扫描与写入之间可能落进新记录，留出 2s 余量避免漏读。 */
        private const val CAPTURE_MARGIN_MS = 2_000L
    }
}
