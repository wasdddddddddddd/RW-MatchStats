package rw.matchstats

import net.rwhps.server.game.event.EventManage
import net.rwhps.server.game.event.core.EventListenerHost
import net.rwhps.server.game.event.game.PlayerJoinEvent
import net.rwhps.server.game.event.game.PlayerLeaveEvent
import net.rwhps.server.game.event.game.ServerGameStartEvent
import net.rwhps.server.game.player.PlayerHess
import net.rwhps.server.plugin.Plugin
import net.rwhps.server.util.annotations.core.EventListenerHandler
import net.rwhps.server.util.game.command.CommandHandler
import net.rwhps.server.util.log.Log
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * MatchStats 战绩统计插件
 *
 * 每局结束时记录该局的参赛选手、游戏时长、开始时间、地图、获胜方，
 * 以及每位选手的基础击杀/损失原始数据（不做 MVP 评分）。
 *
 * 队伍编号规范化：游戏返回的原始队伍号（team）不保证从 0 起连续，
 * 为避免前端出现无法映射的"其他队伍"，本插件把当局出现的每一支队伍
 * 按下标重编号为 0 起始（0=TEAM A、1=TEAM B、2=TEAM C…）。
 * 观赛者和确认全局零操作、零击杀的选手单独记入 observers。
 * 结果以 JSON 落盘到 data/matchstats/ 目录，供网站/排名系统读取。
 */
class MatchStatsPlugin : Plugin() {

    init {
        Log.clog("[MatchStats] 插件已加载，MatchStatsPlugin 初始化完成")
    }

    @Volatile
    private var running = false

    @Volatile
    private var recorded = false

    @Volatile
    private var gameStartTimeMs: Long = 0

    private val recordPolicyLock = Any()
    private var bypassMinimum = false

    private data class ParticipantEntry(val player: PlayerHess, val name: String, val team: Int, val position: Int, val engineIndex: Int)
    private val destructionRecorder = DestructionRecorder(Paths.get("data/matchstats/destructions")) { Log.clog("[MatchStats] $it") }
    private val damageRecorder = DamageRecorder { Log.clog("[MatchStats] $it") }
    private val commandApm = CommandApm { Log.clog("[MatchStats] $it") }
    private val creditLedger = CreditLedger { Log.clog("[MatchStats] $it") }
    override fun onEnable() {
        destructionRecorder.install()
        damageRecorder.install()
        commandApm.install()
        creditLedger.install()
        if (uploadTransport != null) uploadQueue.start()
    }

    override fun onDisable() {
        running = false
        uploadQueue.close()
        creditLedger.clear()
        commandApm.clear()
        damageRecorder.clear()
        destructionRecorder.disable()
    }

    private val rosterLock = Any()
    private val participantHistory = LinkedHashMap<String, ParticipantEntry>()
    private val observerHistory = LinkedHashMap<String, ObserverStat>()
    private val ambiguousRatingClients = HashSet<String>()
    private var rosterFrozen = false
    private val rosterIssues = linkedSetOf<String>()
    private val ratingIdentity by lazy {
        runCatching { RatingIdentity.open(Paths.get(REPORT_DIR, RatingIdentity.KEY_FILENAME)) }
            .onFailure { Log.error("[MatchStats] Rating 档案密钥无法使用，本次运行继续记录战报") }
            .getOrNull()
    }

    /** 本局内玩家通过 .re / .report 提交的举报记录（含自由补充文本），对局结束随战绩一起落盘 */
    private val pendingReports = java.util.Collections.synchronizedList(mutableListOf<ReportEntry>())

    /** config.env 读取的推送配置；null = 未配置，只落盘不推送 */
    @Volatile
    private var apiBase: String? = null
    @Volatile
    private var pushToken: String? = null
    @Volatile
    private var replayToleranceSec = 180L
    private val websiteQueriesInFlight = ConcurrentHashMap.newKeySet<MatchStatsWebQuery>()
    private data class CachedReply(val fetchedAt: Long, val lines: List<String>)
    private val websiteReplies = ConcurrentHashMap<MatchStatsWebQuery, CachedReply>()

    private val uploadTransport: MatchUploadTransport?
    private val uploadQueue: MatchUploadQueue

    init {
        loadPushConfig()
        val base = apiBase
        val token = pushToken
        uploadTransport = if (base != null && token != null) {
            runCatching { MatchUploadTransport(base, token) }
                .onFailure { Log.error("[MatchStats] 网站上传地址无效，战报仅本地保存") }.getOrNull()
        } else null
        val replayPicker = MatchReplayPicker(Paths.get(PUSH_REPLAY_DIR), replayToleranceSec)
        uploadQueue = MatchUploadQueue(Paths.get(REPORT_DIR), replayPicker::find,
            { stats, replay, name -> checkNotNull(uploadTransport).upload(stats, replay, name) },
            { Log.clog("[MatchStats] $it") })
    }

