// 本工程自己的数据（字帧/简谱/变调关键帧/调性/歌词）装进 .rachel 的 `tuner` 槽位：
// 生态里没有对应槽位（`record` 是唱片图 WebP，不是"记录"），所以自开一个带 schemaVersion 的 JSON 槽。
//
// 手写 JSON 而不是 @Serializable 有两条理由：字段语义要显式表达（-1 = 未打轴 / 未填简谱）；
// 而且**实测**给 DTO 加 @Serializable（再上 kotlinx 序列化编译器插件）会与 Compose 编译器打架 ——
// 反序列化抛 IncompatibleClassChangeError: Expected non-static field tuner.model.TunerCharDto.$stable。
package tuner.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

// 搬运用的壳，不放业务逻辑。
data class TunerCharDto(
    val startFrame: Long,          // 起始帧（-1 = 未打轴）
    val endFrame: Long,            // 结束帧
    val jianpu: Int = -1,          // 简谱 1~7 / 0（-1 = 还没填）
    val jianpuOctave: Int = 0,     // 高低八度点（-1/0/+1，最多 ±2）
)

data class TunerKeyframeDto(
    val frame: Long,               // 从这一帧起
    val semitone: Int,             // 变调半音数
)

data class TunerLyricCharDto(
    val text: String,              // 这个字
    val noteSlots: Int = 1,        // 这个字占几个音符槽（连字符/滑音 → 一个字唱多个音）
)

// 只存属于"这次劳动"的编辑口径（钢琴窗八度、谱图阈值），不存界面开关。
data class TunerSettingsDto(
    val octave: Int = 4,                    // 钢琴窗八度（默认 4 = C4，与 TunerState 一致）
    val displayThreshold: Float = 0.8f,     // 谱图显示阈值（用户滑出来的那个值，默认 80%）
)

data class TunerFileDto(
    val schemaVersion: Int = TunerFile.SCHEMA_VERSION,
    val sampleRate: Int,                    // 采样率（全工程的时间基准）
    val totalFrames: Long,                  // 全曲总帧数
    val key: Int,                           // 调性（主音半音数 0~11）
    val chars: List<TunerCharDto>,          // 字帧（按时间前后）
    val keyframes: List<TunerKeyframeDto>,  // 变调关键帧（按帧升序）
    val lyricChars: List<TunerLyricCharDto>,// 歌词的字（与字帧按下标对应）
    val settings: TunerSettingsDto = TunerSettingsDto(),
    val songId: String? = null,             // 媒体 id（MOD 目录名 / 归档 media id）
    val songName: String? = null,           // 歌名（来自 MOD 的 config，便于人看）
    // 歌词原文（带换行）。lyricChars 只是解析结果，丢原文会丢换行/标点结构；
    // 导出 rhyme 槽位也要按它分行（生态谱面是"行"结构，我们的字帧是扁平的）。
    val lyricsText: String? = null,
)

object TunerFile {

    /** 数据格式版本：加字段就 +1，读取端按需兼容 */
    const val SCHEMA_VERSION = 1

    private val json = Json {
        prettyPrint = true      // 人可读：出问题时能直接 cat 出来看（也让 diff 有意义）
    }

    // 读取时对缺失/类型不对的字段一律退回默认值（宽容读取）。
    private fun JsonObject.long(k: String, d: Long = 0L): Long =
        (this[k] as? JsonPrimitive)?.content?.toLongOrNull() ?: d

    private fun JsonObject.int(k: String, d: Int = 0): Int =
        (this[k] as? JsonPrimitive)?.content?.toIntOrNull() ?: d

    private fun JsonObject.float(k: String, d: Float = 0f): Float =
        (this[k] as? JsonPrimitive)?.content?.toFloatOrNull() ?: d

