package dev.chessvision.app.recovery

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Side
import com.github.bhlangonijr.chesslib.Piece
import com.github.bhlangonijr.chesslib.PieceType
import com.github.bhlangonijr.chesslib.move.MoveList
import dev.chessvision.app.journal.EvidenceCodec

/** Historical audit. No SAN or scores from the working beam. */
internal object ObservedPrefix {
    data class Step(val san:String,val first:Long,val second:Long,val jpeg:List<Long> = emptyList(),
        val mediaUs:Pair<Long,Long>?=null,val deferredAtMs:Long?=null,val splitCandidate:String?=null,
        val shortGap:Boolean=false,val checkpoint:Long?=null)
    fun interface Review {
        fun read(first:RecoveryFrame,second:RecoveryFrame):List<RecoveryFrame>
    }
    data class Proof(val moves:List<Step>,val result:String?=null,val reply:Step?=null)
    private data class Position(val fen:String,val san:String,val promotion:Int?=null) {
        val colors=HistoricalMoveGraph.colors(fen)
        val promotedLabel=promotion?.let { HistoryRecovery.labels(fen)[it] }
        fun typeAtPromotion(p:FloatArray):Char? {
            val base=(promotion ?: return null)*13
            val labels=".PNBRQKpnbrqk"
            val total=labels.indices.sumOf { p[base+it].toDouble() }
            val i=labels.indices.firstOrNull { p[base+it]>.5*total } ?: return null
            return labels[i].takeIf { it.uppercaseChar() in "QRBN" }
        }
    }
    private fun successors(fen:String):List<Position> {
        val board=Board().apply { loadFromFen(fen) }
        return board.legalMoves().map { move ->
            val san=MoveList(fen).apply { add(move) }.toSanArray().single()
            check(board.doMove(move))
            val next=Position(board.fen,san,if(move.promotion==Piece.NONE) null else move.to.ordinal xor 56)
            board.undoMove()
            next
        }
    }

    /** Equal colours alone cannot distinguish four promotions. Each of
     * the two temporal votes needs an observed, legal piece at the target.
     * A king/pawn reading is never redistributed over the other types. */
    private fun typedMatches(legal:List<Position>,grouped:Map<String,List<FloatArray>>):List<Position> {
        val matches=legal.filter { it.colors in grouped }
        val first=matches.firstOrNull() ?: return matches
        if(first.promotion==null || matches.any { it.colors!=first.colors || it.promotion!=first.promotion })
            return matches
        val observed=grouped.getValue(first.colors)
        val types=observed.mapNotNull(first::typeAtPromotion).toSet()
        val candidates=matches.filter { it.promotedLabel in types }
        val only=candidates.singleOrNull() ?: return candidates
        return if(observed.any { p -> only.typeAtPromotion(p)==only.promotedLabel &&
                WorkingPathRepair.colorCost(only.colors,p)<=.5 }) candidates else emptyList()
    }

    /** An ambiguous exposure is not a witness. Keep every legal alternative,
     * including waiting on the old board, until a move AND its reply each
     * get a new pair. Never collapse two moves with the same colour map. */
    private class Fork(val atMs:Long,val depth:Int,val waiting:Boolean,val choices:List<Position>,
        val capture:Position?=null,val split:Boolean=false,val promoted:Position?=null) {
        private val replies=choices.associateWith { p -> successors(p.fen).map { it.colors }.toSet() }

        fun permits(move:Position):Boolean =
            (capture==null || move==capture) && (waiting || move in choices) && choices.none { it!=move && move.colors in replies.getValue(it) }

        fun permitsReply(move:Position,reply:Position):Boolean = choices.none {
            it!=move && (reply.colors==it.colors || reply.colors in replies.getValue(it))
        }

        fun rivalObserved(move:Position?,maps:Set<String>)=choices.any { pos ->
            pos!=move && (move!=null && pos.colors in maps || replies.getValue(pos).any { it in maps })
        }
    }

