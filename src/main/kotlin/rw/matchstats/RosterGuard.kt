package rw.matchstats

/** Validates immutable opening identities and engine slots without exposing device identifiers. */
internal object RosterGuard {
    data class Player(val identity: String?, val index: Int, val team: Int)

    fun initialIssues(players: List<Player>): Set<String> = buildSet {
        if (players.isEmpty()) add("empty-start-roster")
        if (players.any { it.identity == null }) add("unverified-start-identity")
        if (players.any { it.index < 0 || it.team < 0 }) add("invalid-start-slot-or-team")
        if (players.map { it.index }.distinct().size != players.size) add("duplicate-start-slot")
        val ids = players.mapNotNull { it.identity }
        if (ids.distinct().size != ids.size) add("duplicate-start-identity")
    }

    fun changeIssue(player: Player, opening: List<Player>): String? {
        val id = player.identity ?: return "unverified-player-identity"
        val original = opening.singleOrNull { it.identity == id } ?: return "unrecognized-player"
        if (opening.any { it.identity != id && it.index == player.index }) return "slot-identity-conflict"
        if (original.index != player.index) return "player-slot-changed"
        if (original.team != player.team) return "player-team-changed"
        return null
    }
}
