package dev.chessvision.app.data

import androidx.room.*

/** Revisable hypothesis checkpoint, separate from confirmed moves and PGN. */
@Entity(tableName = "working_transcripts", foreignKeys = [ForeignKey(entity = GameRow::class,
    parentColumns = ["id"], childColumns = ["gameId"], onDelete = ForeignKey.CASCADE)])
data class WorkingTranscriptRow(@PrimaryKey val gameId: String, val runId: String,
    val sequence: Long, val anchorFen: String, val anchorMoves: String,
    val revisionAtStart: Long, val updatedWallMs: Long, val bestSans: String,
    val alternatives: Int, val frontier: ByteArray)

data class WorkingTranscriptSummary(val bestSans: String, val alternatives: Int)

@Dao
interface WorkingTranscriptDao {
    @Query("SELECT * FROM working_transcripts WHERE gameId=:gameId")
    fun get(gameId: String): WorkingTranscriptRow?
    @Query("SELECT bestSans,alternatives FROM working_transcripts WHERE gameId=:gameId")
    fun summary(gameId: String): WorkingTranscriptSummary?
    @Upsert fun save(row: WorkingTranscriptRow)
    @Query("DELETE FROM working_transcripts WHERE gameId=:gameId")
    fun delete(gameId: String)
}
