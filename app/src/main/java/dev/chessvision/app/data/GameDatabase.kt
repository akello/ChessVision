package dev.chessvision.app.data

import android.content.Context
import androidx.room.*
import dev.chessvision.app.session.*

@Entity(tableName = "games")
data class GameRow(@PrimaryKey val id: String, val createdAtMs: Long, val updatedAtMs: Long,
    val status: String, val startFen: String, val provisionalSan: String?, val provisionalAtMs: Long?, val result: String)
@Entity(tableName = "moves", primaryKeys = ["gameId", "ply"], foreignKeys = [ForeignKey(
    entity = GameRow::class, parentColumns = ["id"], childColumns = ["gameId"], onDelete = ForeignKey.CASCADE)])
data class MoveRow(val gameId: String, val ply: Int, val san: String, val observedAtMs: Long)
@Entity(tableName = "videos", primaryKeys = ["gameId", "fileName"], foreignKeys = [ForeignKey(
    entity = GameRow::class, parentColumns = ["id"], childColumns = ["gameId"], onDelete = ForeignKey.CASCADE)])
data class VideoRow(val gameId: String, val fileName: String, val startedAtMs: Long, val status: String, val error: String?)
@Entity(tableName = "selection")
data class SelectionRow(@PrimaryKey val key: Int = 1, val gameId: String)
data class GameRows(@Embedded val game: GameRow,
    @Relation(parentColumn = "id", entityColumn = "gameId") val moves: List<MoveRow>,
    @Relation(parentColumn = "id", entityColumn = "gameId") val videos: List<VideoRow>)

@Dao
interface GameDao {
    @Transaction @Query("SELECT * FROM games ORDER BY updatedAtMs DESC, id") fun all(): List<GameRows>
    @Transaction @Query("SELECT * FROM games WHERE id=:id") fun get(id: String): GameRows?
    @Upsert fun game(row: GameRow)
    @Query("DELETE FROM moves WHERE gameId=:id") fun clearMoves(id: String)
    @Query("DELETE FROM videos WHERE gameId=:id") fun clearVideos(id: String)
    @Insert fun moves(rows: List<MoveRow>)
    @Insert fun videos(rows: List<VideoRow>)
    @Upsert fun select(row: SelectionRow)
    @Query("SELECT gameId FROM selection WHERE `key`=1") fun selectedId(): String?
    @Query("UPDATE games SET status='PAUSED' WHERE status='ACTIVE'") fun pauseInterrupted()
    @Query("UPDATE videos SET status='INTERRUPTED', error='Запись прервана завершением процесса' WHERE status='RECORDING'") fun interruptVideos()
}

@Database(entities = [GameRow::class, MoveRow::class, VideoRow::class, SelectionRow::class, JournalRunRow::class, JournalFrameRow::class, ProtocolIssueRow::class, HistoryRevisionRow::class, ReviewFrameRow::class, VideoAnalysisRow::class, VideoFrameRow::class, VideoProofRow::class, WorkingTranscriptRow::class, SavedWorkingVariantsRow::class, StorageDeletionRow::class],
    version = 7, exportSchema = true, autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6), AutoMigration(from = 6, to = 7)])
abstract class GameDatabase : RoomDatabase() {
    abstract fun storage(): StorageDao
    abstract fun games(): GameDao
    abstract fun journal(): JournalDao
    abstract fun videoAnalysis(): VideoAnalysisDao
    abstract fun working(): WorkingTranscriptDao
    companion object {
        fun open(context: Context) = Room.databaseBuilder(context.applicationContext, GameDatabase::class.java, "chessvision.db").build()
    }
}

class RoomGameRepository(private val database: GameDatabase) : GameRepository {
    private val dao get() = database.games()
    override fun all() = dao.all().map(::domain)
    override fun get(id: String) = dao.get(id)?.let(::domain)
    override fun selectedId() = dao.selectedId()
    override fun select(id: String) { requireNotNull(get(id)); dao.select(SelectionRow(gameId = id)) }
    override fun recoverInterrupted() = database.runInTransaction { dao.pauseInterrupted(); dao.interruptVideos() }
    override fun save(game: SavedGame) = saveHistory(game, "STATE", null)
    override fun saveHistory(game: SavedGame, origin: String, runId: String?) {
        val snapshot = game.snapshot()
        game.provisionalSan?.let { GameHistory.replay(snapshot.fen, it) }
        require(game.result in setOf("*", "1-0", "0-1", "1/2-1/2"))
        require(game.videos.map { it.fileName }.distinct().size == game.videos.size)
        database.runInTransaction {
            val previous = dao.get(game.id)
            val before = previous?.moves?.sortedBy { it.ply }?.joinToString(" ") { it.san } ?: ""
            val after = game.moves.joinToString(" ") { it.san }
            dao.game(GameRow(game.id, game.createdAtMs, game.updatedAtMs, game.status.name,
                game.startFen, game.provisionalSan, game.provisionalAtMs, game.result))
            if (before != after || origin.startsWith("RECOVERY_") || origin.startsWith("MANUAL_") || origin == "FINISH") {
                database.journal().revision(HistoryRevisionRow(java.util.UUID.randomUUID().toString(), game.id, runId,
                    game.updatedAtMs, origin, before, after, previous?.game?.provisionalSan, game.provisionalSan, game.result))
            }
            dao.clearMoves(game.id)
            dao.moves(game.moves.mapIndexed { index, move -> MoveRow(game.id,index,move.san,move.observedAtMs) })
            dao.clearVideos(game.id)
            dao.videos(game.videos.map { VideoRow(game.id,it.fileName,it.startedAtMs,it.status.name,it.error) })
        }
    }
    private fun domain(rows: GameRows): SavedGame {
        val g = rows.game
        return SavedGame(g.id,g.createdAtMs,g.updatedAtMs,SessionStatus.valueOf(g.status),g.startFen,
            rows.moves.sortedBy { it.ply }.map { SavedMove(it.san,it.observedAtMs) },g.provisionalSan,g.provisionalAtMs,g.result,
            rows.videos.sortedBy { it.startedAtMs }.map { SavedVideo(it.fileName,it.startedAtMs,VideoStatus.valueOf(it.status),it.error) },
            database.journal().issues(g.id).filter { dev.chessvision.app.journal.blocksProtocol(it.state) }.map { it.toDomain() })
    }
}
