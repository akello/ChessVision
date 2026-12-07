package dev.chessvision.app.data

import androidx.room.*

@Entity(tableName = "journal_runs", foreignKeys = [ForeignKey(entity = GameRow::class,
    parentColumns = ["id"], childColumns = ["gameId"], onDelete = ForeignKey.CASCADE)], indices = [Index("gameId")])
data class JournalRunRow(@PrimaryKey val id: String, val gameId: String, val startedWallMs: Long,
    val startedElapsedMs: Long, val endedWallMs: Long?, val endReason: String?, val startFen: String,
    val startMoves: String, val policy: String, val byteCount: Long = 0, val frameCount: Long = 0, val limited: Boolean = false,
    @ColumnInfo(defaultValue = "-1") val revisionAtStart: Long = -1)

@Entity(tableName = "journal_frames", primaryKeys = ["runId", "sequence"], foreignKeys = [ForeignKey(
    entity = JournalRunRow::class, parentColumns = ["id"], childColumns = ["runId"], onDelete = ForeignKey.CASCADE)])
data class JournalFrameRow(val runId: String, val sequence: Long, val elapsedMs: Long, val wallMs: Long,
    val imageTimestampNs: Long, val kind: String, val anchorFen: String, val anchorMoves: String,
    val afterMoves: String?, val provisional: String?, val selectedInput: Int, val evidence: ByteArray?,
    val videoFile: String?, val videoOffsetMs: Long?, val droppedCount: Int)

@Entity(tableName = "protocol_issues", foreignKeys = [ForeignKey(entity = GameRow::class,
    parentColumns = ["id"], childColumns = ["gameId"], onDelete = ForeignKey.CASCADE)], indices = [Index("gameId"), Index("runId")])
data class ProtocolIssueRow(@PrimaryKey val id: String, val gameId: String, val runId: String,
    val startedAtMs: Long, val endedAtMs: Long?, val reason: String, val anchorMoves: String,
    val anchorFen: String, val state: String, val startSequence: Long? = null)

@Entity(tableName = "history_revisions", foreignKeys = [ForeignKey(entity = GameRow::class,
    parentColumns = ["id"], childColumns = ["gameId"], onDelete = ForeignKey.CASCADE)], indices = [Index("gameId")])
data class HistoryRevisionRow(@PrimaryKey val id: String, val gameId: String, val runId: String?,
    val createdAtMs: Long, val origin: String, val beforeMoves: String, val afterMoves: String,
    val beforeCandidate: String?, val afterCandidate: String?, val result: String)

/** Additional interpretation of an existing captured frame. Original payload is immutable. */
@Entity(tableName = "review_frames", primaryKeys = ["runId", "sequence"], foreignKeys = [ForeignKey(
    entity = JournalFrameRow::class, parentColumns = ["runId", "sequence"], childColumns = ["runId", "sequence"], onDelete = ForeignKey.CASCADE)], indices = [Index("batchId")])
data class ReviewFrameRow(val runId: String, val sequence: Long, val batchId: String, val historyEpoch: Long,
    val modelHash: String, val startedElapsedMs: Long, val completedElapsedMs: Long, val evidence: ByteArray)

@Dao
interface JournalDao {
    @Insert fun reviews(rows: List<ReviewFrameRow>)
    @Query("SELECT * FROM review_frames WHERE runId=:run AND sequence>=:since AND sequence<=:through ORDER BY sequence")
    fun reviews(run: String, since: Long, through: Long): List<ReviewFrameRow>
    @Query("SELECT * FROM review_frames WHERE runId=:run AND sequence=:sequence") fun review(run: String, sequence: Long): ReviewFrameRow?
    @Query("SELECT * FROM review_frames WHERE runId=:run ORDER BY sequence DESC LIMIT 1") fun lastReview(run: String): ReviewFrameRow?