    /** On the follow-up to a disputed promotion reply, two Lite views
     * may disagree at different stationary squares. Both must show every
     * changed square and the same moving piece. All 64 colours must be
     * observed, and the promoted piece must still be visible and typed. */
    private fun corroboratedContinuation(promoted:Position,current:Position,legal:List<Position>,
        grouped:Map<String,List<FloatArray>>):Position? {
        val square=requireNotNull(promoted.promotion)
        if(grouped.size!=2 || grouped.values.any { it.size!=1 } || current.colors in grouped) return null
        val target=legal.singleOrNull { pos ->
            grouped.keys.all { map -> map.indices.count { map[it]!=pos.colors[it] }==1 }
        } ?: return null
        if(target.promotion!=null || target.colors[square]!=promoted.colors[square]) return null
        val to=target.colors.indices.singleOrNull { i ->
            target.colors[i]!='.' && current.colors[i]!=target.colors[i]
        } ?: return null
        val label=".PNBRQKpnbrqk".indexOf(HistoryRecovery.labels(target.fen)[to])
        var confirmed=false
        for((map,inputs) in grouped) {
            val i=map.indices.single { map[it]!=target.colors[it] }
            if(current.colors[i]!=target.colors[i] || grouped.keys.none { it[i]==target.colors[i] } ||
                map[i]!='.' && target.colors[i]!='.') return null
            val p=inputs.single()
            if(WorkingPathRepair.colorCost(map,p)>.5 ||
                p[to*13+label]<=.5*(0..12).sumOf { p[to*13+it].toDouble() }) return null
            val type=promoted.typeAtPromotion(p)
            if(type!=null && type!=promoted.promotedLabel) return null
            if(type!=null) confirmed=true
        }
        return target.takeIf { confirmed }
    }

    /** Same apparent arrival but two mutually exclusive origins. Neither
     * view is evidence of a departure until a later exposure settles it. */
    private fun conflictingOrigins(before:String,maps:Set<String>):Boolean {
        if(maps.size!=2) return false
        val destinations=maps.map { map ->
            val diff=map.indices.filter { map[it]!=before[it] }
            if(diff.size!=2) return false
            val to=diff.singleOrNull { before[it]=='.' } ?: return false
            val from=diff.singleOrNull { map[it]=='.' } ?: return false
            if(before[from]!=map[to]) return false
            to
        }
        return destinations.distinct().size==1
    }

    /** A single view of a sliding piece passing an intermediate square
     * can look legal while the other view sees it lifted. Require the same
     * origin, an unobstructed longer move and a new pair at the destination. */
    private fun inTransit(from:Position,via:Position,to:Position):Boolean {
        val board=Board().apply { loadFromFen(from.fen) }
        fun move(pos:Position)=MoveList(from.fen).apply { loadFromSan(pos.san) }.single()
        val a=move(via)
        val b=move(to)
        if(a.from!=b.from || board.getPiece(a.to)!=Piece.NONE ||
            board.getPiece(a.from).pieceType !in setOf(PieceType.BISHOP,PieceType.ROOK,PieceType.QUEEN)) return false
        val dx=a.to.file.ordinal-a.from.file.ordinal
        val dy=a.to.rank.ordinal-a.from.rank.ordinal
        val x=b.to.file.ordinal-b.from.file.ordinal
        val y=b.to.rank.ordinal-b.from.rank.ordinal
        return dx*y==dy*x && dx*x+dy*y>0 && dx*dx+dy*dy<x*x+y*y &&
            (x==0 || y==0 || kotlin.math.abs(x)==kotlin.math.abs(y))
    }

    /** The two journal images and a distinct interior JPEG must all show
     * the same entire board. Two crops of one exposure count only once. */
    private fun corroborates(target:Position,a:RecoveryFrame,b:RecoveryFrame,images:List<RecoveryFrame>):Boolean {
        if(images.size!=3 || images.first().imageTimestampNs!=a.imageTimestampNs ||
            images.last().imageTimestampNs!=b.imageTimestampNs ||
            images.first().elapsedMs!=a.elapsedMs || images.last().elapsedMs!=b.elapsedMs) return false
        if(images.zipWithNext().any { (x,y) -> x.runId!=y.runId || y.sequence<=x.sequence ||
                y.imageTimestampNs-x.imageTimestampNs<500_000_000L || y.elapsedMs-x.elapsedMs<500 }) return false
        return images.all { image ->
            image.inputs.size==2 && image.inputs.map { it.pieceInput }.toSet()==setOf("lite-full","lite-crop") &&
                image.inputs.all { input ->
                    input.source=="archive-lite" && WorkingHistoryReplay.valid(input) &&
                        input.probabilities?.let { p -> WorkingObservationGate.colors(p)==target.colors &&
                            WorkingPathRepair.cost(target.fen,listOf(p))<=.5 }==true
                }
        }
    }

    /** Nano can repeatedly add one impossible piece to a stationary board.
     * Only two independent, close Lite exposures of the already witnessed
     * position can exclude that artefact. Never excuse a competing legal move,
     * a missing piece, a colour change, or an anomaly during the transition. */
    private fun stationaryExtra(key:String,previous:Position,observed:List<RecoveryFrame>,
        atMs:Long,since:Long,before:Long):Boolean {
        val extra=key.indices.singleOrNull { key[it]!=previous.colors[it] } ?: return false
        if(previous.colors[extra]!='.' || atMs>=before) return false
        var first:Long?=null
        for(frame in observed) {
            val time=frame.elapsedMs
            if(time<since || time<atMs-1500) continue
            if(time>=before || time>atMs+1500) break
            val pair=frame.inputs
            if(pair.size!=2 || pair.map { it.pieceInput }.toSet()!=setOf("lite-full","lite-crop") ||
                pair.any { !WorkingHistoryReplay.valid(it) || it.probabilities?.let { p ->
                    WorkingObservationGate.colors(p)==previous.colors &&
                        WorkingPathRepair.colorCost(previous.colors,p)<=.5
                }!=true }) {
                first=null
                continue
            }
            val left=first
            if(left==null) first=time
            else if(left<=atMs && time>=atMs && time-left>=500) return true
        }
        return false
    }

