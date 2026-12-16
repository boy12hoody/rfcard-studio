package im.hiroki.rfcardstudio.rfcard

/**
 * The route rows of [builtRaw] (LTE CA, EN-DC and NR-CA tables) in which two bands hold one receiver
 * ([resourceReceivers]) with a pair of resources the base card's own rows never give two bands, as
 * "table/row: B1 67/51 + B41 243/243". Empty for a build the modem can allocate; two such rows crash-looped the
 * OnePlus 13's modem (2026-12-16, trm_rf_alloc.cpp:1696 and rf_nr5g_scout_cfg.c:1287).
 */
internal fun receiverClashes(baseRaw: ByteArray, builtRaw: ByteArray): List<String> {
    fun pairsOf(card: RfCardEndc.Card): Sequence<Triple<Int, Int, Pair<RfCardEndc.Comp, RfCardEndc.Comp>>> = sequence {
        for ((number, table) in card.rows) {
            for ((index, row) in table.withIndex()) {
                val comps = card.components(row).filter { !it.contiguous }
                for (i in comps.indices) for (j in i + 1 until comps.size) {
                    val a = comps[i]
                    val c = comps[j]
                    if (a.tech != c.tech || a.band != c.band) yield(Triple(number, index, a to c))
                }
            }
        }
    }
    fun shares(a: RfCardEndc.Comp, c: RfCardEndc.Comp) =
        resourceReceivers(a.resources[0]).any { it in resourceReceivers(c.resources[0]) }

    val stock = HashSet<Pair<List<Int>, List<Int>>>()
    for ((_, _, pair) in pairsOf(RfCardEndc.Card(baseRaw))) {
        val (a, c) = pair
        if (shares(a, c)) {
            stock.add(a.resources[0] to c.resources[0])
            stock.add(c.resources[0] to a.resources[0])
        }
    }
    fun tag(c: RfCardEndc.Comp) = "${if (RfDescriptor.tech(c.descriptor.bytes) == 7) "n" else "B"}${c.band} ${c.resources[0][0]}/${c.resources[0][1]}"
    return pairsOf(RfCardEndc.Card(builtRaw))
        .filter { (_, _, pair) -> shares(pair.first, pair.second) && (pair.first.resources[0] to pair.second.resources[0]) !in stock }
        .map { (number, index, pair) -> "$number/$index: ${tag(pair.first)} + ${tag(pair.second)}" }
        .distinct()
        .toList()
}