    @Insert fun start(run: JournalRunRow)
    @Update fun update(run: JournalRunRow)
    @Query("SELECT * FROM journal_runs WHERE id=:id") fun run(id: String): JournalRunRow?
    @Query("SELECT * FROM journal_runs WHERE gameId=:game ORDER BY rowid") fun runs(game: String): List<JournalRunRow>
    @Query("SELECT * FROM journal_runs WHERE endedWallMs IS NULL") fun unfinished(): List<JournalRunRow>
    @Insert fun frames(frames: List<JournalFrameRow>)
    @Query("SELECT * FROM journal_frames WHERE runId=:run ORDER BY sequence LIMIT :limit OFFSET :offset")
    fun frames(run: String, limit: Int = 100, offset: Int = 0): List<JournalFrameRow>
    @Query("SELECT * FROM journal_frames WHERE runId=:run AND sequence>=:since ORDER BY sequence LIMIT :limit")
    fun recoveryFrames(run: String, since: Long, limit: Int = 161): List<JournalFrameRow>
    @Query("SELECT * FROM journal_frames WHERE runId=:run AND sequence>=:since AND sequence<=:through ORDER BY sequence LIMIT :limit")
    fun recoveryPage(run: String, since: Long, through: Long, limit: Int = 64): List<JournalFrameRow>
    @Query("SELECT * FROM journal_frames WHERE runId=:run AND sequence=:sequence") fun frame(run: String, sequence: Long): JournalFrameRow?
    @Query("SELECT EXISTS(SELECT 1 FROM journal_frames WHERE runId=:run AND sequence=:sequence AND evidence IS NOT NULL)")
    fun retained(run: String, sequence: Long): Boolean
    @Query("SELECT * FROM journal_frames WHERE runId=:run AND elapsedMs=:elapsed ORDER BY sequence LIMIT 2")
    fun contextFrames(run: String, elapsed: Long): List<JournalFrameRow>
    @Query("SELECT * FROM journal_frames WHERE runId=:run AND afterMoves IS NOT NULL ORDER BY sequence LIMIT 1")
    fun firstAcceptedFrame(run: String): JournalFrameRow?
    @Query("SELECT * FROM journal_frames WHERE runId=:run ORDER BY sequence DESC LIMIT 1") fun lastFrame(run: String): JournalFrameRow?
    @Query("SELECT sequence FROM journal_frames WHERE runId=:run AND imageTimestampNs>:timestampNs ORDER BY sequence LIMIT 1")
    fun firstAfterTimestamp(run:String,timestampNs:Long):Long?
    @Query("SELECT * FROM journal_frames WHERE runId=:run AND videoFile IS NOT NULL AND videoOffsetMs>=0 ORDER BY ABS(sequence-:sequence), sequence LIMIT 1")
    fun nearestVideo(run: String, sequence: Long): JournalFrameRow?
    @Upsert fun issues(rows: List<ProtocolIssueRow>)
    @Query("SELECT * FROM protocol_issues WHERE gameId=:game ORDER BY startedAtMs, id") fun issues(game: String): List<ProtocolIssueRow>
    @Query("SELECT * FROM protocol_issues WHERE gameId=:game AND state NOT IN ('RESOLVED','RESOLVED_MANUAL','RESOLVED_VIDEO_INFERRED','PRE_START') ORDER BY rowid")
    fun pendingIssues(game: String): List<ProtocolIssueRow>
    @Query("SELECT * FROM protocol_issues WHERE runId=:run AND state='OPEN'") fun openIssues(run: String): List<ProtocolIssueRow>
    @Insert fun revision(row: HistoryRevisionRow)
    @Query("SELECT * FROM history_revisions WHERE gameId=:game ORDER BY rowid") fun revisions(game: String): List<HistoryRevisionRow>
    @Query("SELECT COALESCE(SUM(byteCount),0) FROM journal_runs WHERE gameId=:game") fun bytes(game: String): Long
    @Query("SELECT COALESCE(SUM(byteCount),0) FROM journal_runs") fun totalBytes(): Long
    @Query("SELECT COALESCE(SUM(frameCount),0) FROM journal_runs WHERE gameId=:game") fun count(game: String): Long
    @Query("SELECT COUNT(*) FROM history_revisions WHERE gameId=:game") fun revisionCount(game: String): Long
    @Query("SELECT EXISTS(SELECT 1 FROM journal_runs WHERE gameId=:game AND limited=1)") fun limited(game: String): Boolean
}