    /** A single camera view can echo the same disputed quiet move as
     * one Lite view. Only a material change, independently re-observed
     * in both streams before the next reply, can disambiguate that fork. */
    private fun resolvesSplit(step:Step,rival:Position,before:Position,target:Position,
        conflictMs:Long,a:RecoveryFrame,b:RecoveryFrame,replyMs:Long,journal:List<RecoveryFrame>):Boolean {
        if(step.splitCandidate!=rival.san || step.deferredAtMs==null ||
            kotlin.math.abs(conflictMs-step.deferredAtMs)>1000 || conflictMs>=a.elapsedMs ||
            rival.colors.count { it=='.' }!=before.colors.count { it=='.' } ||
            target.colors.count { it=='.' }!=before.colors.count { it=='.' }+1 ||
            before.colors.indices.any { rival.colors[it]!=before.colors[it] && target.colors[it]!=before.colors[it] }) return false
        fun strong(f:RecoveryFrame):List<String> = (f.encodedInputs?.let(EvidenceCodec::decode) ?: f.inputs)
            .filter(WorkingHistoryReplay::valid).mapNotNull { input ->
                val p=requireNotNull(input.probabilities)
                WorkingObservationGate.colors(p)?.takeIf { WorkingPathRepair.colorCost(it,p)<=.5 }
            }
        if(listOf(a,b).any { f ->
                f.inputs.map { it.pieceInput }.toSet()!=setOf("lite-full","lite-crop") ||
                    strong(f).count { it==target.colors }!=2
            }) return false
        val replies=successors(rival.fen).map { it.colors }.toSet()
        var first:Long?=null
        var supported=false
        for(row in journal) {
            if(row.elapsedMs<=conflictMs || row.elapsedMs>=replyMs) continue
            val keys=strong(row)
            if(keys.any { it==rival.colors || it in replies || it==before.colors }) return false
            if(row.elapsedMs<=b.elapsedMs || row.elapsedMs-b.elapsedMs>6000) continue
            if(target.colors !in keys) return false
            if(first==null) first=row.elapsedMs
            else if(row.elapsedMs-first>=500) supported=true
        }
        return supported
    }

