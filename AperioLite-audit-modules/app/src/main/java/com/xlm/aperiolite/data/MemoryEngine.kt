package com.xlm.aperiolite.data

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp

/**
 * P3 长期记忆引擎：提供规范化去重、冲突检测/纠错、时间衰减、
 * 混合检索、旧版 MemoryItem 无损兼容、敏感信息拦截与带容错的 JSON 导入导出。
 * 纯函数设计，不直接修改 Store.kt / Memory.kt。
 */
object MemoryEngine {

    const val SCHEMA_VERSION = 1

    data class Entry(
        val id: String,
        val topic: String,
        val content: String,
        val keyHint: String = "",
        val importance: Int = 3, // 1..5
        val updatedAtMs: Long = System.currentTimeMillis(),
        val supersededBy: String? = null,
        val imported: Boolean = false
    )

    data class ConflictReport(
        val existing: Entry,
        val incoming: Entry,
        val reason: String
    )

    data class MergeResult(
        val entries: List<Entry>,
        val deduplicated: Boolean,
        val conflicts: List<ConflictReport>,
        val activeEntry: Entry,
        val rejectedReason: String = ""
    )

    data class SearchHit(
        val entry: Entry,
        val score: Double,
        val matchReason: String
    )

    data class ImportReport(
        val entries: List<Entry>,
        val importedCount: Int,
        val skippedMalformed: Int,
        val skippedSensitive: Int,
        val compatible: Boolean,
        val warning: String = ""
    )

    private val spaceRegex = Regex("\\s+")
    private val punctRegex = Regex("[\\p{Punct}，。！？、；：（）「」【】\\s]+")
    private val sensitivePattern = Regex(
        "密码|口令|密钥|验证码|动态码|身份证|银行卡|信用卡|社保号|护照号|账号密码|" +
            "api\\s*key|access\\s*token|refresh\\s*token|secret|bearer\\s+\\S+|" +
            "sk-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{8,}|github_pat_\\S+|" +
            "AKIA[0-9A-Z]{12,}|AIza[0-9A-Za-z_-]{10,}|" +
            "eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{4,}|" +
            "-----BEGIN|private\\s*key|" +
            "(?<![0-9])1[3-9][0-9]{9}(?![0-9])|" +
            "(?<![0-9])[0-9]{17}[0-9Xx](?![0-9Xx])|" +
            "(?<![0-9])[0-9]{13,19}(?![0-9])",
        RegexOption.IGNORE_CASE
    )

    fun containsSensitiveData(text: String): Boolean =
        sensitivePattern.containsMatchIn(text)

    fun normalize(text: String): String =
        text.trim().lowercase().replace(punctRegex, " ").replace(spaceRegex, " ").trim()

    fun tokenize(text: String): Set<String> {
        val norm = normalize(text)
        if (norm.isEmpty()) return emptySet()
        val words = norm.split(' ').filter { it.length >= 2 }
        val bigrams = HashSet<String>()
        val compact = norm.replace(" ", "")
        if (compact.length >= 2) {
            for (i in 0 until compact.length - 1) {
                bigrams += compact.substring(i, i + 2)
            }
        }
        return (words + bigrams).toSet()
    }

    fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.count { it in b }.toDouble()
        val union = (a.size + b.size - inter).coerceAtLeast(1.0)
        return inter / union
    }

    /** 旧版 MemoryItem（Memory.kt）无损转换为 MemoryEngine.Entry。 */
    fun fromLegacy(item: MemoryItem, defaultTopic: String = "legacy"): Entry {
        val isImp = AutoMemory.isImported(item.text)
        return Entry(
            id = "legacy_${item.id}",
            topic = defaultTopic,
            content = item.text.trim(),
            importance = if (isImp) 2 else 3,
            updatedAtMs = item.createdAt,
            imported = isImp
        )
    }

    /** MemoryEngine.Entry 转回旧版 MemoryItem（保留导入降级前缀防提权）。 */
    fun toLegacy(entry: Entry): MemoryItem {
        val numericId = entry.id.removePrefix("legacy_").toLongOrNull()
            ?: (entry.id.hashCode().toLong() and 0x7FFF_FFFFL)
        val text = if (entry.imported) AutoMemory.downgradeImported(entry.content) else entry.content
        return MemoryItem(numericId, text.trim(), entry.updatedAtMs)
    }

    /**
     * 写入新记忆：
     * - 命中敏感信息规则直接拒绝，防止密码/令牌/证件号落盘；
     * - 文本高度相似（>= 0.85）则去重并保留较新/较高重要度版本；
     * - 同 keyHint 且值不同则判为冲突，将旧条目记为 supersededBy，保留可追溯历史。
     */
    fun upsert(existing: List<Entry>, incoming: Entry): MergeResult {
        if (incoming.content.isBlank()) {
            return MergeResult(existing, false, emptyList(), incoming, "empty_content")
        }
        if (containsSensitiveData(incoming.content)) {
            return MergeResult(existing, false, emptyList(), incoming, "sensitive_content_blocked")
        }
        val list = existing.toMutableList()
        val incomingNorm = normalize(incoming.content)
        val incomingTokens = tokenize(incoming.content)

        val dupIndex = list.indexOfFirst { e ->
            e.supersededBy == null &&
                (normalize(e.content) == incomingNorm ||
                    jaccard(tokenize(e.content), incomingTokens) >= 0.85)
        }
        if (dupIndex >= 0) {
            val old = list[dupIndex]
            val merged = old.copy(
                importance = maxOf(old.importance, incoming.importance),
                updatedAtMs = maxOf(old.updatedAtMs, incoming.updatedAtMs),
                keyHint = incoming.keyHint.ifBlank { old.keyHint },
                imported = old.imported && incoming.imported
            )
            list[dupIndex] = merged
            return MergeResult(list, deduplicated = true, conflicts = emptyList(), activeEntry = merged)
        }

        val conflicts = ArrayList<ConflictReport>()
        if (incoming.keyHint.isNotBlank()) {
            for (i in list.indices) {
                val e = list[i]
                if (e.supersededBy != null) continue
                if (e.keyHint.equals(incoming.keyHint, ignoreCase = true) &&
                    normalize(e.content) != incomingNorm
                ) {
                    conflicts += ConflictReport(
                        existing = e,
                        incoming = incoming,
                        reason = "同键「${incoming.keyHint}」的值发生变化，旧记录已标记为被新记录取代"
                    )
                    list[i] = e.copy(supersededBy = incoming.id)
                }
            }
        }
        list += incoming
        return MergeResult(list, deduplicated = false, conflicts = conflicts, activeEntry = incoming)
    }

    /** 显式纠错：拒绝写入敏感串；否则用新内容取代旧记忆条目。 */
    fun correct(
        existing: List<Entry>,
        oldId: String,
        newId: String,
        correctedContent: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<Entry> {
        val clean = correctedContent.trim()
        if (clean.isBlank() || containsSensitiveData(clean)) return existing
        val old = existing.firstOrNull { it.id == oldId } ?: return existing
        val replacement = old.copy(
            id = newId,
            content = clean,
            updatedAtMs = nowMs,
            supersededBy = null,
            imported = false
        )
        return existing.map {
            if (it.id == oldId) it.copy(supersededBy = newId) else it
        } + replacement
    }

    /** 导出带 schemaVersion 的 JSON 备份文本（自动跳过敏感内容）。 */
    fun exportJson(entries: List<Entry>): String {
        val items = JSONArray()
        entries.filterNot { containsSensitiveData(it.content) }.forEach { e ->
            items.put(
                JSONObject()
                    .put("id", e.id)
                    .put("topic", e.topic)
                    .put("content", e.content)
                    .put("keyHint", e.keyHint)
                    .put("importance", e.importance.coerceIn(1, 5))
                    .put("updatedAtMs", e.updatedAtMs)
                    .put("supersededBy", e.supersededBy ?: JSONObject.NULL)
                    .put("imported", e.imported)
            )
        }
        return JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("items", items)
            .toString()
    }

    /**
     * 导入 JSON 备份并执行容错恢复：
     * - 损坏 JSON 返回空列表 + warning，绝不崩溃；
     * - 未知更高 schemaVersion 拒绝导入以防损坏；
     * - 损坏的单条记录跳过并计数；
     * - 含敏感信息记录拦截丢弃；
     * - 所有导入条目统一标记 imported=true 并加降级前缀，防备份注入操纵模型。
     */
    fun importJson(raw: String): ImportReport {
        val obj = runCatching { JSONObject(raw) }.getOrNull()
            ?: return ImportReport(emptyList(), 0, 1, 0, compatible = false, warning = "记忆导入 JSON 解析失败")
        val version = obj.optInt("schemaVersion", 1)
        if (version > SCHEMA_VERSION) {
            return ImportReport(
                emptyList(), 0, 0, 0,
                compatible = false,
                warning = "不支持的记忆备份版本 v$version（当前最高支持 v$SCHEMA_VERSION）"
            )
        }
        val arr = obj.optJSONArray("items")
            ?: return ImportReport(emptyList(), 0, 1, 0, compatible = true, warning = "缺少 items 数组")
        val out = ArrayList<Entry>()
        var malformed = 0
        var sensitive = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o == null) {
                malformed++
                continue
            }
            val id = o.optString("id").trim()
            val content = o.optString("content").trim()
            if (id.isBlank() || content.isBlank()) {
                malformed++
                continue
            }
            if (containsSensitiveData(content)) {
                sensitive++
                continue
            }
            val sup = if (o.isNull("supersededBy")) null else o.optString("supersededBy").takeIf { it.isNotBlank() }
            out += Entry(
                id = id,
                topic = o.optString("topic", "imported").ifBlank { "imported" },
                content = AutoMemory.downgradeImported(content),
                keyHint = o.optString("keyHint"),
                importance = o.optInt("importance", 2).coerceIn(1, 5),
                updatedAtMs = o.optLong("updatedAtMs", System.currentTimeMillis()),
                supersededBy = sup,
                imported = true
            )
        }
        return ImportReport(out, out.size, malformed, sensitive, compatible = true)
    }

    /** 混合检索：关键词重合 + 主题命中 + 重要度 + 时间衰减。默认排除已取代条目。 */
    fun search(
        entries: List<Entry>,
        query: String,
        limit: Int = 6,
        nowMs: Long = System.currentTimeMillis(),
        includeSuperseded: Boolean = false
    ): List<SearchHit> {
        val qNorm = normalize(query)
        val qTokens = tokenize(query)
        if (qNorm.isEmpty()) return emptyList()
        val halfLifeMs = 30.0 * 24 * 60 * 60 * 1000L

        return entries
            .filter { includeSuperseded || it.supersededBy == null }
            .mapNotNull { e ->
                val cNorm = normalize(e.content)
                val tNorm = normalize(e.topic)
                val cTokens = tokenize(e.content + " " + e.topic + " " + e.keyHint)
                val exactBoost = if (qNorm in cNorm || qNorm in tNorm) 3.0 else 0.0
                val overlap = qTokens.count { it in cTokens }.toDouble()
                val sim = jaccard(qTokens, cTokens) * 4.0
                if (exactBoost == 0.0 && overlap == 0.0) return@mapNotNull null

                val ageMs = (nowMs - e.updatedAtMs).coerceAtLeast(0L).toDouble()
                val recency = exp(-ageMs / halfLifeMs) * 1.5
                val importance = e.importance.coerceIn(1, 5) * 0.4
                val score = exactBoost + overlap * 0.6 + sim + recency + importance
                val reason = when {
                    exactBoost > 0 -> "精确命中"
                    sim >= 0.4 -> "高相似度"
                    else -> "关键词匹配"
                }
                SearchHit(e, score, reason)
            }
            .sortedByDescending { it.score }
            .take(limit.coerceIn(1, 50))
    }
}