    override fun registerEvents(manage: EventManage) {
        Log.clog("[MatchStats] registerEvents 被调用")

        manage.registerListener(object : EventListenerHost {
            @EventListenerHandler
            fun onGameStart(e: ServerGameStartEvent) {
                val matchStartMs = synchronized(recordPolicyLock) {
                    if (running) return
                    recorded = false
                    bypassMinimum = false
                    gameStartTimeMs = System.currentTimeMillis()
                    running = true
                    gameStartTimeMs
                }
                val startSettings = MatchStartSettings.capture(e.gameModule)
                var humanOnly = true
                synchronized(rosterLock) {
                    participantHistory.clear()
                    observerHistory.clear()
                    ambiguousRatingClients.clear()
                    rosterFrozen = false
                    rosterIssues.clear()
                    val players = mutableListOf<PlayerHess>()
                    e.gameModule.room.playerManage.playerGroup.eachAll { players.add(it) }
                    humanOnly = players.none { it.isAi && it.team >= 0 }
                    rememberPlayers(players)
                    val human = players.filter { !it.isAi && it.team >= 0 }
                    rosterIssues.addAll(RosterGuard.initialIssues(human.map {
                        RosterGuard.Player(RatingIdentity.normalizeClientId(it.connectHexID), it.index, it.team)
                    }))
                    rosterFrozen = true
                    if (rosterIssues.isNotEmpty()) Log.clog("[MatchStats] 开局名单待核对：${rosterIssues.joinToString()}")
                }
                val startingPlayers = synchronized(rosterLock) { LinkedHashMap(participantHistory) }
                val roster = startingPlayers.values.toList()
                val engineLoader = DestructionRecorder.engineLoader(roster.map { it.player.playerPrivateData }, e.gameModule.useClassLoader)
                val initialRoster = damageRoster(startingPlayers)
                damageRecorder.begin(engineLoader, initialRoster)
                commandApm.begin(engineLoader, if (humanOnly) initialRoster else emptyList())
                val startCredits = if (startSettings == "null") null else org.json.JSONObject(startSettings).optInt("startingCredits", -1)
                creditLedger.begin(engineLoader, if (humanOnly) initialRoster else emptyList(), startCredits)
                destructionRecorder.begin(engineLoader, roster.map { entry -> DestructionRecorder.Player(
                    entry.engineIndex, entry.name, entry.team, entry.position) })
                Log.clog("[MatchStats] 游戏开始，开始记录本局数据")

                val gameModule = e.gameModule
                val latency = MatchLatency { Log.clog("[MatchStats] $it") }
                val analytics = MatchAnalytics.open(gameModule.gameHessData, roster.map { entry ->
                    MatchAnalytics.Participant(participantId(entry.player), entry.player.index, entry.player.connectHexID)
                }, CreditLedger.balanceReader(engineLoader))
                Log.clog("[MatchStats] 原生经济/军力曲线：${if (analytics != null) "已启用" else "未启用（核心未提供原生读数或没有可验证的选手）"}")

                // 轮询胜负
                Thread {
                    try {
                        creditLedger.sample(gameModule.gameFunction) { running && gameStartTimeMs == matchStartMs }
                        exportUnitCatalog(gameModule.gameFunction, engineLoader) {
                            running && gameStartTimeMs == matchStartMs
                        }
                        var lastRegularSampleNs = System.nanoTime()
                        while (running) {
                            Thread.sleep(POLL_INTERVAL_MS)
                            if (!running) break

                            val room = gameModule.room ?: continue
                            val playerGroup = room.playerManage.playerGroup

                            // Keep every human who ever occupied a playing team, including
                            // people who disconnect before the result is sampled.
                            val players = mutableListOf<PlayerHess>()
                            playerGroup.eachAll { players.add(it) }
                            humanOnly = humanOnly && players.none { it.isAi && it.team >= 0 }
                            rememberPlayers(players)

                            val overData = gameModule.gameHessData.getGameOverData()
                            if (overData == null) {
                                if (!room.isStartGame) {
                                    synchronized(recordPolicyLock) {
                                        if (gameStartTimeMs == matchStartMs) {
                                            running = false
                                            bypassMinimum = false
                                            drainReports()
                                            commandApm.clear()
                                            creditLedger.clear()
                                            damageRecorder.clear()
                                            destructionRecorder.disable()
                                            Log.clog("[MatchStats] 对局已提前返回房间，本局采集结束，等待下一局")
                                        }
                                    }
                                    break
                                }
                                analytics?.sample(gameModule.gameFunction) {
                                    running && gameStartTimeMs == matchStartMs && room.isStartGame
                                }
                                val now = System.nanoTime()
                                if (now - lastRegularSampleNs >= REGULAR_SAMPLE_INTERVAL_NS) {
                                    lastRegularSampleNs = now
                                    players.forEach { player -> latency.sample(participantId(player), player) }
                                    commandApm.sample(gameModule.gameFunction) { running && gameStartTimeMs == matchStartMs && room.isStartGame }
                                    creditLedger.sample(gameModule.gameFunction) { running && gameStartTimeMs == matchStartMs && room.isStartGame }
                                }
                                continue
                            }

                            // Last winning player team 信号：gameOverData 非 null 即游戏结束
                            if (!recorded) {
                                val forced = synchronized(recordPolicyLock) {
                                    recorded = true
                                    bypassMinimum
                                }
                                val durationMs = System.currentTimeMillis() - matchStartMs
                                val shouldRecord = forced || durationMs >= MIN_RECORD_DURATION_MS
                                if (shouldRecord) {
                                    analytics?.sample(gameModule.gameFunction, ending = true) {
                                        running && gameStartTimeMs == matchStartMs
                                    }
                                    repeat(2) {
                                        if (analytics != null && !analytics.hasValidEnd() && running && gameStartTimeMs == matchStartMs) {
                                            Thread.sleep(100)
                                            analytics.sample(gameModule.gameFunction, ending = true) {
                                                running && gameStartTimeMs == matchStartMs
                                            }
                                        }
                                    }
                                    commandApm.sample(gameModule.gameFunction, end = true) { running && gameStartTimeMs == matchStartMs }
                                    creditLedger.sample(gameModule.gameFunction, end = true) { running && gameStartTimeMs == matchStartMs }
                                }
                                Log.clog("[MatchStats] 检测到本局结束，开始采集数据")

                                val (snapshot, issues) = synchronized(rosterLock) {
                                    Triple(LinkedHashMap(participantHistory), observerHistory.values.toList(),
                                        ambiguousRatingClients.toSet()) to rosterIssues.toSet()
                                }
                                val (participants, observers, ambiguousClients) = snapshot
                                val completedRoster = damageRoster(participants)
                                val startingRoster = damageRoster(startingPlayers)
                                val uniqueStartingSlots = startingRoster.map { it.index }.toSet().size == startingRoster.size
                                val uniqueEndingSlots = completedRoster.map { it.index }.toSet().size == completedRoster.size
                                val verifiedEngineRoster = analytics?.isRosterVerified() == true
                                val stableRoster = issues.isEmpty() && uniqueStartingSlots && uniqueEndingSlots &&
                                    verifiedEngineRoster && startingRoster.toSet() == completedRoster.toSet()
                                if (!verifiedEngineRoster) Log.clog("[MatchStats] 引擎席位身份未全部确认或发生变化；本局不计算关联评分")
                                if (!uniqueStartingSlots || !uniqueEndingSlots) {
                                    Log.clog("[MatchStats] 名单席位重复：开局重复=${!uniqueStartingSlots}，结算重复=${!uniqueEndingSlots}；本局关联评分数据不可用")
                                }
                                val apm = commandApm.finish(humanOnly && stableRoster && shouldRecord)
                                val refreshedKills = refreshPlayerResults(gameModule.gameFunction, participants.values) {
                                    running && gameStartTimeMs == matchStartMs
                                }
                                val observerSlots = IdleObservers.classify(apm, refreshedKills, destructionRecorder.observedKillers())
                                val playing = participants.filterValues { it.engineIndex !in observerSlots }
                                val reportObservers = observers + participants.values.filter { it.engineIndex in observerSlots }.map {
                                    ObserverStat(it.name, -3, it.position)
                                }
                                val rawTeams = playing.values.map { it.team }.distinct().sorted()
                                val damageStats = damageRecorder.finish(completedRoster, observerSlots).let { raw ->
                                    if (stableRoster) raw else org.json.JSONObject(raw).put("status", "incomplete")
                                        .put("rosterMismatch", true).toString()
                                }
                                // Validate capture against the original roster and export only actual competitors.
                                val destructionStats = destructionRecorder.finish(humanOnly && stableRoster && rawTeams.size == 2, observerSlots)
                                    .let { raw ->
                                        if (stableRoster) raw else org.json.JSONObject(raw)
                                            .put("status", "incomplete")
                                            .put("rosterMismatch", true)
                                            .put("rosterIssues", org.json.JSONArray(issues.toList()))
                                            .put("engineRosterVerified", verifiedEngineRoster)
                                            .toString()
                                    }
                                val economy = creditLedger.finish(humanOnly && stableRoster && shouldRecord, observerSlots)
                                IdleObservers.excludeFromApm(apm, observerSlots)
                                // 获胜方名字集合（来自 gameOverData，即 Last winning player team 信号）
                                val winners = mutableSetOf<String>()
                                overData.winPlayerList.eachAll { winners.add(it) }
                                if (observerSlots.isNotEmpty()) winners.retainAll(playing.values.map { it.name }.toSet())

                                // 地图名
                                val mapName = room.maps.mapName

                                // 参赛队伍重编号：0 起始映射（无论游戏原始基数是多少）
                                // 例如原始 [0,2] -> [0,1]（TEAM A、TEAM B）；原始 [1,2] -> [0,1]
                                val teamIndex = rawTeams.withIndex().associate { (newIdx, rawTeam) -> rawTeam to newIdx }

                                // 选手数据（队伍号已规范化，record 原始队伍号用于核对）
                                val identity = if (shouldRecord) ratingIdentity else null
                                val usedMoreThanOnce = RatingIdentity.ambiguousClients(
                                    participants.keys.mapIndexed { index, clientId -> index to clientId }
                                )
                                val playerStats = playing.map { (id, entry) ->
                                    val p = entry.player
                                    val ping = latency.summarize(id)
                                    newTeam(entry.team, teamIndex).let { newTeamNum ->
                                        PlayerStat(
                                            name = entry.name,
                                            team = newTeamNum,
                                            teamLabel = teamLabel(newTeamNum),
                                            rawTeam = entry.team,
                                            position = entry.position,
                                            survive = p.survive,
                                            isWinner = winners.contains(entry.name),
                                            unitsKilled = p.unitsKilled,
                                            unitsLost = p.unitsLost,
                                            experimentalsKilled = p.experimentalsKilled,
                                            experimentalsLost = p.experimentalsLost,
                                            buildingsKilled = p.buildingsKilled,
                                            buildingsLost = p.buildingsLost,
                                            averagePingMs = ping?.averageMs,
                                            pingSamples = ping?.sampleCount ?: 0,
                                            peakPingMs = ping?.peakMs,
                                            pingSpikeCount = ping?.spikeCount,
                                            engineSlot = analytics?.slotFor(id),
                                            enginePlayerIndex = entry.engineIndex,
                                            ratingPlayerId = RatingIdentity.normalizeClientId(id)
                                                ?.takeUnless { it in ambiguousClients || it in usedMoreThanOnce }
                                                ?.let { identity?.idFor(it) }
                                        )
                                    }
                                }

                                // 观赛者名单（独立记录，便于查询本局观战了谁）
                                // 本局使用暂停的队伍（PauseCmd 写入的发起者文件；无则为 null，本局未使用暂停）
                                val pauseTeam = readPauseTeam(playing.values.toList(), teamIndex)
                                val reports = drainReports()

                                if (shouldRecord) {
                                    val matchResult = MatchResult(
                                        timestamp = matchStartMs + durationMs,
                                        startTime = matchStartMs,
                                        durationMs = durationMs,
                                        mapName = mapName,
                                        playerCount = playerStats.size,
                                        winners = winners.toList(),
                                        pauseTeam = pauseTeam,
                                        players = playerStats,
                                        observers = reportObservers,
                                        reports = reports,
                                        recordMinimumBypassed = forced && durationMs < MIN_RECORD_DURATION_MS,
                                        destructionStats = destructionStats,
                                        damageStats = damageStats,
                                        commandApm = apm.toString(),
                                        resourceConversion = economy.toString(),
                                        startSettings = startSettings,
                                        matchAnalytics = analytics?.toJson(!stableRoster || playerStats.any { it.engineSlot == null }, observerSlots) ?: "null"
                                    )

                                    if (saveMatchResult(matchResult)) {
                                        Log.clog("[MatchStats] 本局数据已记录，参赛 ${playerStats.size} 名，观赛 ${reportObservers.size} 名（其中零操作零击杀 ${observerSlots.size} 名）")
                                    }
                                } else {
                                    Log.clog("[MatchStats] 对局时长 ${durationMs}ms 不足 ${MIN_RECORD_DURATION_MS}ms，不保存战绩")
                                }
                                break
                            }
                        }
                    } catch (iex: InterruptedException) {
                        // 正常退出
                    } catch (ex: Exception) {
                        Log.error("[MatchStats] 统计线程异常", ex)
                    } finally {
                        synchronized(recordPolicyLock) {
                            if (gameStartTimeMs == matchStartMs) running = false
                        }
                    }
                }.apply {
                    isDaemon = true
                    name = "MatchStats-Collector"
                    start()
                }
            }

            @EventListenerHandler
            fun onPlayerJoin(e: PlayerJoinEvent) {
                if (running) rememberPlayer(e.player)
            }

            @EventListenerHandler
            fun onPlayerLeave(e: PlayerLeaveEvent) {
                // A leave event can be dispatched after the host has reset the mutable
                // player index. The opening roster already retains this participant.
                if (running) Log.clog("[MatchStats] 选手离线，保留已确认的开局名单")
            }
        })
    }