    /** Re-evaluate a bounded media interval, then continue on the original
     * journal. Local sample numbers are never persisted as journal IDs. */
    fun extend(anchor:String,base:Proof?,measured:List<RecoveryFrame>,journal:List<RecoveryFrame>,
        onset:Long,throughMs:Long,windows:List<LongRange> = listOf(0L..throughMs),
        onMissingReply:()->Unit={},onStall:(Long)->Unit={}):Proof? {
        if(base?.result!=null || measured.size<4 || journal.isEmpty()) return base
        if(measured.any { it.elapsedMs!=it.imageTimestampNs/1_000_000 ||
                it.inputs.any { m -> m.source!="archive-lite" && m.source!="video-lite" } }) return base
        if(measured.first().sequence!=1L || measured.last().elapsedMs>throughMs ||
            measured.zipWithNext().any { (a,b) -> b.sequence!=a.sequence+1 || b.runId!=a.runId ||
                b.elapsedMs<=a.elapsedMs } ||
            journal.zipWithNext().any { (a,b) -> b.sequence!=a.sequence+1 || b.runId!=a.runId ||
                b.elapsedMs<=a.elapsedMs || b.imageTimestampNs<=a.imageTimestampNs }) return base
        val original=base?.moves.orEmpty()
        // Frames before the last confirmed position only warm up the tracker.
        // Never use them to witness a later step or count that move twice.
        val boundary=original.lastOrNull()?.second ?: 0L
        val floor=journal.lastOrNull { it.sequence<=boundary }?.elapsedMs ?: -1L
        val samples=measured.dropWhile { it.elapsedMs<=floor }
        if(samples.size<4) return base
        val start=dev.chessvision.app.session.GameHistory.replay(anchor,original.joinToString(" ") { it.san }).fen
        // Keep every original row between disjoint probes. Only the covered
        // ranges use Lite as the primary read; audit originals below as well.
        if(windows.isEmpty() || windows.last().last!=throughMs ||
            windows.zipWithNext().any { (a,b) -> a.last>=b.first } ||
            samples.any { f -> windows.none { f.elapsedMs in it } }) return base
        // If the first probe targets a late stall with no proven step yet,
        // retain the complete lead-in from the unresolved onset.
        val outside=journal.filter { f ->
            (f.elapsedMs>=samples.first().elapsedMs || base==null && f.sequence>=onset) &&
                windows.none { f.elapsedMs in it }
        }
        val source=outside.associateBy { it.elapsedMs }
        val pass=samples.first().runId
        val timeline=(samples+outside).sortedBy { it.elapsedMs }.mapIndexed { index,frame ->
            frame.copy(sequence=index+1L,imageTimestampNs=if(frame.elapsedMs in source)
                frame.elapsedMs*1_000_000 else frame.imageTimestampNs,runId=pass)
        }
        var stall:Long?=null
        var needsReply=false
        var recovered:JournalGap.Extension?=null
        val found=checkWindow(start,timeline.asSequence(),1,
            onTimeout={ fen,at,seen ->
                recovered=JournalGap.recover(fen,at,timeline,journal,{ it.elapsedMs !in source },seen)
            },
            mediaAt={ it.elapsedMs !in source },onStall={ stall=it },
            onWaiting={ step,stopMs ->
                val a=timeline[(step.first-1).toInt()]
                val b=timeline[(step.second-1).toInt()]
                val last=windows.last()
                // Only request more evidence for a witnessed move at this
                // edge. A contradiction inside the window remains a veto.
                needsReply=a.elapsedMs in last && b.elapsedMs in last &&
                    throughMs-b.elapsedMs in 0..8000 && (stopMs==null || stopMs>throughMs)
            })
        if(found==null) {
            if(needsReply) onMissingReply()
            return base
        }
        // A local probe alone cannot prove EOF. A terminal journal bridge
        // below must pass the same original-row audit as every other step.
        val response=found.reply ?: return base
        if(base?.reply!=null && found.moves.first().san!=base.reply.san) return base
        if(original.size+found.moves.size>256) return base
        val steps=found.moves+response+recovered?.steps.orEmpty()
        if(original.size+steps.size>256) return base
        recovered?.let { stall=it.lastMs }
        val mapped=mutableListOf<Step>()
        var previous=Position(start,"")
        var since=timeline.first().elapsedMs
        audit@ for((index,step) in steps.withIndex()) {
            val a=timeline[(step.first-1).toInt()]
            val b=timeline[(step.second-1).toInt()]
            val legal=successors(previous.fen)
            val target=legal.single { it.san==step.san }
            val leftRaw=source[a.elapsedMs]
            val rightRaw=source[b.elapsedMs]
            if(leftRaw==null || rightRaw==null || windows.any { it.first in since..b.elapsedMs }) {
                // Retain the veto for every legal competitor except an
                // independently resolved split with exactly one raw vote.
                var splitVote=false
                val competing=legal.filter { it!=target && (target.promotion==null || it.colors!=target.colors) }
                var incompatible=emptySet<String>()
                val auditEnd=if(step.checkpoint!=null && steps.getOrNull(index+1)?.checkpoint!=step.checkpoint)
                    maxOf(b.elapsedMs,journal.first { it.sequence==step.checkpoint }.elapsedMs) else b.elapsedMs
                for(row in journal) {
                    if(row.elapsedMs !in since..auditEnd) continue
                    val inputs=row.encodedInputs?.let(EvidenceCodec::decode) ?: row.inputs
                    val wrong=mutableListOf<String>()
                    var compatible=false
                    for(input in inputs.filter(WorkingHistoryReplay::valid)) {
                        val p=input.probabilities ?: continue
                        val key=WorkingObservationGate.colors(p) ?: continue
                        if(WorkingPathRepair.colorCost(key,p)>.5) continue
                        if(key==target.colors && target.promotion!=null &&
                            target.typeAtPromotion(p)?.let { it!=target.promotedLabel }==true) break@audit
                        if(competing.any { it.colors==key }) {
                            val rival=competing.singleOrNull { it.colors==key } ?: break@audit
                            val reply=steps.getOrNull(index+1) ?: break@audit
                            if(splitVote || !resolvesSplit(step,rival,previous,target,row.elapsedMs,a,b,
                                    timeline[reply.first.toInt()-1].elapsedMs,journal)) break@audit
                            splitVote=true
                        }
                        if(key==previous.colors || key==target.colors) compatible=true
                        else if(key.indices.count { key[it]!=target.colors[it] }>1) wrong+=key
                    }
                    val repeated=if(compatible) emptySet() else wrong.groupingBy { it }.eachCount()
                        .filter { (key,n) -> n>=2 && !stationaryExtra(key,previous,samples,
                            row.elapsedMs,since,a.elapsedMs) }.keys
                    if(repeated.any { it in incompatible }) break@audit
                    incompatible=repeated
                }
            }
            if(leftRaw==null || rightRaw==null) {
                // Retain PTS as evidence. The floor row defines the next
                // unresolved journal boundary without swallowing later rows.
                val left=journal.lastOrNull { it.elapsedMs<=a.elapsedMs } ?: return base
                val right=journal.lastOrNull { it.elapsedMs<=b.elapsedMs } ?: return base
                // One pair can straddle the handover. Both samples must carry
                // different capture times even allowing for clock rounding.
                if((leftRaw==null)!=(rightRaw==null) && b.elapsedMs-a.elapsedMs<700) break
                mapped+=step.copy(first=left.sequence,second=right.sequence,
                    mediaUs=a.imageTimestampNs/1000 to b.imageTimestampNs/1000)
            } else {
                mapped+=step.copy(first=leftRaw.sequence,second=rightRaw.sequence)
            }
            previous=target
            since=b.elapsedMs+1
        }
        // If the original journal vetoes the resolving reply, the preceding
        // fork must not even serve as the witness for an earlier step.
        val blocked=steps.getOrNull(mapped.size)?.checkpoint
        if(blocked!=null) while(mapped.lastOrNull()?.checkpoint==blocked) mapped.removeAt(mapped.lastIndex)
        if(mapped.lastOrNull()?.let { it.deferredAtMs!=null || it.shortGap }==true)
            mapped.removeAt(mapped.lastIndex)
        if(mapped.size<2 || mapped.last().second<onset || mapped.first().first<(original.lastOrNull()?.second ?: 0)) return base
        if(mapped.size==steps.size) {
            if(throughMs==journal.last().elapsedMs && mapped.last().checkpoint!=null)
                recovered?.result?.let { return Proof(original+mapped,result=it) }
            if(needsReply) onMissingReply()
            stall?.let(onStall)
        } else onStall(timeline[steps[mapped.size].first.toInt()-1].elapsedMs)
        return Proof(original+mapped.dropLast(1),reply=mapped.last())
    }

