package rw.matchstats

import java.nio.file.Files

internal fun ratingIdentityCheck() {
    val directory = Files.createTempDirectory("matchstats-rating-id-check-")
    val keyPath = directory.resolve("room-a").resolve(RatingIdentity.KEY_FILENAME)
    val id = "2a750a71f9af4b83adcf1df40cef65d8"
    val second = "2a750a71f9af4b83adcf1df40cef65d9"
    val identity = RatingIdentity.open(keyPath)
    val firstMatch = checkNotNull(identity.idFor(id))
    check(firstMatch.matches(Regex("rp_[a-f0-9]{32}")))
    check(identity.idFor(second) != firstMatch)
    check(identity.idFor("quest:1") == null)
    check(identity.idFor("") == null)
    check(identity.idFor("00000000-0000-0000-0000-000000000000") == null)

    val sameClientAfterRename = "2A750A71-F9AF-4B83-ADCF-1DF40CEF65D8"
    check(RatingIdentity.open(keyPath).idFor(sameClientAfterRename) == firstMatch)
    check(RatingIdentity.ambiguousClients(listOf(0 to id, 0 to sameClientAfterRename, 1 to second)).isEmpty())
    check(RatingIdentity.ambiguousClients(listOf(0 to id, 1 to sameClientAfterRename, 2 to second)) == setOf(id))

    val otherRoom = Files.createDirectories(directory.resolve("room-b")).resolve(RatingIdentity.KEY_FILENAME)
    Files.copy(keyPath, otherRoom)
    check(RatingIdentity.open(otherRoom).idFor(id) == firstMatch)
    check(RatingIdentity.open(directory.resolve("independent").resolve(RatingIdentity.KEY_FILENAME)).idFor(id) != firstMatch)

    Files.writeString(otherRoom, "broken")
    check(runCatching { RatingIdentity.open(otherRoom) }.isFailure)
    check(Files.readString(otherRoom) == "broken")
    println("PASS Rating identity: stable across restart and nickname changes, room scope, collision handling and invalid keys")
}