    /**
     * 注册 .re / .report 举报命令（静默命令：命中即被命令系统消费，不会作为聊天广播给全房）。
     * 参数为可变长自由文本，可只输入 .re 或 .report 不带说明。
     */
    override fun registerServerClientCommands(handler: CommandHandler) {
        val runner = CommandHandler.CommandRunner<PlayerHess> { args: Array<String>?, player: PlayerHess ->
            handleReportCommand(args, player)
        }
        handler.register("report", "[内容...]", "举报本局，可附加说明（如: .report 8号疑似开挂）", runner)
        handler.register("re", "[内容...]", "举报本局（如: .re 4号疑似透视）", runner)
        handler.register("rating", "查看网站最新战报的 Rating 和 MVP") { _: Array<String>?, player: PlayerHess? ->
            if (player != null) queryWebsite(player, MatchStatsWebQuery.LATEST_RATING)
        }
        handler.register("top10", "查看网站比赛积分榜前十") { _: Array<String>?, player: PlayerHess? ->
            if (player != null) queryWebsite(player, MatchStatsWebQuery.TOP_TEAMS)
        }
        handler.register("savematch", "#房主允许当前局不足两分钟也保存战报") { _: Array<String>?, player: PlayerHess? ->
            if (player == null) return@register
            val reply = synchronized(recordPolicyLock) {
                when {
                    !player.isAdmin -> "只有房主可以使用 .savematch。"
                    !running || recorded -> "请在对局进行中、结算前输入 .savematch。"
                    else -> {
                        bypassMinimum = true
                        if (uploadTransport == null) "本局已设为强制记录。当前未配置网站推送，结算后仅保存本地。"
                        else "本局已设为强制记录。即使不足两分钟，结算后也会保存并尝试上传。"
                    }
                }
            }
            ServerCompat.sendSystemMessage(player, "[MatchStats] $reply")
        }
        Log.clog("[MatchStats] 已注册 .re / .report、.savematch、.rating 和 .top10 命令")
    }