    fun checkWindow(anchor:String,frames:Sequence<RecoveryFrame>,onset:Long,
        review:Review?=null,reviewAfter:Long=0,mediaCount:Int=0,
        mediaAt:(RecoveryFrame)->Boolean={ it.sequence<=mediaCount },
        onWaiting:(Step,Long?)->Unit={_,_->},onTimeout:(String,Long,Set<String>)->Unit={_,_,_->},
        onStall:(Long)->Unit={}):Proof? {
        var current=Position(anchor,"")
        var legal=successors(anchor)
        var pending:Position?=null
        var first:RecoveryFrame?=null
        var previous:RecoveryFrame?=null
        val steps=mutableListOf<Step>()
        var lastMatch:Long?=null
        var consecutive=0
        var stopped=false
        var examinedMs=0L
        var previousConsensus=setOf<String>()
        var attempts=0
        var fork:Fork?=null
        var possibleTransit=false
        var extraAtTransit=false
        var disputedArrival=false
        var disputedOrigin:Pair<Long,Position>?=null
        var obscuredAt:Long?=null
        var cleanAt:Long?=null
        var promotionLostAt:Long?=null
        val seen=mutableSetOf(current.colors)
        val gap=ShortGap()
        for(frame in frames) {
            val prev=previous
            if(frame.reviewBatch!=null || frame.imageTimestampNs<=0 || prev!=null &&
                (frame.runId!=prev.runId || frame.sequence!=prev.sequence+1 ||
                 frame.elapsedMs<=prev.elapsedMs || frame.imageTimestampNs<=prev.imageTimestampNs)) return null
            previous=frame
            if(stopped) continue
            examinedMs=frame.elapsedMs
            if(prev!=null && frame.elapsedMs-prev.elapsedMs>6000) return null
            if(lastMatch==null) lastMatch=frame.elapsedMs
            if(frame.elapsedMs-lastMatch>10000 && frame.elapsedMs-(first?.elapsedMs ?: lastMatch)>6000) {
                if(steps.size>=2 && pending==null && fork==null && obscuredAt==null &&
                    disputedOrigin==null && current.promotion==null && promotionLostAt==null)
                    onTimeout(current.fen,lastMatch,seen)
                stopped=true
                continue
            }
            val inputs=frame.encodedInputs?.let(EvidenceCodec::decode) ?: frame.inputs
            val reads=inputs.filter(WorkingHistoryReplay::valid).distinctBy { it.pieceInput }
                .mapNotNull { it.probabilities }
            val grouped=reads.mapNotNull { p -> WorkingObservationGate.colors(p)?.let { it to p } }
                .groupBy({ it.first }, { it.second })
            val maps=grouped.keys
            val exact=typedMatches(legal,grouped)
            val branch=fork
            val follow=branch?.promoted?.takeIf { exact.isEmpty() && mediaAt(frame) &&
                steps.size==branch.depth+1 && inputs.size==2 &&
                inputs.map { it.pieceInput }.toSet()==setOf("lite-full","lite-crop") }
                ?.let { corroboratedContinuation(it,current,legal,grouped) }
            val matches=if(follow==null) exact else listOf(follow)
            if(!mediaAt(frame) || branch!=null || current.promotion!=null || obscuredAt!=null ||
                disputedOrigin!=null || disputedArrival || promotionLostAt!=null) {
                gap.reset()
            } else {
                val bridge=gap.observe(frame,current.fen,current.colors,legal.map { it.colors },seen,
                    grouped,lastMatch,pending?.san)
                if(bridge!=null) {
                    if(steps.size>254) return null
                    val middle=legal.single { it.san==bridge.move }
                    val end=successors(middle.fen).single { it.san==bridge.reply }
                    // One intermediate exposure. Its independent corroboration
                    // is the reply pair, not another crop of the same photo.
                    steps+=Step(middle.san,bridge.mid,bridge.mid,shortGap=true)
                    steps+=Step(end.san,bridge.first,frame.sequence)
                    current=end
                    legal=successors(end.fen)
                    seen+=middle.colors
                    seen+=end.colors
                    previousConsensus=emptySet()
                    pending=null
                    first=null
                    possibleTransit=false
                    extraAtTransit=false
                    lastMatch=frame.elapsedMs
                    consecutive=2
                    gap.reset()
                    continue
                }
            }
            // Do not step across a stable incompatible checkpoint, a takeback,
            // or competing legal maps. Ignore isolated hand/crop artefacts.
            val consensus=grouped.filterValues { it.size>=2 }.keys
            val conflicts=consensus.filter { map -> map in previousConsensus &&
                map!=current.colors && matches.none { it.colors==map } }
            previousConsensus=consensus
            val square=current.promotion
            if(square!=null) {
                // A lifted/replaced piece can be invisible while the player
                // finishes promotion. Never bridge another legal move or a
                // return. Only the observed answer can clear this gap.
                val missing=conflicts.singleOrNull()
                if(mediaAt(frame) && pending==null && matches.isEmpty() && missing!=null &&
                    missing !in seen && missing[square]=='.' &&
                    missing.indices.all { it==square || missing[it]==current.colors[it] }) {
                    if(promotionLostAt==null) promotionLostAt=frame.elapsedMs
                    consecutive=0
                    continue
                }
                if(maps.any { it!=current.colors && it in seen } ||
                    grouped[current.colors].orEmpty().any { p -> WorkingPathRepair.colorCost(current.colors,p)<=.5 &&
                        current.typeAtPromotion(p)?.let { it!=current.promotedLabel }==true }) {
                    stopped=true
                    continue
                }
                if(promotionLostAt!=null && frame.elapsedMs-promotionLostAt>10000) {
                    stopped=true
                    continue
                }
            }
            val obscured=obscuredAt
            if(obscured!=null) {
                // A one-square glitch is harmless only if both Lite views
                // return twice to the board already witnessed, before a move.
                if(!mediaAt(frame) || frame.elapsedMs-obscured>3000 ||
                    matches.isNotEmpty() || maps.any { it!=current.colors }) {
                    stopped=true
                    continue
                }
                val clean=grouped[current.colors]?.count {
                    WorkingPathRepair.cost(current.fen,listOf(it))<=.5
                } ?: 0
                val firstClean=cleanAt
                if(clean<2) cleanAt=null
                else if(firstClean==null) cleanAt=frame.elapsedMs
                else if(frame.elapsedMs-firstClean>=500) {
                    obscuredAt=null
                    cleanAt=null
                    lastMatch=frame.elapsedMs
                    consecutive=2
                }
                continue
            }
            val waiting=current.colors in maps
            if(matches.size>1 || matches.isNotEmpty() && waiting) {
                val split=disputedArrival && waiting && pending!=null && matches.singleOrNull()==pending &&
                    mediaAt(frame) && frame.elapsedMs-requireNotNull(first).elapsedMs<=3000
                if(branch!=null || pending!=null && !split || conflicts.isNotEmpty() ||
                    matches.any { it.colors in seen } || matches.distinctBy { it.colors }.size!=matches.size ||
                    maps.size!=matches.size+(if(waiting) 1 else 0)) {
                    stopped=true
                } else {
                    if(split) {
                        pending=null
                        first=null
                        disputedArrival=false
                    }
                    fork=Fork(frame.elapsedMs,steps.size,waiting,matches,split=split)
                    consecutive=0
                }
                continue
            }
            val resolving=branch!=null && steps.size==branch.depth
            if(branch!=null) {
                val chosen=if(resolving) null else current
                // A stable competing line, a return or an unseen bridge
                // cannot be explained away by a later matching end position.
                if((resolving && (frame.elapsedMs-branch.atMs>6000 || waiting && pending!=null)) ||
                    maps.any { it!=current.colors && it in seen } ||
                    branch.rivalObserved(chosen,maps) ||
                    matches.any { if(resolving) !branch.permits(it) else !branch.permitsReply(current,it) }) {
                    stopped=true
                    continue
                }
            }
            var next=matches.singleOrNull()
            val strong=follow!=null || next?.let { pos ->
                grouped.getValue(pos.colors).any { WorkingPathRepair.cost(pos.fen,listOf(it))<=.5 }
            }==true
            // A possible reply seen with a different promotion type is
            // neither a vote nor grounds to discard it. Keep its legal
            // continuations until two new pairs settle the discrepancy.
            if(square!=null && next!=null &&
                strong && next.colors[square]==current.colors[square] &&
                grouped.getValue(next.colors).any { p ->
                    WorkingPathRepair.colorCost(next.colors,p)<=.5 &&
                        current.typeAtPromotion(p)?.let { it!=current.promotedLabel }==true
                }) {
                if(promotionLostAt==null || !mediaAt(frame) || branch!=null || pending!=null ||
                    conflicts.isNotEmpty() || next.colors in seen) stopped=true
                else fork=Fork(frame.elapsedMs,steps.size,true,listOf(next),promoted=current)
                continue
            }
            if(next!=null && pending==null && mediaAt(frame) && reads.size==2 &&
                conflicts.isEmpty() && conflictingOrigins(current.colors,maps)) {
                if(disputedOrigin!=null || next.colors in seen) stopped=true
                else disputedOrigin=frame.elapsedMs to next
                consecutive=0
                continue
            }
            val uncertain=disputedOrigin
            if(uncertain!=null && (frame.elapsedMs-uncertain.first>6000 ||
                maps.any { it in seen } || successors(uncertain.second.fen).any { it.colors in maps } ||
                next!=null && next!=uncertain.second &&
                (!mediaAt(frame) || grouped[next.colors]?.count {
                    WorkingPathRepair.cost(next.fen,listOf(it))<=.5
                }!=2))) {
                stopped=true
                continue
            }
            val prior=first
            val candidate=pending
            var jpeg=emptyList<Long>()
            // Recheck an adjacent missing second witness only. Never overrule
            // another legal move, the current board or a return to an old one.
            if(branch==null && review!=null && attempts<2 && prior!=null && prior===prev && prior.sequence>reviewAfter && candidate!=null &&
                candidate.promotion==null && current.promotion==null &&
                (next==null || next==candidate && (!strong || conflicts.isNotEmpty())) &&
                frame.elapsedMs-prior.elapsedMs in 1000..6000 && maps.none { it in seen } &&
                maps.all { map -> map.indices.count { map[it]!=candidate.colors[it] }<=1 }) {
                attempts++
                val images=review.read(prior,frame)
                if(corroborates(candidate,prior,frame,images)) {
                    next=candidate
                    jpeg=images.map { it.sequence }
                }
            }
            if(conflicts.isNotEmpty() && jpeg.isEmpty()) {
                val glitch=conflicts.singleOrNull()
                if(mediaAt(frame) && pending==null && matches.isEmpty() &&
                    glitch!=null && glitch !in seen && glitch.indices.count { glitch[it]!=current.colors[it] }==1) {
                    obscuredAt=frame.elapsedMs
                    consecutive=0
                    continue
                }
                stopped=true
                continue
            }
            if(next==null) {
                if(grouped[current.colors]?.any { WorkingPathRepair.cost(current.fen,listOf(it))<=.5 }==true) {
                    lastMatch=frame.elapsedMs
                    consecutive++
                    pending=null
                    first=null
                } else {
                    consecutive=0
                }
                continue
            }
            consecutive=0
            if(mediaAt(frame) && candidate!=null && prior!=null && candidate!=next &&
                ((possibleTransit && frame.elapsedMs-prior.elapsedMs<=3000) ||
                    (extraAtTransit && frame.elapsedMs-prior.elapsedMs<=6000)) &&
                grouped[next.colors]?.size==2 && strong && inTransit(current,candidate,next)) {
                first=null
                pending=null
            }
            // One view saw a piece in flight and the other suggested a
            // quiet move. A subsequent capture can rule that move out by
            // material, but needs both views twice and a witnessed reply.
            fun clearPair(pos:Position)=mediaAt(frame) && grouped[pos.colors]?.count {
                WorkingPathRepair.cost(pos.fen,listOf(it))<=.5
            }==2
            if(branch==null && pending!=null && candidate!=null && prior!=null && candidate!=next &&
                possibleTransit && frame.elapsedMs-prior.elapsedMs<=3000 &&
                candidate.colors.count { it=='.' }==current.colors.count { it=='.' } &&
                next.colors.count { it=='.' }==current.colors.count { it=='.' }+1 &&
                candidate.colors.indices.all { current.colors[it]==candidate.colors[it] ||
                    current.colors[it]==next.colors[it] } && clearPair(next)) {
                val alternative=Fork(prior.elapsedMs,steps.size,true,listOf(candidate),next)
                if(alternative.permits(next)) {
                    fork=alternative
                    pending=null
                    first=null
                }
            }
            if(next.colors in seen || (pending!=null && pending!=next)) {
                stopped=true
                continue
            }
            if(resolving && branch.capture!=null && !clearPair(next)) {
                stopped=true
                continue
            }
            if(next==candidate) {
                // A recurring full-frame error cannot supply both votes
                // when the second view repeatedly lacks the arrival.
                if((possibleTransit || disputedArrival) && mediaAt(frame) && maps.size==2 &&
                    next.colors.indices.any { i -> current.colors[i]=='.' && next.colors[i]!='.' &&
                        maps.any { it[i]=='.' } }) {
                    disputedArrival=true
                    possibleTransit=false
                    continue
                }
                possibleTransit=false
                extraAtTransit=false
            }
            if(jpeg.isEmpty() && !strong) continue
            val witness=first
            if(witness==null || frame.elapsedMs-witness.elapsedMs>6000) {
                pending=next
                disputedArrival=false
                possibleTransit=mediaAt(frame) && reads.size==2 && maps.size==2 &&
                    maps.any { map ->
                        val changed=map.indices.singleOrNull { map[it]!=next.colors[it] }
                        changed!=null && map[changed]=='.' && current.colors[changed]=='.'
                    }
                // The other view may add a single impossible piece off the
                // path. It cannot make the intermediate stop a second vote.
                extraAtTransit=mediaAt(frame) && reads.size==2 && maps.size==2 &&
                    maps.any { map ->
                        val added=map.indices.singleOrNull { map[it]!=next.colors[it] }
                        added!=null && next.colors[added]=='.' && current.colors[added]=='.' && map[added]!='.'
                    }
                first=frame
                continue
            }
            if(frame.elapsedMs-witness.elapsedMs<500) continue
            if(promotionLostAt!=null) {
                // Require the promoted piece back on the same square on
                // a strong, complete, legal reply. A capture cannot do it.
                if(!mediaAt(frame) || !mediaAt(witness) ||
                    next.colors[requireNotNull(square)]!=current.colors[square] ||
                    grouped.getValue(next.colors).none { p ->
                        current.typeAtPromotion(p)==current.promotedLabel &&
                            WorkingPathRepair.colorCost(next.colors,p)<=.5
                    }) continue
                promotionLostAt=null
            }
            if(steps.size>=256) return null
            steps+=Step(next.san,witness.sequence,frame.sequence,jpeg,
                deferredAtMs=if(resolving) branch.atMs else null,
                splitCandidate=if(resolving && branch.split) branch.choices.single().san else null)
            if(branch!=null && !resolving) fork=null
            disputedArrival=false
            disputedOrigin=null
            current=next
            seen+=next.colors
            legal=successors(next.fen)
            pending=null
            first=null
            lastMatch=frame.elapsedMs
            consecutive=2
        }
        fork?.let { unresolved ->
            // The pair is only a scheduling hint. Do not return its SAN
            // as a witness or a proof without a complete response.
            if(steps.size==unresolved.depth+1) onWaiting(steps.last(),examinedMs.takeIf { stopped })
            while(steps.size>unresolved.depth) steps.removeAt(steps.lastIndex)
            stopped=true
        }
        if(steps.isEmpty() || steps.last().second<onset) return null
        // Only a terminal position has no reply. Require persistent support
        // through the actual end, not just a convenient earlier frame.
        if(!stopped && consecutive>=3 && current.san.endsWith("#") && legal.isEmpty()) {
            val board=Board().apply { loadFromFen(current.fen) }
            if(board.isMated) return Proof(steps,if(board.sideToMove==Side.BLACK) "1-0" else "0-1")
        }
        // The next move may occur minutes after the witnessed reply. Target
        // the actual stalled transition, not the timestamp of that reply.
        if(stopped || first!=null || consecutive==0)
            onStall(fork?.atMs ?: first?.elapsedMs ?: obscuredAt ?: minOf(examinedMs,(lastMatch ?: examinedMs)+1000))
        return steps.dropLast(1).takeIf { it.isNotEmpty() }?.let { Proof(it,reply=steps.last()) }
    }
}
