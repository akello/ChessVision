package dev.chessvision.app.camera

/** Queue losses have capture sequences, not media timestamps. Their uncertainty
 * is bounded by the nearest retained images on each side, not the whole clip. */
object ArchiveDropIntervals {
    fun map(rows:List<Pair<Long,Long>>,drops:List<LongRange>):List<LongRange> = drops.mapNotNull { drop ->
        val before=rows.lastOrNull { it.first<drop.first }?.second
        val after=rows.firstOrNull { it.first>drop.last }?.second
        val from=before?.plus(1) ?: 0L
        val through=after?.minus(1) ?: Long.MAX_VALUE
        if(from<=through) from..through else null
    }.sortedBy { it.first }
}