    override fun registerServerCommands(handler: CommandHandler) {
        handler.register("matchupload", "[status|retry]", "查看战报上传状态或立即重试") { args: Array<String>?, _: Any? ->
            when (args?.firstOrNull()?.lowercase(Locale.ROOT) ?: "status") {
                "status" -> {
                    val mode = if (uploadTransport == null) "上传未配置" else "上传已启用"
                    val status = runCatching { uploadQueue.status() }.getOrElse { "无法读取本地上传队列" }
                    Log.clog("[MatchStats] $mode · $status")
                }
                "retry" -> if (uploadQueue.retry()) Log.clog("[MatchStats] 正在重新排队待处理战报")
                    else Log.clog("[MatchStats] 上传未启用")
                else -> Log.clog("[MatchStats] 用法：matchupload status 或 matchupload retry")
            }
        }
    }

    private fun queryWebsite(player: PlayerHess, query: MatchStatsWebQuery) {
        fun reply(lines: List<String>) {
            if (lines.size == 1) ServerCompat.sendSystemMessage(player, "[${query.label}] ${lines.single()}")
            else ServerCompat.sendSystemLines(player, listOf("[${query.label}]") + lines)
        }
        val base = apiBase
        if (base.isNullOrBlank()) {
            reply(listOf("服务器尚未配置网站地址。"))
            return
        }
        val cached = websiteReplies[query]?.takeIf { System.nanoTime() - it.fetchedAt < 5_000_000_000L }
        if (cached != null) {
            reply(cached.lines)
            return
        }
        if (!websiteQueriesInFlight.add(query)) {
            reply(listOf("查询中，请稍后重试。"))
            return
        }
        Thread({
            try {
                val lines = query.fetch(base)
                websiteReplies[query] = CachedReply(System.nanoTime(), lines)
                reply(lines)
            } catch (_: Exception) {
                reply(listOf("暂时无法读取网站数据。"))
            } finally {
                websiteQueriesInFlight.remove(query)
            }
        }, "MatchStats-Website").apply { isDaemon = true }.start()
    }

