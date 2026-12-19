package dev.chessvision.app.camera

/** Reserve temporal coverage of the WHOLE recording before prioritizing recent
 * density. Otherwise a dense recent window can evict every older position. */
object ArchiveRetention {
    data class Entry(val sequence:Long,val elapsedMs:Long,val bytes:Long,val timestampNs:Long=0)
    fun evictions(entries:List<Entry>,targetBytes:Long,protectedStamps:Set<Long> = emptySet()):List<Entry> {
        if(entries.size<3 || entries.sumOf { it.bytes }<=targetBytes) return emptyList()
        val coverageBudget=(targetBytes*40/100).coerceAtLeast(0)
        var spacing=250L
        val span=entries.last().elapsedMs-entries.first().elapsedMs
        var core:Set<Long>
        while(true) {
            val seen=HashSet<Long>()
            core=entries.filter { seen.add(it.elapsedMs/spacing) }.mapTo(linkedSetOf()) { it.sequence }
                .also { it+=entries.first().sequence;it+=entries.last().sequence }
            if(entries.filter { it.sequence in core }.sumOf { it.bytes }<=coverageBudget || spacing>span*2) break
            spacing*=2
        }
        val retained=core.toMutableSet()
        var bytes=entries.filter { it.sequence in retained }.sumOf { it.bytes }
        // Give one observed frame per working ply priority over recent density.
        // No pin may break the global quota or the timeline coverage above.
        if(protectedStamps.isNotEmpty()) for(entry in entries.asReversed()) {
            if(entry.timestampNs in protectedStamps && entry.sequence !in retained && bytes+entry.bytes<=targetBytes) {
                retained+=entry.sequence
                bytes+=entry.bytes
            }
        }
        // Coverage is protected. The remaining ~60% favors the newest frames,
        // with no assumption that a fixed 90 s of dense images fits the budget.
        for(entry in entries.asReversed()) if(entry.sequence !in retained && bytes+entry.bytes<=targetBytes) {
            retained+=entry.sequence;bytes+=entry.bytes
        }
        return entries.filter { it.sequence !in retained }
    }
}
