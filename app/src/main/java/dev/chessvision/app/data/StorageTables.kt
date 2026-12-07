package dev.chessvision.app.data

import androidx.room.*

/** Materialized legal working candidates survive removal of their source media. */
@Entity(tableName="saved_working_variants",foreignKeys=[ForeignKey(entity=GameRow::class,parentColumns=["id"],childColumns=["gameId"],onDelete=ForeignKey.CASCADE)])
data class SavedWorkingVariantsRow(@PrimaryKey val gameId:String,val startFen:String,val confirmedMoves:String,
    val revisions:Long,val candidates:String)
/** Durable filesystem cleanup intent. Deliberately survives deletion of the game row. */
@Entity(tableName="storage_deletions")
data class StorageDeletionRow(@PrimaryKey val gameId:String,val mode:String,val paths:String)
@Dao interface StorageDao {
    @Upsert fun variants(row:SavedWorkingVariantsRow)
    @Query("SELECT * FROM saved_working_variants WHERE gameId=:id") fun variants(id:String):SavedWorkingVariantsRow?
    @Upsert fun pending(row:StorageDeletionRow)
    @Query("SELECT * FROM storage_deletions") fun pending():List<StorageDeletionRow>
    @Query("DELETE FROM storage_deletions WHERE gameId=:id") fun clearPending(id:String)
    @Query("DELETE FROM games WHERE id=:id") fun deleteGame(id:String)
    @Query("DELETE FROM selection WHERE gameId=:id") fun clearSelection(id:String)
    @Query("UPDATE videos SET status='DELETED',error='Видео удалено пользователем' WHERE gameId=:id") fun markMediaDeleted(id:String)
}