    private fun handleReportCommand(args: Array<String>?, player: PlayerHess) {
        if (!running) {
            ServerCompat.sendSystemMessage(player, "[MatchStats] 当前没有进行中的对局，无法举报")
            return
        }
        val text = (args?.joinToString(" ") ?: "").trim()
        val entry = ReportEntry(player.name, text, gameElapsedSec())
        synchronized(pendingReports) { pendingReports.add(entry) }
        ServerCompat.sendSystemMessage(player, if (text.isEmpty()) "[MatchStats] 已记录你的举报" else "[MatchStats] 已记录举报：$text")
    }

    private fun gameElapsedSec(): Long = ((System.currentTimeMillis() - gameStartTimeMs) / 1000).coerceAtLeast(0)

    /** 取出本局全部举报并清空队列（由采集线程在对局结束落盘时调用） */
    private fun drainReports(): List<ReportEntry> = synchronized(pendingReports) {
        val list = pendingReports.toList()
        pendingReports.clear()
        list
    }

    /** 原始队伍号 -> 重编号后的队伍号；观赛者（原始号<0）不参与队伍映射 */
    private fun newTeam(rawTeam: Int, teamIndex: Map<Int, Int>): Int {
        return teamIndex[rawTeam] ?: 0
    }

    /** 队伍号转显示名：0=TEAM A、1=TEAM B… */
    private fun teamLabel(team: Int): String {
        return "TEAM ${('A'.code + team).toChar()}"
    }

    /**
     * 读取本局暂停发起者（PauseCmd 写入系统属性 rw.pausecmd.initiator），
     * 解析出对应的规范队伍号；属性为空或发起者为观战（team<0）则返回 null。
     * 读取后清除该属性，避免污染下一局（不产生临时文件）。
     */
    private fun rememberPlayers(players: List<PlayerHess>) {
        synchronized(rosterLock) {
            val playing = players.filter { !it.isAi && it.team >= 0 }
            ambiguousRatingClients += RatingIdentity.ambiguousClients(playing.map { it.index to it.connectHexID })
            players.forEach(::rememberPlayer)
        }
    }

    private fun participantId(player: PlayerHess): String =
        RatingIdentity.normalizeClientId(player.connectHexID) ?: "unverified:${player.name}:${player.position}"

    private fun refreshPlayerResults(
        gameFunction: Any, entries: Collection<ParticipantEntry>, isCurrent: () -> Boolean
    ): Map<Int, IdleObservers.Kills> {
        val readings = java.util.concurrent.atomic.AtomicReference<Map<Int, IdleObservers.Kills>>()
        val accepted = try {
            ServerCompat.suspendMainThreadOperations(gameFunction, Runnable {
                if (!isCurrent()) return@Runnable
                val results = linkedMapOf<Int, IdleObservers.Kills>()
                for (entry in entries) {
                    val player = entry.player
                    try {
                        player.updateDate()
                        results[entry.engineIndex] = IdleObservers.Kills(
                            player.unitsKilled, player.buildingsKilled, player.experimentalsKilled
                        )
                    } catch (_: Exception) { /* Leave unverified players in the original roster. */ }
                    catch (_: LinkageError) { /* Same fallback on older hosts. */ }
                }
                readings.set(results)
            })
        } catch (_: Exception) { false }
        catch (_: LinkageError) { false }
        return if (accepted) readings.get().orEmpty() else emptyMap()
    }

