package rw.matchstats

import java.nio.file.Files
import org.json.JSONObject

fun main() {
    rosterGuardCheck()
    analyticsSamplingCheck()
    websiteQueriesCheck()
    uploadQueueCheck()
    ratingIdentityCheck()
    idleObserverCheck()
    val latency = MatchLatency {}
    latency.record("A", 37)
    latency.record("A", 48)
    latency.record("A", 0)
    latency.record("B", 71)
    latency.record("A", 10_000)
    check(latency.summarize("A") == MatchLatency.Summary(42.5, 2, 48, null))
    check(latency.summarize("B") == MatchLatency.Summary(71.0, 1, 71, null))
    check(latency.summarize("missing") == null)
    val twoSpikes = listOf(40, 40, 150, 180, 40, 190, 200, 40, 40, 40)
    for ((index, ping) in twoSpikes.withIndex()) {
        val sampleTime = index * 2_000_000_000L
        latency.record("bursts", ping, sampleTime)
        latency.record("gapped", ping, sampleTime + (if (index >= 6) 6_000_000_000L else 0L))
    }
    check(latency.summarize("bursts") == MatchLatency.Summary(twoSpikes.average(), 10, 200, 2))
    check(latency.summarize("gapped")?.spikeCount == 3)
    listOf(130, 130, 130, 150, 155, 130, 210, 220, 130, 130).forEachIndexed { index, ping ->
        latency.record("high-baseline", ping, index * 2_000_000_000L)
    }
    check(latency.summarize("high-baseline")?.spikeCount == 1)
    repeat(10) { latency.record("steady", 170, it * 2_000_000_000L) }
    check(latency.summarize("steady")?.spikeCount == 0)
    println("PASS latency summaries, valid samples, sustained spikes, gaps and elevated baselines")
    val dir = Files.createTempDirectory("destruction-checks-").resolve("destructions")
    check(UnitWeights.parse("unitType,displayName,killWeight,lossWeight\n\"mod,unit\",\"label\"\"quote\",,2\n").get("mod,unit")!!.first.toInt() == 2)
    val weights = UnitWeights.parse("\uFEFFunitType,killWeight,lossWeight\r\nheavyTank,5,2\r\ntank,0,\r\nbuilder,,1.5\r\nunknown,,\r\n")
    check(weights.get("heavyTank")!!.first.toInt() == 5 && weights.get("heavyTank")!!.second.toInt() == 2)
    check(weights.get("tank")!!.second.toInt() == 0)
    check(weights.get("builder")!!.first.toString() == "1.5" && weights.get("unknown") == null)
    val legacy = UnitWeights.parse("unitType,killWeight,lossWeight\nlandFactory,1.5,1\n")
    check(legacy.get("landFactory",2) == legacy.get("landFactory",1))
    val graded = UnitWeights.parse("unitType,killWeight,lossWeight\nlandFactory,1.5,1\nlandFactoryT2,0,3\n")
    check(graded.get("landFactory") == null && graded.get("landFactory",2)!!.first.signum() == 0)
    check(runCatching { UnitWeights.parse("unitType,killWeight,lossWeight\ntank,-1,\n") }.isFailure)
    check(runCatching { UnitWeights.parse("unitType,killWeight,lossWeight\ntank,NaN,\n") }.isFailure)
    check(runCatching { UnitWeights.parse("unitType,killWeight,lossWeight\ntank,1,\ntank,2,\n") }.isFailure)
    Files.writeString(dir.parent.resolve("单位权重.csv"), "unitType,killWeight,lossWeight\nheavyTank,5,2\ntank,0,\nbuilder,,1.5\n")
    val r = DestructionRecorder(dir) {}
    r.begin(DestructionRecorder::class.java.classLoader, listOf(
        DestructionRecorder.Player(0, "小明", 0, 1), DestructionRecorder.Player(1, "对手", 1, 2),
        DestructionRecorder.Player(2, "队友", 0, 3)))
    fun unit(id: Long, owner: Int, type: String, death: Long = 100) = DestructionRecorder.UnitInfo(id, death, owner, type, type)
    val tank = unit(10, 0, "tank")
    r.record(tank, unit(11, 1, "heavyTank"), 1000)
    r.record(tank, unit(11, 1, "heavyTank"), 1001) // duplicate callback
    r.record(tank, unit(12, 2, "mod\"Unit"), 1100)
    r.record(tank, unit(13, 0, "tank"), 1200)
    r.record(null, unit(14, 1, "builder"), 1300)
    r.record(unit(15, 99, "unknown"), unit(16, 1, "tank"), 1400)
    r.record(tank, unit(11, 1, "heavyTank", 200), 1500) // revived object, new death
    val summary = JSONObject(r.finish())
    check(summary.getInt("events") == 6)
    check(summary.getString("status") == "unavailable") // never claim installed from pure tests
    val rows = Files.list(dir).use { files -> files.toList() }.flatMap { Files.readAllLines(it) }.map { JSONObject(it) }
    check(rows.size == 6 && rows[0].getJSONObject("killer").getString("name") == "小明")
    check(rows.map { it.getString("relation") } == listOf("enemy", "friendly", "self", "unattributed", "unknown", "enemy"))
    check(rows[1].getJSONObject("destroyedUnit").getString("type") == "mod\"Unit")
    check(summary.getJSONArray("counts").getJSONObject(0).getInt("count") == 2)
    val scores = summary.getJSONArray("weightedPlayers")
    check(scores.getJSONObject(0).getBigDecimal("weightedKills").toInt() == 10)
    check(scores.getJSONObject(1).getBigDecimal("weightedLosses").toString() == "5.5")
    check(scores.getJSONObject(2).isNull("weightedLosses"))
    r.record(tank, unit(50, 1, "tank"), 2000)
    check(JSONObject(r.finish()).getInt("events") == 6)
    r.begin(DestructionRecorder::class.java.classLoader, emptyList())
    check(JSONObject(r.finish()).getInt("events") == 0)
    r.begin(DestructionRecorder::class.java.classLoader, listOf(
        DestructionRecorder.Player(0, "选手甲", 0, 1), DestructionRecorder.Player(1, "选手乙", 1, 2),
        DestructionRecorder.Player(2, "空闲", 1, 3)))
    r.record(tank, unit(21, 1, "heavyTank"), 2000)
    r.record(tank, unit(22, 2, "heavyTank"), 2100)
    check(r.observedKillers() == setOf(0))
    val filtered = JSONObject(r.finish(observerSlots = setOf(2)))
    check(filtered.getInt("events") == 1)
    check(filtered.getJSONArray("counts").getJSONObject(0).getInt("victimIndex") == 1)
    check(filtered.getJSONArray("weightedPlayers").length() == 2)
    r.disable()
    engineListenerCheck()
    println("PASS destruction journal: attribution, enemy/friendly/self/unknown, duplicate, revival, escaping, round reset and flush")
}

