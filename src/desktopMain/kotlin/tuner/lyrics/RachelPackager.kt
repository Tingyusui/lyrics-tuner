// ============================================
// 【RachelPackager.kt】把"一首歌 + 我们的打轴结果"打包成 `.rachel`，以及从它打开
//
// 【用户需求（2026-10-05）】"做一下保存逻辑：阅读官方文档，做功能打包导出成 *.rachel。
//   然后所有之后的修改就在该 rachel 文件的基础上。…… mod 文件夹只能导入，第一次一定要导出成
//   rachel 文件后面才能面向 rachel 文件做保存。"
//
// 【文件里装什么】一个 v5 归档（RachelArchive），一首媒体（media id = 歌的 id）：
//   · **原样保留**从 MOD 来的媒体槽位：audio（原曲）、accompaniment（伴奏）、config（MusicInfo）、
//     lyrics（LRC）、rhyme（谱面）、background / record（图片）——
//     这样导出的文件是"原 MOD 的超集"，以后想再回灌给 ylcs 也不缺东西；
//   · 我们自己的劳动成果放进 **`tuner` 槽位**（JSON，见 TunerFile.kt）：
//     每个字打在哪一帧、填了什么简谱、整首什么调、哪儿变调、歌词。
//     （不复用生态的 `record`：实测那个槽位是**唱片图 WebP**，不是"记录"。）
//   · 不装 animation / video（几十 MB 且本工程用不到）—— 它们仍在原 MOD 目录里，文件里会写明。
//
// 【为什么不是"另存到 MOD 目录"】MOD 目录是**只读来源**（用户明确说"mod 文件夹只能导入"）：
//   我们不往里写任何东西；第一次必须"导出为 .rachel"，之后 ⌘S 都是重写这个 .rachel。
//
// 【纯函数】打包/解包只做字节与 JSON 的搬运，不碰 TunerState（应用动作在 TunerState 里）。
// ============================================
package tuner.lyrics

import tuner.model.TunerFile
import tuner.model.TunerFileDto
import java.io.File

// ============================================
// 【RachelProject】从 .rachel 里读出来的东西
// ============================================
class RachelProject(
    val file: File,                 // 文件本身（保存时就重写它）
    val mediaId: String,            // 媒体 id
    val info: String,               // 归档级 info JSON（原样保留，写回时带上）
    val tuner: TunerFileDto,        // ★ 我们的工程数据
    val mediaFiles: Map<String, File>,   // 保留的媒体槽位 → 磁盘上的文件（写回时按需读，不占内存）
    val skippedSlots: List<String>,      // 归档里有、但本工程不消费的槽位（状态栏说明用）
)

object RachelPackager {

    // 【协议对齐（2026-10-05 拿到官方 mod.md 后收紧）】官方的 `ModFactory.Merge`
    //   "只收集扩展名为 rachelres 且 **type 已知**、位于 filters 中的文件" —— 所以这里也只收
    //   协议表格里的那九种 type；未知 type 不打包（避免把奇怪的槽位塞进文件、也让 ylcs 那边好读）。
    private val KNOWN_TYPES = setOf(
        "config", "audio", "record", "background", "lyrics",   // BASE 五项
        "animation", "video", "rhyme", "accompaniment",        // 非基础
    )

    /** 本工程不打包进大文件的槽位（几十 MB 且打轴用不到） */
    private val NOT_PACKED = setOf("animation", "video")

    /**
     * 【媒体 ID 的合法性】官方："打包时媒体 ID 从 config 内容读取…应用创建页面要求
     * ID 只含字母或数字，这也是跨平台路径最安全的约束。"
     * 所以导出前把 ID 净化成字母/数字；空了就退回一个固定名（绝不写进路径里奇怪的东西）。
     */
    fun sanitizeMediaId(raw: String?): String {
        val cleaned = raw.orEmpty().filter { it.isLetterOrDigit() }
        return cleaned.ifEmpty { "lyricsTuner" }
    }

    /** 写回时要保留的媒体槽位（顺序固定，方便比对与调试） */
    private val KEEP_SLOTS = listOf(
        RachelSlots.AUDIO, RachelSlots.ACCOMPANIMENT, RachelSlots.CONFIG,
        RachelSlots.LYRICS, RachelSlots.RHYME, RachelSlots.BACKGROUND, RachelSlots.RECORD,
    )

    // ============================================
    // 【packFromDir】把 MOD 工作目录（只读来源）+ 我们的工程数据，导出成一个 .rachel
    // 媒体字节直接从磁盘上的 `.rachelres` / `base.rachel` 取（不经过内存里的整份副本）。
    // ============================================
    fun packFromDir(
        modDir: File,
        mediaId: String,
        tunerDto: TunerFileDto,
        out: File,
    ): File {
        val id = sanitizeMediaId(mediaId)
        val slots = LinkedHashMap<String, ByteArray>()
        // ① 旁路 `.rachelres`（裸字节就是槽位内容）—— 只收协议里已知的 type（对齐官方 Merge）
        for (f in modDir.listFiles { f -> f.isFile && f.extension == "rachelres" }.orEmpty()) {
            val slot = f.nameWithoutExtension
            if (slot !in KNOWN_TYPES || slot in NOT_PACKED) continue
            slots[slot] = f.readBytes()
        }
        // ② `base.rachel` 里的基础槽位（config/audio/record/background/lyrics）+ 归档级 info（原样保留）
        val base = File(modDir, "base.rachel")
        var info = "{}"
        if (base.isFile) {
            val media = RachelArchive.read(base).firstOrNull()
            if (media != null) {
                for ((slot, bytes) in media.slots) {
                    if (slot !in KNOWN_TYPES || slot in NOT_PACKED) continue
                    slots.putIfAbsent(slot, bytes)               // 旁路文件优先（同槽位时）
                }
            }
        }
        // ③ 我们的工程数据
        slots[RachelSlots.TUNER] = TunerFile.encode(tunerDto).toByteArray(Charsets.UTF_8)
        RachelArchive.write(out, listOf(RachelMedia(id, slots)), info)
        return out
    }