    private fun damageRoster(players: Map<String, ParticipantEntry>) = players.map { (identity, entry) ->
        DamageRecorder.Player(identity, entry.engineIndex, entry.team)
    }

    private fun rememberPlayer(player: PlayerHess) {
        if (player.isAi) return
        synchronized(rosterLock) {
            val id = participantId(player)
            if (player.team >= 0) {
                val previous = participantHistory[id]
                if (rosterFrozen) {
                    if (player.con == null) return
                    val reason = RosterGuard.changeIssue(
                        RosterGuard.Player(RatingIdentity.normalizeClientId(player.connectHexID), player.index, player.team),
                        participantHistory.map { (key, entry) -> RosterGuard.Player(
                            RatingIdentity.normalizeClientId(key), entry.engineIndex, entry.team) })
                    if (reason != null) {
                        if (rosterIssues.add(reason)) Log.clog("[MatchStats] 本局名单关联异常：$reason；不输出可评分的击毁数据")
                        return
                    }
                    participantHistory[id] = previous!!.copy(player = player)
                    observerHistory.remove(id)
                    return
                }
                if (previous != null && previous.engineIndex != player.index && previous.player.con != null &&
                    player.con != null && previous.player.con !== player.con) {
                    RatingIdentity.normalizeClientId(id)?.let(ambiguousRatingClients::add)
                }
                participantHistory[id] = ParticipantEntry(player, player.name, player.team, player.position, player.index)
                observerHistory.remove(id)
            } else if (id !in participantHistory) {
                observerHistory[id] = ObserverStat(player.name, player.team, player.position)
            } else Unit
        }
    }

    private fun readPauseTeam(participants: List<ParticipantEntry>, teamIndex: Map<Int, Int>): Int? {
        try {
            val initiator = System.getProperty(PAUSE_INITIATOR_KEY)?.takeIf { it.isNotEmpty() } ?: return null
            System.clearProperty(PAUSE_INITIATOR_KEY)
            val entry = participants.find { it.name == initiator } ?: return null
            return newTeam(entry.team, teamIndex)
        } catch (ex: Exception) {
            Log.error("[MatchStats] 读取暂停队伍失败", ex)
            return null
        }
    }

    private fun exportUnitCatalog(gameFunction: Any, loader: ClassLoader, isCurrent: () -> Boolean) {
        val rows = java.util.concurrent.atomic.AtomicReference<Map<String, String>?>()
        try {
            val accepted = ServerCompat.suspendMainThreadOperations(gameFunction, Runnable {
                if (isCurrent()) rows.set(UnitCatalog.capture(loader))
            })
            if (accepted) rows.get()?.let { UnitCatalog.write(Paths.get(REPORT_DIR), it) }
        } catch (error: Exception) {
            Log.error("[MatchStats] 单位目录导出失败：${error.javaClass.simpleName}")
        } catch (error: LinkageError) {
            Log.error("[MatchStats] 单位目录不可用：${error.javaClass.simpleName}")
        }
    }

    @Synchronized private fun saveMatchResult(result: MatchResult): Boolean {
        try {
            val filename = buildResultFilename(result)
            val json = buildJson(result)
            if (uploadTransport != null) {
                try {
                    uploadQueue.save(filename, json, result.startTime, result.durationMs)
                    Log.clog("[MatchStats] 战报已保存并排队：$REPORT_DIR/$filename")
                } catch (error: Exception) {
                    uploadQueue.saveLocal(filename, json.toByteArray(Charsets.UTF_8))
                    Log.error("[MatchStats] 战报已本地保存，登记上传队列时出错：$REPORT_DIR/$filename", error)
                }
            } else {
                uploadQueue.saveLocal(filename, json.toByteArray(Charsets.UTF_8))
                Log.clog("[MatchStats] 战报已本地保存：$REPORT_DIR/$filename")
            }
            return true
        } catch (ex: Exception) {
            Log.error("[MatchStats] 保存战绩失败", ex)
            return false
        }
    }

    // ───────────────────────── 推送对局记录到网站后端 ─────────────────────────
    // 复用 PassGate 同款 config.env 通道：地址 + 令牌写在 data/config.env，
    // 与网站后端 /api/matchstats（multipart：stats + replay）直接对接。
    // 铁锈侧无需独立脚本 / cron，插件每局结束自动推。