    private fun JsonObject.str(k: String): String? =
        (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.arr(k: String): JsonArray = this[k] as? JsonArray ?: JsonArray(emptyList())

    fun toDto(
        project: TunerProject,
        settings: TunerSettingsDto = TunerSettingsDto(),
        songId: String? = null,
        songName: String? = null,
        lyricsText: String? = null,
    ): TunerFileDto = TunerFileDto(
        sampleRate = project.sampleRate,
        totalFrames = project.totalFrames,
        key = project.key,
        chars = project.chars.map { TunerCharDto(it.startFrame, it.endFrame, it.jianpu, it.jianpuOctave) },
        keyframes = project.keyframes.map { TunerKeyframeDto(it.frame, it.semitone) },
        lyricChars = project.lyricChars.map { TunerLyricCharDto(it.text, it.noteSlots) },
        settings = settings,
        songId = songId,
        songName = songName,
        lyricsText = lyricsText,
    )

    fun encode(dto: TunerFileDto): String {
        val settings = buildJsonObject {
            put("octave", dto.settings.octave)
            put("displayThreshold", dto.settings.displayThreshold)
        }
        val root = buildJsonObject {
            put("schemaVersion", dto.schemaVersion)
            put("app", "lyrics-tuner")
            put("sampleRate", dto.sampleRate)
            put("totalFrames", dto.totalFrames)
            put("key", dto.key)
            dto.songId?.let { put("songId", it) }
            dto.songName?.let { put("songName", it) }
            put("settings", settings)
            putJsonArray("chars") {
                for (c in dto.chars) addJsonObject {
                    put("startFrame", c.startFrame)
                    put("endFrame", c.endFrame)
                    put("jianpu", c.jianpu)
                    put("jianpuOctave", c.jianpuOctave)
                }
            }
            putJsonArray("keyframes") {
                for (k in dto.keyframes) addJsonObject {
                    put("frame", k.frame)
                    put("semitone", k.semitone)
                }
            }
            putJsonArray("lyricChars") {
                for (l in dto.lyricChars) addJsonObject {
                    put("text", l.text)
                    put("noteSlots", l.noteSlots)
                }
            }
            dto.lyricsText?.let { put("lyricsText", it) }
        }
        return json.encodeToString(JsonElement.serializer(), root)
    }

    // 宽容读取：缺字段用默认值；坏文件在 toProject 里被拦住。
    fun decode(text: String): TunerFileDto {
        val root = Json.parseToJsonElement(text) as? JsonObject
            ?: throw IllegalArgumentException("工程数据不是一个 JSON 对象")
        val settingsObj = root["settings"] as? JsonObject ?: JsonObject(emptyMap())
        return TunerFileDto(
            schemaVersion = root.int("schemaVersion", 1),
            sampleRate = root.int("sampleRate"),
            totalFrames = root.long("totalFrames"),
            key = root.int("key"),
            chars = root.arr("chars").mapNotNull { e ->
                (e as? JsonObject)?.let {
                    TunerCharDto(it.long("startFrame", -1L), it.long("endFrame", -1L), it.int("jianpu", -1), it.int("jianpuOctave"))
                }
            },
            keyframes = root.arr("keyframes").mapNotNull { e ->
                (e as? JsonObject)?.let { TunerKeyframeDto(it.long("frame"), it.int("semitone")) }
            },
            lyricChars = root.arr("lyricChars").mapNotNull { e ->
                (e as? JsonObject)?.let { TunerLyricCharDto(it.str("text") ?: "", it.int("noteSlots", 1)) }
            },
            settings = TunerSettingsDto(settingsObj.int("octave", 4), settingsObj.float("displayThreshold", 0.8f)),
            songId = root.str("songId"),
            songName = root.str("songName"),
            lyricsText = root.str("lyricsText"),
        )
    }

    /**
     * DTO → 工程（装进一个**新建的** TunerProject；调用方负责交给 TunerState 装上去）。
     * 采样率/总帧数非法说明文件坏了或根本不是我们的槽位 —— 宁可明确报错，也别装出一个"看着正常但时间轴是空的"工程。
     */
    fun toProject(dto: TunerFileDto): TunerProject {
        require(dto.sampleRate > 0) { "工程数据里的采样率非法：${dto.sampleRate}" }
        require(dto.totalFrames > 0) { "工程数据里的总帧数非法：${dto.totalFrames}" }
        val p = TunerProject(dto.sampleRate, dto.totalFrames)
        for (c in dto.chars) p.chars.add(CharFrame(c.startFrame, c.endFrame, jianpu = c.jianpu, jianpuOctave = c.jianpuOctave))
        for (k in dto.keyframes) p.keyframes.add(PitchKeyframe(frame = k.frame, semitone = k.semitone))
        p.keyframes.sortBy { it.frame }                 // 不变式：关键帧按帧升序
        for (l in dto.lyricChars) p.lyricChars.add(LyricChar(text = l.text, noteSlots = l.noteSlots.coerceAtLeast(1)))
        p.key = dto.key.coerceIn(0, 11)                 // 调性夹回合法范围（坏文件不许把界面搞崩）
        return p
    }
}
