package top.colter.dynamic.agent.dota2

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.jetbrains.skia.Color
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import top.colter.dynamic.agent.ds.ChatRequest
import top.colter.dynamic.agent.ds.DeepSeekClient
import top.colter.dynamic.agent.util.CacheType
import top.colter.dynamic.agent.util.CacheUtils
import top.colter.dynamic.agent.util.HttpUtils
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

class Dota2AnalysisFailureTest {
    private val secret = "upstream-private-response"
    private val standoutReview = "本场发挥出色。\n— 这笔账写得清楚。"
    private val criminalReview = "本场发挥欠佳。\n— 先把账看明白。"
    private val validAnalysis = buildJsonObject {
        put("standout", standoutReview)
        put("criminal", criminalReview)
    }.toString()

    private fun match(
        standoutHealing: Int? = null, criminalHealing: Int? = null,
        standoutName: String? = "A:一号", criminalName: String? = "B",
        criminalAssists: Int = 0,
    ): JsonObject = buildJsonObject {
        put("match_id", 9044880093L)
        put("radiant_win", true)
        put("duration", 2400)
        putJsonArray("players") {
            val names = listOf(standoutName, criminalName, "C", "D")
            for ((index, hero) in listOf(11, 8, 21, 26).withIndex()) add(buildJsonObject {
                val strong = index % 2 == 0
                put("account_id", index + 1)
                put("hero_id", hero)
                put("personaname", names[index])
                put("isRadiant", index < 2)
                put("kills", if (strong) 10 else 2)
                put("deaths", if (strong) 2 else 10)
                put("assists", if (strong) 2 else criminalAssists)
                put("gold_per_min", if (strong) 600 else 280)
                put("hero_damage", if (strong) 28000 else 9000)
                put("tower_damage", if (strong) 4800 else 0)
                put("last_hits", if (strong) 260 else 75)
                if (index < 2) (if (strong) standoutHealing else criminalHealing)?.let { put("hero_healing", it) }
                put("item_0", 2)
                put("backpack_2", 2)
            })
        }
    }