private fun rosterGuardCheck() {
    val opening = (0..7).map { RosterGuard.Player("%032x".format(it + 1), it, it % 2) }
    check(RosterGuard.initialIssues(opening).isEmpty())
    check(RosterGuard.changeIssue(opening[3].copy(), opening) == null) // same identity after reconnect or rename
    check(RosterGuard.changeIssue(opening[3].copy(index = 9), opening) == "player-slot-changed")
    check(RosterGuard.changeIssue(opening[3].copy(team = 0), opening) == "player-team-changed")
    check(RosterGuard.changeIssue(opening[3].copy(index = 2), opening) == "slot-identity-conflict")
    check(RosterGuard.changeIssue(RosterGuard.Player("ffffffffffffffffffffffffffffffff", 3, 1), opening) == "unrecognized-player")
    check(RosterGuard.changeIssue(opening[3].copy(identity = null), opening) == "unverified-player-identity")
    check("duplicate-start-slot" in RosterGuard.initialIssues(opening.dropLast(1) + opening.last().copy(index = 0)))
    check("duplicate-start-identity" in RosterGuard.initialIssues(opening.dropLast(1) + opening.last().copy(identity = opening[0].identity)))
    check("unverified-start-identity" in RosterGuard.initialIssues(opening.dropLast(1) + opening.last().copy(identity = null)))
    println("PASS roster guard: eight players, reconnect, slot and team changes, replacement, duplicate and unknown identities")
}

