package dev.chessvision.app.session

import dev.chessvision.app.video.AnalysisProgress
import dev.chessvision.app.video.AnalysisProgress.Stage
import java.io.File

data class AnalysisEvent(val offsetMs:Long?,val text:String)

/** Session worker only. One bounded, non-authoritative text log per game. */
class AnalysisLog(private val root:File) {
    private var game:String?=null
    private var entries=listOf<AnalysisEvent>()
    private var last:AnalysisProgress?=null
    private fun file(id:String):File {
        require(id.matches(Regex("[a-zA-Z0-9-]+")))
        return File(root,"analysis-logs/$id.tsv")
    }
    fun read(id:String):List<AnalysisEvent> {
        if(game!=id) {
            game=id
            last=null
            entries=runCatching { file(id).readLines().takeLast(360).mapNotNull { line ->
                if('\t' !in line) null else AnalysisEvent(line.substringBefore('\t').toLongOrNull(),line.substringAfter('\t'))
            } }.getOrDefault(emptyList())
        }
        return entries
    }
    fun start(id:String,plies:Int) {
        read(id)
        last=null
        entries=entries.takeLast(240)
        add(id,"Начинаем разбор. В исходной рабочей версии $plies полуходов.")
    }
    fun add(id:String,text:String,offset:Long?=null) {
        val old=read(id)
        entries=(old+AnalysisEvent(offset,text.replace('\n',' '))).takeLast(360)
        runCatching {
            val target=file(id)
            target.parentFile?.mkdirs()
            target.writeText(entries.joinToString("\n") { "${it.offsetMs ?: "-"}\t${it.text}" })
        }
    }
    fun update(id:String,p:AnalysisProgress) {
        read(id)
        val prior=last
        val warning=p.missingSinceMs ?: p.conflictSinceMs
        val previous=prior?.missingSinceMs ?: prior?.conflictSinceMs
        if(prior!=null && p.stage==prior.stage && warning==previous &&
            p.positionMs-prior.positionMs<60_000 && p.plies==prior.plies && p.lastMove==prior.lastMove) return
        last=p
        val message=when {
            p.missingSinceMs!=null -> "Не видим доску. Продолжаем искать её на следующих кадрах."
            p.conflictSinceMs!=null -> "Позиция расходится с рабочей версией. Проверяем другие ходы."
            else -> when(p.stage) {
                Stage.JOURNAL -> "Проверяем журнал камеры и ранее измеренные кадры."
                Stage.SELECT -> "Отбираем снимки по изменениям на доске."
                Stage.JPEG -> "Уточняем позицию по снимкам с помощью Lite."
                Stage.VIDEO -> "Снимков недостаточно. Читаем фрагмент видео."
                Stage.CACHE -> "Используем результаты предыдущего разбора."
                Stage.FINAL -> "Повторно проверяем последовательность ходов."
                Stage.SAVE -> "Проверяем легальность ходов и сохранность исходной записи."
            }
        }
        val moves=if(p.plies!=null && p.lastMove!=null) " Рабочая версия на этом этапе — ${p.plies} полуходов, последний ${p.lastMove}." else ""
        add(id,message+moves,warning ?: p.positionMs)
    }
}
