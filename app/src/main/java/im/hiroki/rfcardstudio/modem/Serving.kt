package im.hiroki.rfcardstudio.modem

/**
 * What each SIM's data is registered on, by telephony's state: the technology and its bands ("NR 41", "LTE 3"), empty
 * while it is not registered, as [im.hiroki.rfcardstudio.rfcard.FiveGAddBack] compares it before and after a build; and
 * the carriers Android shows for it. No cell identity is taken. A China OnePlus 15 on China Mobile would not come back
 * to n41 with the built-in combos, only to n28 (2026-12-18).
 */
internal object Serving {
    /** [serving]: SIM slot → what its data is on. [carriers]: a line a slot, as much as Android tells of them. */
    class Now(val serving: Map<Int, String>, val carriers: List<String>)

    private val SLOT = Regex("(?m)^ *Phone Id=")
    private val STATE = Regex("mServiceState=(.*)")
    private val REGISTERED = Regex("registrationState=(\\w+)")
    private val TECHNOLOGY = Regex("accessNetworkTechnology=(\\w+)")
    private val BANDS = Regex("mBands ?= ?\\[([0-9, ]*)]")
    private val CARRIER = Regex("mConnectionStatus=(\\w+),mCellBandwidthDownlinkKhz=(\\d+)")
    private val AGGREGATED = Regex("isUsingCarrierAggregation ?= ?(\\w+)")

    /**
     * From `dumpsys telephony.registry`. Of the carriers OPLUS's radio gives the role and the downlink bandwidth of each
     * and nothing else (band 0 on a OnePlus 13), so which bands are aggregated is not seen here.
     */
    fun parse(dump: String): Now {
        val serving = LinkedHashMap<Int, String>()
        val carriers = ArrayList<String>()
        for (part in dump.split(SLOT).drop(1)) {
            val slot = part.lineSequence().first().trim().toIntOrNull() ?: continue
            val state = STATE.find(part)?.groupValues?.get(1).orEmpty()
            val data = state.split("NetworkRegistrationInfo{").drop(1).firstOrNull { "domain=PS" in it && "transportType=WWAN" in it }
            serving[slot] = if (data == null || REGISTERED.find(data)?.groupValues?.get(1) !in setOf("HOME", "ROAMING")) "" else {
                val bands = BANDS.find(data)?.groupValues?.get(1).orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.sorted()
                (listOf(TECHNOLOGY.find(data)?.groupValues?.get(1).orEmpty()) + bands).joinToString(" ")
            }
            val configs = part.lineSequence().firstOrNull { "mPhysicalChannelConfigs=" in it }.orEmpty()
            val shown = CARRIER.findAll(configs).map { "${it.groupValues[1]} ${it.groupValues[2]} kHz" }.toList()
            val aggregated = AGGREGATED.find(state)?.groupValues?.get(1)
            carriers += "SIM ${slot + 1}: " + shown.joinToString(", ").ifEmpty { "none shown" } + (aggregated?.let { "; aggregating $it" } ?: "")
        }
        return Now(serving, carriers)
    }

    /** Nothing in it where telephony's state cannot be read. Blocking. */
    fun read(): Now = runCatching { parse(RootShell.run("dumpsys telephony.registry", 15_000).out) }.getOrDefault(Now(emptyMap(), emptyList()))
}