private fun idleObserverCheck() {
    val rows = org.json.JSONArray()
    for (i in 0..7) rows.put(JSONObject().put("playerIndex", i).put("activeGameMs", 120_000)
        .put("commands", if (i == 1) 5 else 0))
    val apm = JSONObject().put("status", "observed").put("players", rows).put("countedCommands", 5)
    val zero = IdleObservers.Kills(0, 0, 0)
    val kills = mapOf(
        0 to zero, 1 to zero, 2 to IdleObservers.Kills(1, 0, 0), 3 to IdleObservers.Kills(0, 1, 0),
        4 to IdleObservers.Kills(0, 0, 1), 6 to zero, 7 to zero
    )
    rows.getJSONObject(7).put("activeGameMs", 0)
    check(IdleObservers.classify(apm, kills, setOf(6)) == setOf(0))
    check(IdleObservers.classify(JSONObject("""{"status":"incomplete"}"""), kills, emptySet()).isEmpty())
    check(IdleObservers.classify(JSONObject("""{"status":"unavailable"}"""), kills, emptySet()).isEmpty())
    check(IdleObservers.excludeFromApm(apm, setOf(0)).getJSONArray("players").getJSONObject(0).getInt("playerIndex") == 1)
    check(apm.getInt("countedCommands") == 5)
    println("PASS zero-APM observers: verified zeros only, preserve each kill category, combat attribution and missing data")
}