    // ============================================
    // 【packFromProject】重写/另存：媒体槽位来自"当前工程的媒体来源"（一组磁盘文件），
    // 工程数据来自 dto。保存（⌘S）与另存为走的是同一条路。
    // ============================================
    fun packFromProject(
        mediaId: String,
        info: String,
        mediaFiles: Map<String, File>,
        tunerDto: TunerFileDto,
        out: File,
    ): File {
        val id = sanitizeMediaId(mediaId)      // 官方约束：ID 只含字母/数字（跨平台路径最安全）
        val slots = LinkedHashMap<String, ByteArray>()
        for (slot in KEEP_SLOTS) {
            val f = mediaFiles[slot] ?: continue
            if (f.isFile) slots[slot] = f.readBytes()
        }
        // 媒体来源里可能还有别的槽位 —— 只收协议已知的 type（对齐官方 Merge），大件不装
        for ((slot, f) in mediaFiles) {
            if (slot in slots || slot !in KNOWN_TYPES || slot in NOT_PACKED) continue
            if (f.isFile) slots[slot] = f.readBytes()
        }
        slots[RachelSlots.TUNER] = TunerFile.encode(tunerDto).toByteArray(Charsets.UTF_8)
        RachelArchive.write(out, listOf(RachelMedia(id, slots)), info)
        return out
    }

    // ============================================
    // 【open】打开一个 .rachel → 工程数据 + 媒体槽位（媒体落成临时文件，供解码器使用）
    //
    // 【为什么把媒体落成临时文件】音频解码那条路收的是 File（`loadAudio(file)`），
    // 而且后面"纯人声 = 原曲 − 伴奏"也要能再读一遍伴奏 —— 落一次临时文件最省事，
    // 也避免把 60MB 同时留在内存里两份（归档已解出来的那份用完就丢）。
    // 【临时文件的生命周期】全部 deleteOnExit()；正式保存走的是这些文件（读回来写归档）。
    // ============================================
    fun open(file: File, tempDir: File): RachelProject {
        if (!file.isFile) throw LyricsImportException("文件不存在：${file.name}")
        val mediaList = RachelArchive.read(file)
        val media = mediaList.firstOrNull()
            ?: throw LyricsImportException("这个 .rachel 里没有媒体：${file.name}")
        val tunerText = media.slots[RachelSlots.TUNER]?.toString(Charsets.UTF_8)
            ?: throw LyricsImportException(
                "这个 .rachel 里没有本工程的打轴数据（缺 `${RachelSlots.TUNER}` 槽位）。\n" +
                    "它是别处生成/导出的归档？本工程只能打开自己导出的 .rachel —— " +
                    "从 MOD 导入请用「打开 MOD」，再「导出为 .rachel」。"
            )
        val dto = runCatching { TunerFile.decode(tunerText) }.getOrElse {
            throw LyricsImportException("打轴数据解析失败（文件损坏或版本太新）：${it.message}")
        }
        if (dto.schemaVersion > TunerFile.SCHEMA_VERSION) {
            throw LyricsImportException(
                "这个 .rachel 是新版 lyrics-tuner 存的（schema v${dto.schemaVersion}，" +
                    "本程序只认到 v${TunerFile.SCHEMA_VERSION}）—— 升级程序后再打开。"
            )
        }

        // 媒体槽位落成临时文件（每个槽位一个）
        tempDir.mkdirs()
        val mediaFiles = LinkedHashMap<String, File>()
        val skipped = ArrayList<String>()
        for ((slot, bytes) in media.slots) {
            when {
                // 【官方安全建议】不可信归档的 ID/type 不净化路径；这里只解协议已知的 type，
                // 恶意/奇怪的名字根本进不了临时文件名（createTempFile 的前缀也不许带分隔符）
                slot !in KNOWN_TYPES -> skipped.add(slot)
                slot == RachelSlots.TUNER -> Unit                         // 已经解析过了
                slot in NOT_PACKED -> skipped.add(slot)                   // 归档里有也不装（我们不打进文件）
                else -> {
                    val tmp = File.createTempFile("tuner-rachel-$slot-", ".bin", tempDir)
                    tmp.writeBytes(bytes)
                    tmp.deleteOnExit()
                    mediaFiles[slot] = tmp
                }
            }
        }
        return RachelProject(file, media.id, "{}", dto, mediaFiles, skipped)
    }
}
