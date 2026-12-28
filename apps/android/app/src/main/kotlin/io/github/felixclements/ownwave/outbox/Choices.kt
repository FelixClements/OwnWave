package io.github.felixclements.ownwave.outbox

/** What the user switched on and off that the server does not know yet. It goes over what the server says. */
data class Choices(private val on: Map<Report.Topic, Boolean> = emptyMap()) {
    val isEmpty get() = on.isEmpty()
    val likes get() = of(Report.What.LIKE)
    val bans get() = of(Report.What.BAN)

    /** By station and song. */
    val hides: Map<Pair<String, String>, Boolean>
        get() = on.filterKeys { it.what == Report.What.HIDE }.mapKeys { (topic) -> topic.stationId.orEmpty() to topic.trackId }

    /** Null when the user has not changed it. */
    fun liked(trackId: String) = on[Report.Topic(Report.What.LIKE, trackId, null)]
    fun banned(trackId: String) = on[Report.Topic(Report.What.BAN, trackId, null)]
    fun hidden(stationId: String, trackId: String) = on[Report.Topic(Report.What.HIDE, trackId, stationId)]

    /** These, with [later] ones over them. */
    operator fun plus(later: Choices) = if (isEmpty) later else Choices(on + later.on)

    fun with(topic: Report.Topic, isOn: Boolean) = Choices(on + (topic to isOn))

    private fun of(what: Report.What) = on.filterKeys { it.what == what }.mapKeys { it.key.trackId }

    companion object {
        fun of(entries: List<Entry>, owner: Owner?): Choices {
            val on = HashMap<Report.Topic, Boolean>()
            if (owner != null) for (entry in entries) if (entry.report is Report.Switch && entry.owner == owner) on[entry.report.topic] = entry.report.on
            return Choices(on)
        }
    }
}