class AnalyticsTestHost {
    var time = 0L
    var fullReads = 0
    var clockProbes = 0
    var allowClockOnly = true
    var omitSlot: Int? = null
    var duplicateSlot: Int? = null
    var connectionId = "fixture"
    private fun hash() = java.security.MessageDigest.getInstance("SHA-256").digest(connectionId.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    fun suspendMainThreadOperations(action: Runnable) = action.run()
    fun statisticsSnapshot(slots: IntArray): Map<String, Any> {
        if (slots.isEmpty()) {
            clockProbes++
            check(allowClockOnly)
        } else fullReads++
        return mapOf(
            "simulationMs" to time, "tick" to 1,
            "players" to (slots.filter { it != omitSlot } + listOfNotNull(duplicateSlot)).map { mapOf("slot" to it, "connectionHash" to hash(), "values" to listOf(0, 1, 0, 1)) }
        )
    }
}

private fun analyticsSamplingCheck() {
    val host = AnalyticsTestHost()
    val analytics = checkNotNull(MatchAnalytics.open(host, listOf(MatchAnalytics.Participant("p", 0, "fixture"))) {
        when (host.time) {
            3_000L -> null
            else -> host.time / 1000.0
        }
    })
    for (seconds in 0..1799) {
        host.time = seconds * 1000L
        analytics.sample(host) { true }
    }
    val dense = JSONObject(analytics.toJson(false))
    val frames = dense.getJSONArray("frames")
    check(dense.getLong("intervalMs") == 3000L && frames.length() == 600)
    check(host.fullReads == 600 && host.clockProbes == 1799)
    for (i in 0 until frames.length()) check(frames.getJSONObject(i).getLong("timeMs") == i * 3000L)
    check(frames.getJSONObject(0).getJSONArray("credits").getDouble(0) == 0.0)
    check(frames.getJSONObject(1).getJSONArray("credits").isNull(0))
    host.time = 1800000L
    analytics.sample(host, ending = true) { true }
    val compacted = JSONObject(analytics.toJson(false))
    check(compacted.getLong("intervalMs") == 6000L && compacted.getBoolean("hasEndSample"))
    val retained = compacted.getJSONArray("frames")
    check(retained.length() <= 600)
    check(retained.getJSONObject(1).getBoolean("creditsGapBefore"))
    check(!retained.getJSONObject(1).getBoolean("gapBefore"))
    check(retained.getJSONObject(retained.length() - 1).getJSONArray("credits").getDouble(0) == 1800.0)
    check(host.fullReads == 601)

    val legacy = AnalyticsTestHost().apply { allowClockOnly = false }
    val compatible = checkNotNull(MatchAnalytics.open(legacy, listOf(MatchAnalytics.Participant("p", 0, "fixture"))))
    compatible.sample(legacy) { true }
    legacy.time = 1000
    compatible.sample(legacy) { true }
    legacy.time = 2000
    compatible.sample(legacy, ending = true) { true }
    val end = JSONObject(compatible.toJson(false))
    check(legacy.fullReads == 3 && legacy.clockProbes == 1)
    check(end.getBoolean("hasEndSample") && end.getJSONArray("frames").length() == 2)
    check(end.getJSONArray("frames").getJSONObject(1).getLong("timeMs") == 2000L)
    val gaps = AnalyticsTestHost()
    val interrupted = checkNotNull(MatchAnalytics.open(gaps, listOf(MatchAnalytics.Participant("p", 0, "fixture"))))
    interrupted.sample(gaps) { true }
    gaps.time = 9000
    interrupted.sample(gaps) { true }
    val incomplete = JSONObject(interrupted.toJson(false))
    check(incomplete.getJSONObject("captureIssues").getInt("simulation-time-gap") == 1)
    check(incomplete.getJSONObject("captureIssues").getInt("missing-end-sample") == 1)
    val partialHost = AnalyticsTestHost()
    val partial = checkNotNull(MatchAnalytics.open(partialHost, listOf(
        MatchAnalytics.Participant("one", 0, "fixture"), MatchAnalytics.Participant("two", 1, "fixture"))))
    partial.sample(partialHost) { true }
    check(partial.isRosterVerified())
    partialHost.time = 3000
    partialHost.omitSlot = 1
    partial.sample(partialHost, ending = true) { true }
    val missingEndPlayer = JSONObject(partial.toJson(false))
    check(!missingEndPlayer.getBoolean("hasEndSample"))
    check(missingEndPlayer.getString("status") == "partial")
    val replacedHost = AnalyticsTestHost()
    val replaced = checkNotNull(MatchAnalytics.open(replacedHost, listOf(MatchAnalytics.Participant("p", 0, "fixture"))))
    replaced.sample(replacedHost) { true }
    check(replaced.isRosterVerified())
    replacedHost.time = 3000
    replacedHost.connectionId = "other-player"
    replaced.sample(replacedHost) { true }
    check(!replaced.isRosterVerified())
    val duplicateHost = AnalyticsTestHost().apply { duplicateSlot = 0 }
    val duplicate = checkNotNull(MatchAnalytics.open(duplicateHost, listOf(MatchAnalytics.Participant("p", 0, "fixture"))))
    duplicate.sample(duplicateHost) { true }
    check(!duplicate.isRosterVerified())
    println("PASS analytics: 600 full reads out of 1800 polls, fallback, cap, compaction and final frame")
}

private fun websiteQueriesCheck() {
    val rating = MatchStatsWebQuery.LATEST_RATING
    val result = rating.format(JSONObject(
        """{"ok":true,"players":[{"name":"乙","rating":null},{"name":"丙","rating":0.9},
            {"name":"甲","rating":1.184},{"name":"丁","rating":1.184}],"mvp":"甲"}"""
    ))
    check(result == listOf("甲  1.18", "丁  1.18", "丙  0.90", "乙  —", "MVP  甲"))
    check(rating.format(JSONObject("""{"ok":true,"players":[],"mvp":null}""")) == listOf("网站暂无战报。"))
    val ranking = MatchStatsWebQuery.TOP_TEAMS
    val teams = ranking.format(JSONObject(
        """{"ok":true,"teams":[{"name":"丙队","rank":3,"points":61},
            {"name":"甲队","rank":1,"points":80},{"name":"乙队","rank":1,"points":80}]}"""
    ))
    check(teams == listOf("1. 甲队  80 分", "1. 乙队  80 分", "3. 丙队  61 分"))
    check(ranking.format(JSONObject("""{"ok":true,"teams":[]}""")) == listOf("网站暂无上榜战队。"))
    val target = CurrentMessageTarget()
    ServerCompat.sendSystemLines(target, teams)
    check(target.mode == CurrentMessageTarget.Mode.CONFIG_NOTICE)
    check(target.text == teams.joinToString("\n"))
    val legacy = LegacyMessageTarget()
    ServerCompat.sendSystemLines(legacy, teams)
    check(legacy.text == teams.joinToString(" | "))
    println("PASS MatchStats queries: descending Rating, tied team ranks, and ordered single chat packet")
}

class CurrentMessageTarget {
    enum class Mode { DEFAULT, CONFIG_NOTICE }
    var text: String? = null
    var mode: Mode? = null
    fun sendSystemMessage(value: String, layout: Mode) {
        text = value
        mode = layout
    }
}

class LegacyMessageTarget {
    var text: String? = null
    fun sendSystemMessage(value: String) {
        text = value
    }
}

private fun engineListenerCheck() {
    val base = Files.createTempDirectory("kill-listener-engine-")
    val source = mapOf(
        "com/corrodinggames/rts/game/units/am.java" to """
            package com.corrodinggames.rts.game.units;
            public class am {
                public long eh,bW=100; public boolean bV; public Owner bX; private Type type;
                public am(long id,int owner,String name,boolean dead){eh=id;bX=new Owner(owner);type=new Type(name);bV=dead;}
                public Type r(){return type;}
                public static class Owner {public int k;public Owner(int id){k=id;}}
                public static class Type {private String name; public Type(String n){name=n;}public String i(){return name;}public String e(){return name;}}
            }
        """.trimIndent(),
        "com/corrodinggames/rts/game/units/d/m.java" to """
            package com.corrodinggames.rts.game.units.d;
            import com.corrodinggames.rts.game.units.am;
            public class m extends am {
                private boolean g;
                public m(long id,int owner,boolean upgraded){super(id,owner,"landFactory",true);g=upgraded;}
                public int V(){return g?2:1;}
            }
        """.trimIndent(),
        "com/corrodinggames/rts/game/units/d/a.java" to """
            package com.corrodinggames.rts.game.units.d;
            import com.corrodinggames.rts.game.units.am;
            public class a extends am {
                private int f;
                public a(long id,int owner,int level){super(id,owner,"airFactory",true);f=level;}
                public int V(){return f;}
            }
        """.trimIndent(),
        "com/corrodinggames/rts/gameFramework/l.java" to """
            package com.corrodinggames.rts.gameFramework;
            public class l { public int by=1234;private static final l instance=new l();public static l B(){return instance;} }
        """.trimIndent(),
        "com/corrodinggames/rts/game/units/ar.java" to """
            package com.corrodinggames.rts.game.units;
            public class ar {public static java.util.ArrayList<am.Type> ae=new java.util.ArrayList<>();
                static {ae.add(new am.Type("tank"));ae.add(new am.Type("custom_test"));
                        ae.add(new am.Type("landFactory"));ae.add(new am.Type("airFactory"));}}
        """.trimIndent(),
        "com/corrodinggames/rts/gameFramework/bg.java" to """
            package com.corrodinggames.rts.gameFramework;
            import com.corrodinggames.rts.game.units.am;
            public class bg { public int originalCalls; public void a(am killer,am victim,float damage) throws Throwable {
                net.rwhps.asm.api.listener.RedirectionListenerApi.invoke(this,
                    "Lcom/corrodinggames/rts/gameFramework/bg;a(Lcom/corrodinggames/rts/game/units/am;Lcom/corrodinggames/rts/game/units/am;F)VLS", killer,victim,damage);
                originalCalls++;
            } }
        """.trimIndent())
    val paths = source.map { (p, text) -> base.resolve(p).also { Files.createDirectories(it.parent); Files.writeString(it, text) }.toString() }
    check(javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "11", "-cp", System.getProperty("java.class.path"), "-d", base.toString(), *paths.toTypedArray()) == 0)
    val recorder = DestructionRecorder(base.resolve("journal")) {}
    recorder.install()
    val loader = object : ClassLoader(DestructionRecorder::class.java.classLoader) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (!name.startsWith("com.corrodinggames.")) return super.loadClass(name, resolve)
            synchronized(getClassLoadingLock(name)) {
                val cls = findLoadedClass(name) ?: Files.readAllBytes(base.resolve(name.replace('.', '/') + ".class")).let { defineClass(name, it, 0, it.size) }
                if (resolve) resolveClass(cls)
                return cls
            }
        }
    }
    Files.writeString(base.resolve("单位权重.csv"),
        "unitType,killWeight,lossWeight\nheavyTank,5,5\nlandFactory,1,2\nlandFactoryT2,3,4\nairFactory,1,2\nairFactoryT2,5,6\n")
    recorder.begin(loader, listOf(DestructionRecorder.Player(0,"攻方",0,1), DestructionRecorder.Player(1,"守方",1,2)))
    val unit = loader.loadClass("com.corrodinggames.rts.game.units.am")
    val catalogDir = base.resolve("catalog")
    UnitCatalog.write(catalogDir, UnitCatalog.capture(loader))
    val weightFile = base.resolve("catalog/单位权重.csv")
    val export = Files.readString(weightFile)
    check(listOf("custom_test","landFactoryT2","airFactoryT2").all(export::contains))
    Files.writeString(weightFile,"user-edit-do-not-overwrite")
    val catalogFile = catalogDir.resolve("unit-catalog.csv")
    val unchangedAt = java.nio.file.attribute.FileTime.fromMillis(1600000000000)
    Files.setLastModifiedTime(catalogFile, unchangedAt)
    UnitCatalog.write(catalogDir, UnitCatalog.capture(loader))
    check(Files.getLastModifiedTime(catalogFile) == unchangedAt)
    check(Files.readString(weightFile) == "user-edit-do-not-overwrite")
    val ctor = unit.getConstructor(Long::class.javaPrimitiveType,Int::class.javaPrimitiveType,String::class.java,Boolean::class.javaPrimitiveType)
    val killer = ctor.newInstance(10L,0,"tank",false)
    val victim = ctor.newInstance(11L,1,"heavyTank",false)
    val cls = loader.loadClass("com.corrodinggames.rts.gameFramework.bg");val instance = cls.getConstructor().newInstance()
    val method = cls.getMethod("a",unit,unit,Float::class.javaPrimitiveType)
    method.invoke(instance,killer,victim,10f) // damage, not a kill
    unit.getField("bV").set(victim,true)
    method.invoke(instance,killer,victim,10f)
    method.invoke(instance,killer,victim,10f) // duplicate
    val land = loader.loadClass("com.corrodinggames.rts.game.units.d.m")
        .getConstructor(Long::class.javaPrimitiveType,Int::class.javaPrimitiveType,Boolean::class.javaPrimitiveType)
    val air = loader.loadClass("com.corrodinggames.rts.game.units.d.a")
        .getConstructor(Long::class.javaPrimitiveType,Int::class.javaPrimitiveType,Int::class.javaPrimitiveType)
    for (factory in listOf(land.newInstance(12L,1,false),land.newInstance(13L,1,true),
        air.newInstance(14L,1,1),air.newInstance(15L,1,2))) {
        method.invoke(instance,killer,factory,10f)
    }
    check(cls.getField("originalCalls").getInt(instance) == 7) // simulation body retained
    val result = JSONObject(recorder.finish())
    check(result.getInt("events") == 5 && result.getInt("readFailures") == 0)
    check(result.getString("status") == "observed-unverified")
    val events = Files.readAllLines(base.resolve("journal").resolve(result.getString("journal").substringAfter('/'))).map { JSONObject(it) }
    val event = events.first()
    check(event.getLong("gameTimeMs") == 1234L)
    check(event.getJSONObject("destroyedUnit").getString("type") == "heavyTank")
    check(event.getJSONObject("killer").getString("name") == "攻方")
    val factoryEvents = events.drop(1)
    val targets = factoryEvents.map { it.getJSONObject("destroyedUnit") }
    check(targets.map { it.getString("type") } == listOf("landFactory","landFactory","airFactory","airFactory"))
    check(targets.map { it.getInt("level") } == listOf(1,2,1,2))
    check(targets.map { it.getString("weightKey") } == listOf("landFactory","landFactoryT2","airFactory","airFactoryT2"))
    check(factoryEvents.map { it.getInt("killWeight") } == listOf(1,3,1,5))
    check(factoryEvents.map { it.getInt("lossWeight") } == listOf(2,4,2,6))
    check(result.getJSONArray("counts").length() == 5)
    val scores = result.getJSONArray("weightedPlayers")
    check(scores.getJSONObject(0).getInt("weightedKills") == 15)
    check(scores.getJSONObject(1).getInt("weightedLosses") == 19)
    recorder.disable()
    println("PASS SDK listener dispatch with isolated engine fixtures: callback, original body retained, nonlethal excluded, dedup and classloader attribution; no real CNKD transform")
}
