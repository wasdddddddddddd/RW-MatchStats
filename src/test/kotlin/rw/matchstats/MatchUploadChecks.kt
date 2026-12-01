package rw.matchstats

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal fun uploadQueueCheck() {
    val directory = Files.createTempDirectory("matchstats-upload-check-")
    val sourceReplay = directory.resolve("test.replay")
    val archive = directory.resolve("matchstats")
    val replayText = "synthetic-replay-content"
    val statsText = """{"mapName":"Test","timestamp":123,"players":[]}"""
    Files.writeString(sourceReplay, replayText)
    val logs = CopyOnWriteArrayList<String>()
    val requests = CopyOnWriteArrayList<String>()
    val status = AtomicInteger(504)
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/api/matchstats") { exchange ->
        exchange.use {
            check(exchange.requestHeaders.getFirst("Authorization") == "Bearer local-test-fixture")
            requests.add(exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
            val code = status.get()
            val json = if (code == 200) """{"ok":true,"dup":true,"matchStats":{"id":"ms123","replayId":"rp123"}}"""
            else if (code == 201) """{"ok":true,"matchStats":{"id":"ms456","replayId":null}}""" else "{}"
            val body = json.toByteArray()
            exchange.sendResponseHeaders(code, body.size.toLong())
            exchange.responseBody.write(body)
        }
    }
    server.start()
    try {
        val transport = MatchUploadTransport("http://127.0.0.1:${server.address.port}", "local-test-fixture")
        var clock = 1_000L
        var replayPickerCalls = 0
        fun queue() = MatchUploadQueue(archive, { _, _, _ ->
            replayPickerCalls++
            ReplayCandidate.read(sourceReplay)
        }, transport::upload, logs::add, { clock })

        val before = queue()
        before.save("first.json", statsText, 100, 1000)
        before.processNext()
        check(before.status().contains("待上传 1"))
        check(before.status().contains("HTTP 504"))
        check(requests.size == 1)
        check(replayPickerCalls == 1)
        Files.delete(sourceReplay)
        Files.delete(archive.resolve("first.json"))

        val after = queue()
        after.processNext()
        check(requests.size == 1) // delay persisted across process restart
        status.set(200)
        clock += 15_000
        after.processNext()
        check(requests.size == 2)
        check(requests.all { statsText in it && replayText in it })
        check(replayPickerCalls == 1)
        check(Files.readString(archive.resolve("first.json")) == statsText)
        check(after.status().contains("已入库 1"))
        queue().processNext()
        check(requests.size == 2) // receipt prevents re-upload even after restart

        val fresh = queue()
        status.set(401)
        fresh.save("second.json", """{"mapName":"Second"}""", 101, 1000)
        fresh.processNext()
        check(fresh.status().contains("需人工处理 1") && fresh.status().contains("HTTP 401"))
        clock += 60_000
        fresh.processNext()
        check(requests.size == 3)
        status.set(201)
        fresh.start()
        try {
            check(fresh.retry())
            val stopAt = System.nanoTime() + 7_000_000_000L
            while (!fresh.status().contains("已入库 2") && System.nanoTime() < stopAt) Thread.sleep(50)
            check(fresh.status().contains("已入库 2"))
            check(requests.size == 4)
        } finally { fresh.close() }

        // An HTTP success that confirms only the stats must leave the local replay available.
        Files.writeString(sourceReplay, replayText)
        val unlinked = queue()
        unlinked.save("third.json", """{"mapName":"Third"}""", 102, 1000)
        unlinked.processNext()
        check(unlinked.status().contains("回放未绑定"))
        check(filesIn(archive.resolve("outbox/jobs")).any { Files.isRegularFile(it.resolve("replay.bin")) })
        println("PASS MatchStats upload: 504, restart, exact replay retry, dedup receipt, blocked auth, manual retry and missing replay receipt")
    } finally { server.stop(0) }
}
