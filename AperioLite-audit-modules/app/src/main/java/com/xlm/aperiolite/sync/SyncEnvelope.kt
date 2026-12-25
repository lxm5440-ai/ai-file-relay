package com.xlm.aperiolite.sync

import com.xlm.aperiolite.data.LogRedact

/**
 * P3 跨设备同步增量信封与冲突合并器（LWW + Tombstone）。
 *
 * 注意：当前仓库尚未接入真实云端同步传输层，本模块仅提供本地离线可测试的
 * 信封校验、敏感信息剥离、重复投递幂等合并与冲突裁决算法，绝不伪造云端成功。
 */
object SyncEnvelope {

    const val SCHEMA_VERSION = 1

    data class SyncItem(
        val key: String,
        val payload: String,
        val updatedAtMs: Long,
        val deleted: Boolean = false,
        val deviceId: String = "",
        val schemaVersion: Int = SCHEMA_VERSION
    )

    data class MergeSummary(
        val merged: Map<String, SyncItem>,
        val appliedFromRemote: Int,
        val keptLocal: Int,
        val duplicatesSkipped: Int,
        val conflictsResolved: Int,
        val strippedSecrets: Int,
        val rejectedFutureVersion: Int
    )

    private val sensitiveKeyTokens = listOf(
        "token", "secret", "password", "apikey", "api_key",
        "credential", "accesstoken", "refreshtoken", "keystore", "privatekey", "oauth"
    )

    fun isCompatibleVersion(version: Int): Boolean = version in 1..SCHEMA_VERSION

    fun isSensitiveKey(key: String): Boolean {
        val lower = key.trim().lowercase()
        return sensitiveKeyTokens.any { it in lower }
    }

    /** 检查非敏感键的 payload 是否意外混入密钥/令牌/JWT。 */
    fun containsSecretPayload(payload: String): Boolean =
        LogRedact.redact(payload) != payload

    /**
     * 合并本地与远端记录：
     * - 拒绝未知更高 schemaVersion（防止旧客户端覆写损坏新数据结构）；
     * - 自动过滤敏感键，以及 payload 中疑似包含明文密钥的条目；
     * - 重复同步幂等跳过（duplicatesSkipped）；
     * - 同键冲突按 updatedAtMs 取较新值，相同时间戳按 deviceId 字典序确定性裁决；
     * - 删除标记（deleted=true）与其他变更参与同一 LWW 规则，避免已删数据幽灵复活。
     */
    fun merge(local: List<SyncItem>, remote: List<SyncItem>): MergeSummary {
        val out = LinkedHashMap<String, SyncItem>()
        var stripped = 0
        var appliedRemote = 0
        var keptLocal = 0
        var duplicates = 0
        var conflicts = 0
        var futureVersions = 0

        for (item in local) {
            if (!isCompatibleVersion(item.schemaVersion)) {
                futureVersions++
                continue
            }
            if (isSensitiveKey(item.key) || containsSecretPayload(item.payload)) {
                stripped++
                continue
            }
            out[item.key] = item
        }

        for (rem in remote) {
            if (!isCompatibleVersion(rem.schemaVersion)) {
                futureVersions++
                continue
            }
            if (isSensitiveKey(rem.key) || containsSecretPayload(rem.payload)) {
                stripped++
                continue
            }
            val cur = out[rem.key]
            if (cur == null) {
                out[rem.key] = rem
                appliedRemote++
                continue
            }
            if (cur.payload == rem.payload && cur.deleted == rem.deleted) {
                if (rem.updatedAtMs > cur.updatedAtMs) out[rem.key] = rem
                duplicates++
                keptLocal++
                continue
            }
            conflicts++
            val remoteWins = when {
                rem.updatedAtMs != cur.updatedAtMs -> rem.updatedAtMs > cur.updatedAtMs
                else -> rem.deviceId > cur.deviceId
            }
            if (remoteWins) {
                out[rem.key] = rem
                appliedRemote++
            } else {
                keptLocal++
            }
        }

        return MergeSummary(
            merged = out,
            appliedFromRemote = appliedRemote,
            keptLocal = keptLocal,
            duplicatesSkipped = duplicates,
            conflictsResolved = conflicts,
            strippedSecrets = stripped,
            rejectedFutureVersion = futureVersions
        )
    }

    /** 计算需要推送到远端的增量集合（仅包含 sinceMs 之后变动、版本兼容且不含敏感信息的记录）。 */
    fun diffSince(local: List<SyncItem>, sinceMs: Long): List<SyncItem> =
        local.filter {
            isCompatibleVersion(it.schemaVersion) &&
                !isSensitiveKey(it.key) &&
                !containsSecretPayload(it.payload) &&
                it.updatedAtMs > sinceMs
        }
}