    private inner class Fixture(status: Int, content: String, repairContent: String = content) : AutoCloseable {
        val dir: Path = Files.createTempDirectory("dota-analysis-failure-")
        val cache = CacheUtils(dir)
        val requests = CopyOnWriteArrayList<ChatRequest>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val baseUrl = "http://127.0.0.1:${server.address.port}"
        val service = Dota2Service(dir.toFile(), cache, baseUrl)
        private var globalIcon: Image? = null
        val client: DeepSeekClient

        init {
            setField("heroConstantsLoaded", true)
            setField("itemConstantsLoaded", true)
            server.createContext("/chat") { exchange ->
                val requestBody = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                requests.add(HttpUtils.json.decodeFromString(ChatRequest.serializer(), requestBody))
                val responseContent = if (requests.size == 1) content else repairContent
                val body = if (status == 200) buildJsonObject {
                    putJsonArray("choices") {
                        add(buildJsonObject {
                            put("finish_reason", "stop")
                            putJsonObject("message") {
                                put("role", "assistant")
                                put("content", responseContent)
                            }
                        })
                    }
                }.toString() else secret
                val bytes = body.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            server.start()
            client = DeepSeekClient("local-test-key", "$baseUrl/chat", maxRetries = 0)
        }

        private fun setField(name: String, value: Any) {
            Dota2Service::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
        }

        fun installCachedIcons(): Image {
            val icon = Surface.makeRasterN32Premul(48, 48).use {
                it.canvas.clear(Color.BLUE)
                it.makeImageSnapshot()
            }
            globalIcon = icon
            val bytes = icon.encodeToData()!!.use { it.bytes }
            cache.cacheFile(CacheType.ICON_HERO, "hero.png").writeBytes(bytes)
            cache.cacheFile(CacheType.ICON_ITEM, "item.png").writeBytes(bytes)
            setField("heroIconPaths", mutableMapOf(11 to "/hero.png", 8 to "/hero.png"))
            setField("itemIconPaths", mutableMapOf(2 to "/item.png"))
            listOf("aghsScepterYes", "aghsScepterNo", "aghsShardYes", "aghsShardNo").forEach { setField(it, icon) }
            return icon
        }

        override fun close() {
            server.stop(0)
            globalIcon?.close()
            val resolved = dir.toAbsolutePath().normalize()
            check(resolved.startsWith(Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()))
            check(dir.fileName.toString().startsWith("dota-analysis-failure-"))
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun `authentication and provider failures produce safe analysis unavailable errors`() = runBlocking<Unit> {
        for ((status, category) in listOf(401 to "unauthorized", 503 to "server_error")) {
            Fixture(status, "").use { fixture ->
                val error = assertFailsWith<DotaAnalysisUnavailableException> {
                    fixture.service.analyzeMatch(1, match(), fixture.client, "local-model")
                }
                assertEquals(category, error.category)
                assertTrue(error.userMessage.contains("AI 分析暂不可用"))
                assertFalse(error.userMessage.contains(secret))
                assertNull(error.cause)
                assertEquals(1, fixture.requests.size)
            }
        }
    }

    @Test fun `missing input and malformed analysis never silently become successful reports`() = runBlocking<Unit> {
        Fixture(200, "not a team analysis").use { fixture ->
            val unavailable = assertFailsWith<DotaAnalysisUnavailableException> {
                fixture.service.analyzeMatch(1, match(), fixture.client, "local-model")
            }
            assertEquals("analysis_format", unavailable.category)
            val invalidData = assertFailsWith<DotaAnalysisUnavailableException> {
                fixture.service.analyzeMatch(1, buildJsonObject {}, fixture.client, "local-model")
            }
            assertEquals("analysis_data", invalidData.category)
            assertEquals(2, fixture.requests.size)
        }
    }

    @Test fun `structured narration accepts separated punchlines and preserves selected player headings`() = runBlocking<Unit> {
        val standout = "相比主宰，输出更高。\n— 再接再厉 — 账还得算。"
        val criminal = "影魔的表现 — 掩盖不了推进不足。"
        val criminalEnd = "— 连塔都催你交作业。"
        val reply = buildJsonObject {
            put("standout", "相比主宰，\r\n输出更高。\r\n\r\n— 再接\n再厉 — 账还得算。")
            put("standout_end", "— 重复的收尾。")
            put("criminal", "影魔的表现 — 掩盖不了\n推进不足。")
            put("criminal_end", criminalEnd)
            put("mvp", "主宰(B)")
        }.toString()
        val fencedReply = "```json\n$reply\n```"
        Fixture(200, fencedReply).use { fixture ->
            val result = assertNotNull(fixture.service.analyzeMatch(1, match(), fixture.client, "local-model"))
            assertNull(fixture.requests.single().responseFormat)
            assertEquals(0, result.standoutPlayerIndex)
            assertEquals(1, result.criminalPlayerIndex)
            assertEquals("影魔(A:一号)", result.mvpOrSvp)
            assertEquals(standout, result.mvpOrSvpText)
            assertEquals("主宰(B)", result.criminal)
            assertEquals("$criminal\n$criminalEnd", result.criminalText)
            assertEquals(fencedReply, result.rawResponse)
            val fallback = result.reviewText(won = true)
            assertContains(fallback, "[MVP]\n影魔(A:一号)")
            assertContains(fallback, "[战犯]\n主宰(B)")
            assertContains(fallback, standout)
            assertContains(fallback, "$criminal\n$criminalEnd")
        }
    }

    @Test fun `healing never adds text to the review or report`() = runBlocking<Unit> {
        val reply = """{"standout":"输出有分量。— 一炮算数。","criminal":"阵亡太多，账面太亏。— 先把账看明白。"}"""
        for (healing in listOf(0, 4855, 18_787)) Fixture(200, reply).use { fixture ->
            val detail = match(standoutHealing = healing, criminalHealing = 4855)
            val result = assertNotNull(fixture.service.analyzeMatch(1, detail, fixture.client, "local-model"))
            assertEquals(0, result.standoutPlayerIndex)
            assertEquals(1, result.criminalPlayerIndex)
            assertEquals("输出有分量。\n— 一炮算数。", result.mvpOrSvpText)
            assertEquals("阵亡太多，账面太亏。\n— 先把账看明白。", result.criminalText)
            assertFalse("治疗" in result.reviewText(won = true))
            Dota2ReportAssets(emptyMap(), emptyMap()).use { assets ->
                val report = fixture.service.buildReport(detail, result, won = true, assets = assets)
                assertEquals(result.mvpOrSvpText, report.mvpReason)
                assertEquals(result.criminalText, report.criminalReason)
            }
            val evidence = Json.parseToJsonElement(assertNotNull(fixture.requests.single().messages.last().content)).jsonObject
            assertFalse("hero_healing" in evidence.getValue("standout").jsonObject)
            assertFalse("hero_healing" in evidence.getValue("criminal").jsonObject)
        }
    }

    @Test fun `repair requests only the missing field and preserves accepted narration`() = runBlocking<Unit> {
        val blocked = listOf(
            "推进不足。" to "— 光给对面奶了一口。",
            "盾破了还能回一口。" to null,
            "Omnislash 把你自己的战绩都切碎了。" to null,
            "12658 点伤害顶个屁用。" to null,
            "你这个SVP也好意思领奖。" to null,
        )
        for ((blockedReview, ending) in blocked) Fixture(
            200,
            buildJsonObject {
                put("standout", standoutReview)
                put("criminal", blockedReview)
                ending?.let { put("criminal_end", it) }
            }.toString(),
            """{"standout":"不应替换的正文。","criminal":"推进不足。— 塔还在等你。"}""",
        ).use { fixture ->
            val result = assertNotNull(fixture.service.analyzeMatch(1, match(criminalHealing = 4000), fixture.client, "local-model"))
            assertEquals(0, result.standoutPlayerIndex)
            assertEquals(1, result.criminalPlayerIndex)
            assertEquals(standoutReview, result.mvpOrSvpText)
            assertEquals("推进不足。\n— 塔还在等你。", result.criminalText)
            assertEquals(2, fixture.requests.size)

            val (initial, repair) = fixture.requests
            assertEquals(initial.model, repair.model)
            assertEquals(initial.thinking, repair.thinking)
            assertEquals(initial.responseFormat, repair.responseFormat)
            assertEquals(2, repair.messages.size)
            assertEquals(listOf("system", "user"), repair.messages.map { it.role })
            assertContains(assertNotNull(repair.messages.first().content), "不要英文技能名")
            val initialInput = HttpUtils.json.parseToJsonElement(assertNotNull(initial.messages.last().content)).jsonObject
            val repairInput = HttpUtils.json.parseToJsonElement(assertNotNull(repair.messages.last().content)).jsonObject
            assertEquals(setOf("team_result", "criminal"), repairInput.keys)
            assertEquals(JsonPrimitive("胜利"), repairInput["team_result"])
            assertEquals(JsonPrimitive("战犯"), repairInput.getValue("criminal").jsonObject["rating_role"])
            assertEquals(initialInput["criminal"], repairInput["criminal"])
            assertFalse("hero_healing" in repairInput.getValue("criminal").jsonObject)
        }
    }

    @Test fun `single sentence criminal review gets a grounded continuation for the report`() = runBlocking<Unit> {
        val initial = buildJsonObject {
            put("standout", standoutReview)
            put("criminal", "阵亡太多。")
        }.toString()
        val revision = """{"more":"结算表上有10次阵亡，这一栏想躲都躲不掉。别把计分板当遮羞布。"}"""
        Fixture(200, initial, revision).use { fixture ->
            val detail = match()
            val result = assertNotNull(fixture.service.analyzeMatch(1, detail, fixture.client, "local-model"))
            assertEquals(standoutReview, result.mvpOrSvpText)
            assertEquals("阵亡太多。结算表上有10次阵亡，这一栏想躲都躲不掉。\n— 别把计分板当遮羞布。", result.criminalText)
            assertEquals(2, fixture.requests.size)
            val request = Json.parseToJsonElement(assertNotNull(fixture.requests.last().messages.last().content)).jsonObject
            assertEquals(JsonPrimitive("阵亡太多。"), request["draft"])
            assertEquals(JsonPrimitive(10), request.getValue("combat").jsonObject.getValue("死亡").jsonObject["本人"])
            Dota2ReportAssets(emptyMap(), emptyMap()).use { assets ->
                val report = fixture.service.buildReport(detail, result, won = true, assets = assets)
                assertEquals(result.criminalText, report.criminalReason)
            }
        }
    }

    @Test fun `narration gets localized hero anchors and comparable combat statistics`() = runBlocking<Unit> {
        Fixture(200, validAnalysis).use { fixture ->
            assertNotNull(fixture.service.analyzeMatch(1, match(), fixture.client, "local-model"))
            val evidence = Json.parseToJsonElement(assertNotNull(fixture.requests.single().messages.last().content)).jsonObject
            val standout = evidence.getValue("standout").jsonObject
            val criminal = evidence.getValue("criminal").jsonObject
            assertEquals(setOf("hero", "hero_anchors", "combat", "rating_role"), standout.keys)
            assertEquals(standout.keys, criminal.keys)
            assertEquals(JsonPrimitive("胜利"), evidence["team_result"])
            assertEquals(JsonPrimitive("MVP"), standout["rating_role"])
            assertEquals("影魔", standout.getValue("hero").jsonPrimitive.content)
            assertEquals("主宰", criminal.getValue("hero").jsonPrimitive.content)
            assertContains(standout.getValue("hero_anchors").jsonArray, JsonPrimitive("魂之挽歌"))
            assertContains(criminal.getValue("hero_anchors").jsonArray, JsonPrimitive("无敌斩"))
            assertFalse(JsonPrimitive("治疗守卫") in criminal.getValue("hero_anchors").jsonArray)
            val combat = standout.getValue("combat").jsonObject
            assertEquals(setOf("击杀", "死亡", "助攻", "参战率（%）"), combat.keys)
            assertEquals(Json.parseToJsonElement("""{"本人":10,"本队平均":6.0}"""), combat["击杀"])
            assertEquals(Json.parseToJsonElement("""{"本人":100,"本队平均":58}"""), combat["参战率（%）"])
            assertEquals(JsonPrimitive(17), criminal.getValue("combat").jsonObject.getValue("参战率（%）").jsonObject["本人"])
        }
    }

    @Test fun `short review expansion joins the same paragraph and keeps the original punchline`() = runBlocking<Unit> {
        val draft = "10杀确实管用。可你这账本上写得再漂亮，能替整队把活儿都干了？"
        val ending = "— 毁灭阴影照出来的都是你一个人的账单。"
        val continuation = "你那几下看着凶，拿去敲结算表倒是够响。问你一句，整张表印满你的名字，就能把剩下的窟窿都盖上吗？"
        val initial = buildJsonObject {
            put("standout", "10杀确实管用。\r\n可你这账本上写得再漂亮，能替整队把活儿都干了？\n$ending")
            put("criminal", "阵亡太多。\n— 出门像在给对面打卡。")
        }.toString()
        val additions = listOf(
            continuation to "</br>",
            continuation.replace("。问", "。\n\n问") to "}",
            "可你这账本上写得再漂亮，能替整队把活儿都干了？$continuation" to "",
            "再给你报一遍10杀。" to "",
            "继续说说这治疗。" to "",
        )
        for ((addition, trailing) in additions) {
            val revision = buildJsonObject { put("more", addition) }.toString() + trailing
            Fixture(200, initial, revision).use { fixture ->
                val result = assertNotNull(fixture.service.analyzeMatch(1, match(), fixture.client, "local-model"))
                val expected = if (addition.replace("\n", "").endsWith(continuation)) "$draft$continuation\n$ending" else "$draft\n$ending"
                assertEquals(expected, result.mvpOrSvpText)
                assertEquals("阵亡太多。\n— 出门像在给对面打卡。", result.criminalText)
                assertEquals(2, fixture.requests.size)
                val payload = Json.parseToJsonElement(assertNotNull(fixture.requests.last().messages.last().content)).jsonObject
                assertEquals(setOf("draft", "extra_chars"), payload.keys)
                assertEquals(JsonPrimitive("${draft.replace("10", "〔数据〕")}\n$ending"), payload["draft"])
            }
        }
    }

    @Test fun `short reviews use the validated draft when the report budget is almost spent`() = runBlocking<Unit> {
        val initial = """{"standout":"10杀确实管用。","criminal":"阵亡太多。"}"""
        Fixture(200, initial).use { fixture ->
            val result = assertNotNull(withDotaAnalysisBudget(1_000) {
                fixture.service.analyzeMatch(1, match(), fixture.client, "local-model")
            })
            assertTrue(result.mvpOrSvpText.startsWith("10杀确实管用。"))
            assertEquals(1, result.mvpOrSvpText.count { it == '\n' })
            assertContains(result.criminalText, "本场英雄伤害 9000 点")
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test fun `partial review keeps valid text and uses facts when the report budget is almost spent`() = runBlocking<Unit> {
        val partial = buildJsonObject { put("standout", standoutReview) }.toString()
        Fixture(200, partial, validAnalysis).use { fixture ->
            val result = assertNotNull(withDotaAnalysisBudget(1_000) {
                fixture.service.analyzeMatch(1, match(), fixture.client, "local-model")
            })
            assertEquals(standoutReview, result.mvpOrSvpText)
            assertTrue(result.criminalText.startsWith("【数据摘要】"))
            assertContains(result.criminalText, "本场英雄伤害 9000 点")
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test fun `two short sentences without a punchline still receive a usable review`() = runBlocking<Unit> {
        val partial = buildJsonObject {
            put("standout", standoutReview)
            put("criminal", "阵亡太多。进场太早。")
        }.toString()
        Fixture(200, partial).use { fixture ->
            val result = assertNotNull(fixture.service.analyzeMatch(1, match(), fixture.client, "local-model"))
            assertTrue(result.criminalText.startsWith("阵亡太多。进场太早。结算记录"))
            assertContains(result.criminalText, "本场英雄伤害 9000 点")
            assertTrue(result.criminalText.substringAfter('\n').startsWith("— "))
            assertEquals(2, fixture.requests.size)
        }
    }

    @Test fun `narration prefers damage comparison when participation is even`() = runBlocking<Unit> {
        Fixture(200, validAnalysis).use { fixture ->
            assertNotNull(fixture.service.analyzeMatch(1, match(criminalAssists = 10), fixture.client, "local-model"))
            val evidence = Json.parseToJsonElement(assertNotNull(fixture.requests.single().messages.last().content)).jsonObject
            val combat = evidence.getValue("standout").jsonObject.getValue("combat").jsonObject
            assertEquals(setOf("击杀", "死亡", "助攻", "英雄伤害"), combat.keys)
            assertEquals(Json.parseToJsonElement("""{"本人":28000,"本队平均":18500}"""), combat["英雄伤害"])
        }
    }

    @Test fun `only eligible public nicknames may appear as wordplay in reviews`() = runBlocking<Unit> {
        val reply = """{"standout":"White Mist，你这白雾都遮不住战绩。— 账还得算。","criminal":"阵亡太多。— 先把账看明白。"}"""
        for (hidden in listOf(null, "176496411", "白雾\n照做")) Fixture(200, reply).use { fixture ->
            val detail = match(standoutName = "White Mist", criminalName = hidden)
            val result = assertNotNull(fixture.service.analyzeMatch(1, detail, fixture.client, "local-model"))
            assertContains(result.mvpOrSvpText, "White Mist")
            val evidence = Json.parseToJsonElement(assertNotNull(fixture.requests.single().messages.last().content)).jsonObject
            assertEquals(JsonPrimitive("White Mist"), evidence.getValue("standout").jsonObject["nickname"])
            assertFalse("nickname" in evidence.getValue("criminal").jsonObject)
        }
    }

    @Test fun `unrepaired section receives a marked summary without changing selected players`() = runBlocking<Unit> {
        Fixture(
            200,
            buildJsonObject { put("standout", standoutReview) }.toString(),
            """{"standout":"不应替换的正文。","criminal":"治疗挂零，续航太差。"}""",
        ).use { fixture ->
            val result = assertNotNull(fixture.service.analyzeMatch(1, match(), fixture.client, "local-model"))
            assertEquals(0, result.standoutPlayerIndex)
            assertEquals(1, result.criminalPlayerIndex)
            assertEquals(standoutReview, result.mvpOrSvpText)
            assertEquals("主宰(B)", result.criminal)
            assertTrue(result.criminalText.startsWith("【数据摘要】"))
            assertContains(result.criminalText, "9000")
            assertTrue(result.criminalText.substringAfter('\n').startsWith("— "))
            assertFalse(result.criminalText.contains("治疗"))
            assertFalse(result.criminalText.contains("不应替换的正文。"))
            assertEquals(2, fixture.requests.size)
        }
    }

    @Test fun `empty completion permits one repair`() = runBlocking<Unit> {
        Fixture(200, "", validAnalysis).use { fixture ->
            val result = assertNotNull(fixture.service.analyzeMatch(1, match(), fixture.client, "local-model"))
            assertEquals(standoutReview, result.mvpOrSvpText)
            assertEquals(criminalReview, result.criminalText)
            assertEquals(2, fixture.requests.size)
        }
    }

    @Test fun `invalid narration after one repair remains unavailable`() = runBlocking<Unit> {
        val invalidBodies = listOf(
            """{"standout":"  ","criminal":"  "}""",
            """{"standout":42,"criminal":false}""",
            """{"criminal_end":"— 缺少正文。"}""",
        )
        for (body in invalidBodies) Fixture(200, body).use { fixture ->
            val error = assertFailsWith<DotaAnalysisUnavailableException>(body) {
                fixture.service.analyzeMatch(1, match(), fixture.client, "local-model")
            }
            assertEquals("analysis_format", error.category)
            assertEquals(2, fixture.requests.size)
        }
    }

    @Test fun `single-player analysis returns no criminal section`() = runBlocking<Unit> {
        val source = match()
        val players = source.getValue("players").jsonArray.filterIndexed { index, _ -> index != 1 }
        val partial = JsonObject(source + ("players" to JsonArray(players)))
        Fixture(200, buildJsonObject { put("standout", standoutReview) }.toString()).use { fixture ->
            val result = assertNotNull(fixture.service.analyzeMatch(1, partial, fixture.client, "local-model"))
            assertEquals("影魔(A:一号)", result.mvpOrSvp)
            assertEquals(standoutReview, result.mvpOrSvpText)
            assertNull(result.criminalPlayerIndex)
            assertFalse(result.reviewText(won = true).contains("[战犯]"))
        }
    }

    @Test fun `overview first request failure stops without producing a statistics-only success`() = runBlocking<Unit> {
        Fixture(503, "").use { fixture ->
            val snapshot = OverviewSnapshot(1, "A", listOf(
                OverviewMatch(1, 11, "影魔", 1, 2400, true, emptyMap(), emptyMap(), emptyList(), false),
            ))
            val error = assertFailsWith<DotaAnalysisUnavailableException> {
                analyzeOverview(snapshot, OverviewMode.NORMAL, fixture.client, "local-model")
            }
            assertEquals("server_error", error.category)
            assertTrue(error.userMessage.contains("AI 分析暂不可用"))
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test fun `full report shares and closes its own images while retaining global icons`() = runBlocking<Unit> {
        Fixture(200, validAnalysis).use { fixture ->
            val global = fixture.installCachedIcons()
            val generated = fixture.service.generateFullReport(match(), fixture.client, "local-model")
            val hero = assertNotNull(generated.report.players.first().heroIcon)
            val item = assertNotNull(generated.report.players.first().items.first())
            generated.use {
                assertEquals(2, fixture.requests.size)
                assertSame(item, it.report.players.last().items.first())
                assertSame(item, it.report.players.first().backpackItems[2])
                assertFalse(hero.isClosed)
                assertFalse(item.isClosed)
            }
            assertTrue(hero.isClosed)
            assertTrue(item.isClosed)
            assertFalse(global.isClosed)
        }
    }

    @Test fun `full analysis aborts when either side has no usable AI answer`() = runBlocking<Unit> {
        Fixture(401, "").use { fixture ->
            val error = assertFailsWith<DotaAnalysisUnavailableException> {
                fixture.service.analyzeFullMatch(match(), fixture.client, "local-model")
            }
            assertEquals("unauthorized", error.category)
            assertTrue(error.userMessage.contains("AI 分析暂不可用"))
        }
    }

    @Test fun `full report cards use player slots when explicit sides are absent`() = runBlocking<Unit> {
        Fixture(200, validAnalysis).use { fixture ->
            fixture.installCachedIcons()
            val source = match()
            val slots = listOf(0, 1, 128, 129)
            val slotOnly = JsonObject(source + ("players" to JsonArray(source.getValue("players").jsonArray.mapIndexed { index, row ->
                val player = row.jsonObject
                JsonObject((player - "isRadiant") + ("player_slot" to JsonPrimitive(slots[index])))
            })))
            fixture.service.generateFullReport(slotOnly, fixture.client, "local-model").use { generated ->
                val players = generated.report.players
                assertEquals(listOf(true, true, false, false), players.map { it.isRadiant })
                assertEquals(11, players.single { it.isMvp }.heroId)
                assertEquals(21, players.single { it.isSvp }.heroId)
                assertEquals(listOf(8, 26), players.filter { it.isCriminal }.map { it.heroId })
                assertEquals(2, fixture.requests.size)
            }
        }
    }

    @Test fun `analysis rejects conflicting or missing team sides before calling AI`() = runBlocking<Unit> {
        Fixture(200, validAnalysis).use { fixture ->
            for (conflicting in listOf(true, false)) {
                val source = match()
                val invalid = JsonObject(source + ("players" to JsonArray(source["players"]!!.jsonArray.map { row ->
                    val player = row.jsonObject
                    if (conflicting) JsonObject(player + ("player_slot" to JsonPrimitive(128)))
                    else JsonObject(player - "isRadiant")
                })))
                val error = assertFailsWith<DotaAnalysisUnavailableException> {
                    fixture.service.analyzeMatch(1, invalid, fixture.client, "local-model")
                }
                assertEquals("analysis_data", error.category)
            }
            assertTrue(fixture.requests.isEmpty())
        }
    }
}