    /** 读取 data/config.env 的 RW_API_BASE / RW_REPLAY_TOKEN / RW_REPLAY_TOLERANCE_SEC；失败仅记日志，不影响落盘。 */
    private fun loadPushConfig() {
        try {
            val f = Paths.get(PUSH_CONFIG_ENV)
            if (!Files.exists(f)) {
                Log.clog("[MatchStats] 未找到 $PUSH_CONFIG_ENV，对局记录仅本地落盘、不推送网站")
                return
            }
            val lines = Files.readAllLines(f, StandardCharsets.UTF_8)
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val k = line.substring(0, eq).trim()
                val v = line.substring(eq + 1).trim()
                when (k) {
                    "RW_API_BASE" -> if (v.isNotEmpty()) apiBase = v.trimEnd('/')
                    "RW_REPLAY_TOKEN" -> if (v.isNotEmpty()) pushToken = v
                    "RW_REPLAY_TOLERANCE_SEC" -> v.toLongOrNull()?.coerceAtLeast(0)?.let { replayToleranceSec = it }
                }
            }
            val ok = !apiBase.isNullOrBlank() && !pushToken.isNullOrBlank()
            Log.clog("[MatchStats] 推送配置：${if (ok) "已配置（${apiBase}/api/matchstats）" else "不完整，仅本地落盘"}")
        } catch (ex: Exception) {
            Log.error("[MatchStats] 读取 $PUSH_CONFIG_ENV 失败，仅本地落盘", ex)
        }
    }

    /**
     * 生成战绩文件名：<字母>_<比赛月日>_<胜利方所有名字>_<失败方所有名字>.json
     * 字母为防重名递增序号：A..Z → A1..Z1 → A2..Z2…（顺序去重扩展，轮次 append）。
     * 月日取对局开始时间（startTime），表示比赛发生的日子，而非落盘时刻。
     * 胜方名单（来自 gameOverData）与败方名单（参赛但未胜，含多队混战时的其余阵营，不含观赛者）各自排序保证稳定。
     * 从序号 0 起递增，文件名已存在（同日、同对阵组合重复）则推进到下一个字母。
     */
    private fun buildResultFilename(result: MatchResult): String {
        val monthDay = SimpleDateFormat(FILENAME_DATE_PATTERN, Locale.ROOT).format(Date(result.startTime))

        val winNames = result.winners.sorted().map { sanitizeForFilename(it) }
        val loseNames = result.players
            .filter { !it.isWinner }
            .map { it.name }
            .distinct()
            .sorted()
            .map { sanitizeForFilename(it) }

        val namesTag = (winNames + loseNames).joinToString("_").let { truncateSafe(it, MAX_NAMES_TAG_LENGTH) }
        val suffix = if (namesTag.isEmpty()) ".json" else "_$namesTag.json"
        var seq = 0
        while (true) {
            val filename = "${letterCode(seq)}_$monthDay$suffix"
            if (!Files.exists(Paths.get(REPORT_DIR, filename))) return filename
            seq++
        }
    }

    /** 序号 -> 字母编码：0=A … 25=Z，26=A1、27=B1 … 51=Z1，52=A2 …（轮回递增后缀轮次，防重名扩大） */
    private fun letterCode(seq: Int): String {
        val round = seq / 26
        val ch = ('A'.code + (seq % 26)).toChar()
        return if (round == 0) ch.toString() else "$ch$round"
    }

    /** 清洗文件名非法字符与不可见控制字符（Windows 禁止 \ / : * ? " < > | 等），替换为连字符 */
    private fun sanitizeForFilename(s: String): String {
        return s.map { c -> if (c.code < 32 || c in "\\/:*?\"<>|") '-' else c }.joinToString("")
    }

    /**
     * 安全截断：按 UTF-16 单元截到 max，若末尾是高代理项则回退一位，
     * 避免把 emoji 等代理对的低代理项劈掉而产生孤立代理字符（写盘失败/文件名损坏）。
     */
    private fun truncateSafe(s: String, max: Int): String {
        if (s.length <= max) return s
        var end = max
        if (end > 0 && Character.isHighSurrogate(s[end - 1])) end--
        return s.substring(0, end)
    }

    /** 手工拼 JSON，避免引入额外依赖（插件跑在 Java 11 环境） */
    private fun buildJson(r: MatchResult): String {
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"timestamp\": ${r.timestamp},\n")
        sb.append("  \"startTime\": ${r.startTime},\n")
        sb.append("  \"durationMs\": ${r.durationMs},\n")
        if (r.recordMinimumBypassed) sb.append("  \"recordMinimumBypassed\": true,\n")
        sb.append("  \"mapName\": \"${escape(r.mapName)}\",\n")
        sb.append("  \"playerCount\": ${r.playerCount},\n")
        val playerPings = r.players.mapNotNull { it.averagePingMs }
        sb.append("  \"averagePingMs\": ${if (playerPings.isEmpty()) null else playerPings.average()},\n")
        sb.append("  \"pingPlayerCount\": ${playerPings.size},\n")
        sb.append("  \"pauseTeam\": ${r.pauseTeam ?: "null"},\n")
        sb.append("  \"destructionStats\": ${r.destructionStats},\n")
        sb.append("  \"damageStats\": ${r.damageStats},\n")
        sb.append("  \"commandApm\": ${r.commandApm},\n")
        sb.append("  \"resourceConversion\": ${r.resourceConversion},\n")
        sb.append("  \"startSettings\": ${r.startSettings},\n")
        sb.append("  \"matchAnalytics\": ${r.matchAnalytics},\n")
        sb.append("  \"winners\": [")
        sb.append(r.winners.joinToString(", ") { "\"${escape(it)}\"" })
        sb.append("],\n")
        sb.append("  \"players\": [\n")
        sb.append(r.players.joinToString(",\n") { p ->
            val latencyStability = p.peakPingMs?.let {
                """{"sampleCount":${p.pingSamples},"peakMs":$it,"spikeCount":${p.pingSpikeCount}}"""
            }
            val ratingIdentityField = p.ratingPlayerId?.let { "\n      \"ratingPlayerId\": \"${escape(it)}\"," }.orEmpty()
            """    {
      "name": "${escape(p.name)}",
      "team": ${p.team},
      "teamLabel": "${escape(p.teamLabel)}",
      "rawTeam": ${p.rawTeam},
      "position": ${p.position},
      "engineSlot": ${p.engineSlot},
      "enginePlayerIndex": ${p.enginePlayerIndex},$ratingIdentityField
      "survive": ${p.survive},
      "isWinner": ${p.isWinner},
      "unitsKilled": ${p.unitsKilled},
      "unitsLost": ${p.unitsLost},
      "experimentalsKilled": ${p.experimentalsKilled},
      "experimentalsLost": ${p.experimentalsLost},
      "buildingsKilled": ${p.buildingsKilled},
      "buildingsLost": ${p.buildingsLost},
      "averagePingMs": ${p.averagePingMs},
      "pingSamples": ${p.pingSamples},
      "latencyStability": $latencyStability
    }"""
        })
        sb.append("\n  ],\n")
        sb.append("  \"observers\": [\n")
        sb.append(r.observers.joinToString(",\n") { o ->
            """    {
      "name": "${escape(o.name)}",
      "team": ${o.team},
      "position": ${o.position}
    }"""
        })
        sb.append("\n  ],\n")
        sb.append("  \"reports\": [\n")
        sb.append(r.reports.joinToString(",\n") { e ->
            """    {
      "player": "${escape(e.player)}",
      "text": "${escape(e.text)}",
      "gameTimeSec": ${e.gameTimeSec}
    }"""
        })
        sb.append("\n  ]\n")
        sb.append("}\n")
        return sb.toString()
    }

    private fun escape(s: String): String {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
    }

    data class PlayerStat(
        val name: String,
        val team: Int,
        val teamLabel: String,
        val rawTeam: Int,
        val position: Int,
        val survive: Boolean,
        val isWinner: Boolean,
        val unitsKilled: Int,
        val unitsLost: Int,
        val experimentalsKilled: Int,
        val experimentalsLost: Int,
        val buildingsKilled: Int,
        val buildingsLost: Int,
        val averagePingMs: Double? = null,
        val pingSamples: Int = 0,
        val peakPingMs: Int? = null,
        val pingSpikeCount: Int? = null,
        val engineSlot: Int? = null,
        val enginePlayerIndex: Int? = null,
        val ratingPlayerId: String? = null
    )

    data class ObserverStat(
        val name: String,
        val team: Int,
        val position: Int
    )

    data class MatchResult(
        val timestamp: Long,
        val startTime: Long,
        val durationMs: Long,
        val mapName: String,
        val playerCount: Int,
        val winners: List<String>,
        val pauseTeam: Int?,
        val players: List<PlayerStat>,
        val observers: List<ObserverStat>,
        val reports: List<ReportEntry> = emptyList(),
        val recordMinimumBypassed: Boolean = false,
        val destructionStats: String = "null",
        val damageStats: String = "null",
        val commandApm: String = "null",
        val resourceConversion: String = "null",
        val startSettings: String = "null",
        val matchAnalytics: String = "null"
    )

    data class ReportEntry(
        val player: String,
        val text: String,
        val gameTimeSec: Long
    )

    companion object {
        private const val REPORT_DIR = "data/matchstats"
        private const val POLL_INTERVAL_MS = 1000L
        private const val REGULAR_SAMPLE_INTERVAL_NS = 2_000_000_000L

        /** 对局时长达到该值（毫秒）才保存战绩 JSON；低于则仅统计不落盘。2 分钟 = 120_000 */
        private const val MIN_RECORD_DURATION_MS = 120_000L

        /** 与 PauseCmd 约定的暂停发起者系统属性键（进程内共享，无文件残留） */
        private const val PAUSE_INITIATOR_KEY = "rw.pausecmd.initiator"

        /** 文件名中的日期格式：月+日（如 0913），用于「比赛月日」 */
        private const val FILENAME_DATE_PATTERN = "MMdd"

        /**
         * 文件名里胜方+败方名字串的长度上限。
         * Windows 默认 MAX_PATH=260，文件名 + 「data\matchstats\」+ 工作目录前缀需留出余量，
         * 取 140 后即使运行在较深目录（如 …\RW-HPS\Server-All\）整条路径也远低于 260；
         * 过长部分被截断，仅文件名截断不影响 JSON 内容完整性。
         */
        private const val MAX_NAMES_TAG_LENGTH = 140

        // ── 网站推送（对局记录自动归档，复用 PassGate 同款 config.env 通道）──
        /** 服务器接口配置（KEY=VALUE 行文本），与 PassGate 约定一致的部署文件 */
        const val PUSH_CONFIG_ENV = "data/config.env"

        /** 回放目录（相对游戏服工作目录），插件按时间窗为其配对 stats */
        const val PUSH_REPLAY_DIR = "data/replays"

    }
}
