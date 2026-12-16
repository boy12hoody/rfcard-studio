package im.hiroki.rfcardstudio.rfcard

/**
 * The route rows of [builtRaw] (LTE CA, EN-DC and NR-CA tables, contiguous NR carriers one by one) that break the
 * receiver rules every stock row of 137 cards keeps, as "table/row: B1 67/51 + B41 243/243" (qcom-rfcard-efs-override
 * tools/res_audit.py, written apart from the generator):
 *
 * - two bands hold one receiver ([resourceReceivers]) with a pair of resources the base card's own rows never give two
 *   bands (two such rows crash-looped the OnePlus 13's modem, 2026-12-16, trm_rf_alloc.cpp:1696 and
 *   rf_nr5g_scout_cfg.c:1287);
 * - two carriers of one band share some receivers but not all ([RfCardEndc.receiverRelation]);
 * - the carriers of a contiguous NR component share any receiver, or the component has no resource list.
 *
 * Empty for a build that keeps them.
 */
internal fun receiverClashes(baseRaw: ByteArray, builtRaw: ByteArray): List<String> {
    fun tag(c: RfCardEndc.Comp, v: List<Int>) = "${if (RfDescriptor.tech(c.descriptor.bytes) == 7) "n" else "B"}${c.band} ${v[0]}/${v[1]}"
    fun shares(va: List<Int>, vc: List<Int>) = resourceReceivers(va).any { it in resourceReceivers(vc) }

    val stock = HashSet<Pair<List<Int>, List<Int>>>()
    val base = RfCardEndc.Card(baseRaw)
    for (table in base.rows.values) {
        for (row in table) {
            val comps = base.components(row)
            for (i in comps.indices) for (j in i + 1 until comps.size) {
                val a = comps[i]
                val c = comps[j]
                if (a.tech == c.tech && a.band == c.band) continue
                for (va in a.resources) for (vc in c.resources) if (shares(va, vc)) {
                    stock.add(va to vc)
                    stock.add(vc to va)
                }
            }
        }
    }
    val out = LinkedHashSet<String>()
    val built = RfCardEndc.Card(builtRaw)
    for ((number, table) in built.rows) {
        for ((index, row) in table.withIndex()) {
            val comps = built.components(row)
            for (c in comps) {
                if (c.contiguous && c.resources.isEmpty()) out.add("$number/$index: n${c.band} contiguous without a resource list")
                for (i in c.resources.indices) for (j in i + 1 until c.resources.size) {
                    if (shares(c.resources[i], c.resources[j])) out.add("$number/$index: ${tag(c, c.resources[i])} + ${tag(c, c.resources[j])} (contiguous)")
                }
            }
            for (i in comps.indices) for (j in i + 1 until comps.size) {
                val a = comps[i]
                val c = comps[j]
                val same = a.tech == c.tech && a.band == c.band
                for (va in a.resources) for (vc in c.resources) {
                    val broken = if (same) RfCardEndc.receiverRelation(va, vc) == null else shares(va, vc) && (va to vc) !in stock
                    if (broken) out.add("$number/$index: ${tag(a, va)} + ${tag(c, vc)}")
                }
            }
        }
    }
    return out.toList()
}

/**
 * The NR-CA records of [builtRaw] that the modem's search would find no row for ([RfCardNrca.foundRow]), with every
 * band group with UL as PCell, less those of [baseRaw] (stock SUL records have no route at all), as a failure note;
 * null when there are none.
 */
internal fun nrcaProblem(baseRaw: ByteArray, builtRaw: ByteArray): String? {
    fun unserved(raw: ByteArray): Set<String> {
        if (!RfCardNrca.hasNrca(raw)) return emptySet()
        val card = RfCardEndc.Card(raw)
        val rrc = RfCardEndc.Rrc(field(protobufFields(raw), 7).valueBytes, RfCardEndc.NRCA_RRC)
        val out = HashSet<String>()
        for (k in rrc.refs.indices) {
            val bgs = rrc.record(k).first
            val number = mapOf(1 to 68, 2 to 70, 3 to 72, 4 to 74, 5 to 76)[bgs.size] ?: continue
            val table = card.rows[number] ?: emptyList()
            for (pcell in bgs.indices) {
                if (RfCardEndc.bgGet(bgs[pcell], "ul_bw_class") == 0) continue
                if (RfCardNrca.foundRow(table, card.descriptors, card.mappings, bgs, pcell) == null) {
                    out.add("${RfCardEndc.recordExpression(bgs)} with ${RfCardNrca.nrcaName(listOf(bgs[pcell]))} as PCell")
                }
            }
        }
        return out
    }
    val missing = unserved(builtRaw) - unserved(baseRaw)
    return missing.takeIf { it.isNotEmpty() }?.let { "${it.size} NR-CA records find no row: ${it.take(3).joinToString("; ")}" }
}
