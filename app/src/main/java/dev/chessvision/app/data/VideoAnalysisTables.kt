package dev.chessvision.app.data

import androidx.room.*

/** Separate from live observations. ptsUs is the decoder's media clock. */
@Entity(tableName="video_analyses",foreignKeys=[ForeignKey(entity=GameRow::class,parentColumns=["id"],childColumns=["gameId"],onDelete=ForeignKey.CASCADE)],indices=[Index("gameId")])
data class VideoAnalysisRow(@PrimaryKey val id:String,val gameId:String,val fileName:String,val sha256:String,
    val fileSize:Long,val modifiedMs:Long,val createdMs:Long,val startFen:String,val basisMoves:String,val basisCandidate:String?,
    val basisResult:String,val basisFinished:Boolean,val revisions:Long,val journalBoundary:String,
    val state:String,val frameCount:Long=0,val byteCount:Long=0,val lastPtsUs:Long=-1,
    val provedThrough:Long=-1,val proposedMoves:String="",val complete:Boolean=false,val error:String?=null)
@Entity(tableName="video_frames",primaryKeys=["analysisId","sequence"],foreignKeys=[ForeignKey(entity=VideoAnalysisRow::class,parentColumns=["id"],childColumns=["analysisId"],onDelete=ForeignKey.CASCADE)])
data class VideoFrameRow(val analysisId:String,val sequence:Long,val ptsUs:Long,val evidence:ByteArray)
@Entity(tableName="video_proofs",primaryKeys=["analysisId","sequence"],foreignKeys=[ForeignKey(entity=VideoAnalysisRow::class,parentColumns=["id"],childColumns=["analysisId"],onDelete=ForeignKey.CASCADE)])
data class VideoProofRow(val analysisId:String,val sequence:Long,val moves:String,val anchorMoves:String,val fromSequence:Long,val horizon:Int,val nodes:Int,val references:String)
@Dao interface VideoAnalysisDao {
    @Insert fun start(row:VideoAnalysisRow)
    @Update fun update(row:VideoAnalysisRow)
    @Query("SELECT * FROM video_analyses WHERE id=:id") fun get(id:String):VideoAnalysisRow?
    @Query("SELECT * FROM video_analyses WHERE gameId=:id ORDER BY rowid DESC LIMIT 1") fun latest(id:String):VideoAnalysisRow?
    @Query("SELECT * FROM video_analyses WHERE gameId=:id ORDER BY rowid DESC") fun allForGame(id:String):List<VideoAnalysisRow>
    @Query("SELECT COALESCE(SUM(byteCount),0) FROM video_analyses WHERE gameId=:id") fun bytes(id:String):Long
    @Query("SELECT COALESCE(SUM(byteCount),0) FROM video_analyses") fun totalBytes():Long
    @Insert fun frame(row:VideoFrameRow)
    @Insert(onConflict=OnConflictStrategy.ABORT) fun proof(row:VideoProofRow)
    @Query("SELECT * FROM video_frames WHERE analysisId=:id AND sequence>=:since ORDER BY sequence LIMIT :limit")
    fun frames(id:String,since:Long=1,limit:Int=64):List<VideoFrameRow>
    @Query("SELECT * FROM video_frames WHERE analysisId=:id AND sequence=:sequence") fun frame(id:String,sequence:Long):VideoFrameRow?
    @Query("SELECT * FROM video_proofs WHERE analysisId=:id ORDER BY sequence") fun proofs(id:String):List<VideoProofRow>
    @Query("UPDATE video_analyses SET state='INTERRUPTED' WHERE state='RUNNING'") fun interrupted()
}
