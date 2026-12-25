package com.xlm.aperiolite.core

import android.content.Context
import com.xlm.aperiolite.tools.Ap1State
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.ToolResult
import org.json.JSONArray
import org.json.JSONObject

/**
 * P3 自定义 Agent 与自动化工作流引擎。
 * 补强能力：
 * - schemaVersion 序列化兼容；
 * - 多步骤依赖拓扑排序与循环依赖检测（防止无限执行）；
 * - 条件分支（ALWAYS / IF_PREV_OK / IF_PREV_FAILED / IF_OUTPUT_CONTAINS）；
 * - 失败重试与断点恢复（completedStepIds）。
 */
object WorkflowEngine {

    const val SCHEMA_VERSION = 1
    private const val MAX_STEPS = 24

    enum class TriggerType { MANUAL, SCHEDULED, EVENT }

    enum class StepCondition {
        ALWAYS,
        IF_PREV_OK,
        IF_PREV_FAILED,
        IF_OUTPUT_CONTAINS
    }

    data class AgentProfile(
        val id: String,
        val name: String,
        val systemPrompt: String,
        val allowedTools: List<String> = emptyList(),
        val preferredModel: String = "",
        val enabled: Boolean = true,
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    data class WorkflowStep(
        val id: String,
        val toolName: String,
        val inputTemplate: String,
        val domain: String = "general",
        val risk: Risk = Risk.SAFE,
        val timeoutMs: Long = 20_000L,
        val maxRetries: Int = 1,
        val dependsOn: List<String> = emptyList(),
        val condition: StepCondition = StepCondition.ALWAYS,
        val conditionToken: String = ""
    )

    data class AutomationWorkflow(
        val id: String,
        val name: String,
        val description: String = "",
        val trigger: TriggerType = TriggerType.MANUAL,
        val cronOrRule: String = "",
        val steps: List<WorkflowStep>,
        val enabled: Boolean = true,
        val updatedAtMs: Long = System.currentTimeMillis(),
        val schemaVersion: Int = SCHEMA_VERSION
    )

    data class StepRunRecord(
        val stepId: String,
        val toolName: String,
        val skipped: Boolean,
        val skipReason: String = "",
        val ok: Boolean,
        val attempts: Int,
        val output: String
    )

    data class WorkflowRunReport(
        val workflowId: String,
        val records: List<StepRunRecord>,
        val completedStepIds: Set<String>,
        val failedStepId: String? = null,
        val aborted: Boolean = false,
        val validationError: String = ""
    )

    private const val AGENTS_KEY = "ap1_custom_agents"
    private const val WORKFLOWS_KEY = "ap1_automation_workflows"

    /** 校验工作流合法性：空步骤、超限、重复 ID、未知依赖、循环依赖。 */
    fun validateWorkflow(wf: AutomationWorkflow): String? {
        if (wf.name.isBlank()) return "工作流名称不能为空"
        if (wf.steps.isEmpty()) return "工作流至少需要一个步骤"
        if (wf.steps.size > MAX_STEPS) return "工作流步骤不能超过 $MAX_STEPS 步"
        val ids = HashSet<String>()
        for (s in wf.steps) {
            if (s.id.isBlank()) return "步骤 ID 不能为空"
            if (s.toolName.isBlank()) return "步骤「${s.id}」缺少工具名称"
            if (!ids.add(s.id)) return "存在重复步骤 ID：「${s.id}」"
        }
        for (s in wf.steps) {
            for (dep in s.dependsOn) {
                if (dep == s.id) return "步骤「${s.id}」存在自循环依赖"
                if (dep !in ids) return "步骤「${s.id}」依赖不存在的步骤「$dep」"
            }
        }
        if (topologicalOrder(wf.steps) == null) {
            return "检测到工作流循环依赖，已拒绝执行"
        }
        return null
    }

    /** Kahn 拓扑排序：若存在循环依赖返回 null。 */
    fun topologicalOrder(steps: List<WorkflowStep>): List<WorkflowStep>? {
        val byId = steps.associateBy { it.id }
        val inDegree = LinkedHashMap<String, Int>()
        val adj = HashMap<String, MutableList<String>>()
        for (s in steps) {
            inDegree[s.id] = 0
            adj[s.id] = ArrayList()
        }
        for (s in steps) {
            for (dep in s.dependsOn.distinct()) {
                if (dep !in byId) return null
                adj[dep]!!.add(s.id)
                inDegree[s.id] = (inDegree[s.id] ?: 0) + 1
            }
        }
        val queue = ArrayDeque<String>()
        inDegree.forEach { (id, deg) -> if (deg == 0) queue.addLast(id) }
        val ordered = ArrayList<WorkflowStep>()
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            ordered += byId[cur]!!
            for (nxt in adj[cur].orEmpty()) {
                val nd = (inDegree[nxt] ?: 0) - 1
                inDegree[nxt] = nd
                if (nd == 0) queue.addLast(nxt)
            }
        }
        return if (ordered.size == steps.size) ordered else null
    }

    fun listAgents(ctx: Context): List<AgentProfile> {
        val arr = Ap1State.jsonArray(ctx, AGENTS_KEY)
        return (0 until arr.length()).mapNotNull { i ->
            parseAgent(arr.optJSONObject(i) ?: return@mapNotNull null)
        }
    }

    fun saveAgent(ctx: Context, agent: AgentProfile): Pair<Boolean, String> {
        val cleanName = agent.name.trim().take(40)
        if (cleanName.isBlank()) return false to "Agent 名称不能为空"
        if (agent.systemPrompt.isBlank()) return false to "Agent 系统指令不能为空"
        val normalized = agent.copy(
            id = agent.id.ifBlank { "agent_" + System.currentTimeMillis() },
            name = cleanName,
            updatedAtMs = System.currentTimeMillis()
        )
        val next = listAgents(ctx).filterNot { it.id == normalized.id } + normalized
        val arr = JSONArray()
        next.forEach { arr.put(toJson(it)) }
        return if (Ap1State.saveJsonArray(ctx, AGENTS_KEY, arr)) {
            true to "已保存 Agent「$cleanName」"
        } else false to "保存 Agent 失败"
    }

    fun deleteAgent(ctx: Context, id: String): Boolean {
        val next = listAgents(ctx).filterNot { it.id == id }
        val arr = JSONArray()
        next.forEach { arr.put(toJson(it)) }
        return Ap1State.saveJsonArray(ctx, AGENTS_KEY, arr)
    }

    fun listWorkflows(ctx: Context): List<AutomationWorkflow> {
        val arr = Ap1State.jsonArray(ctx, WORKFLOWS_KEY)
        return (0 until arr.length()).mapNotNull { i ->
            parseWorkflow(arr.optJSONObject(i) ?: return@mapNotNull null)
        }
    }

    fun saveWorkflow(ctx: Context, wf: AutomationWorkflow): Pair<Boolean, String> {
        val cleanName = wf.name.trim().take(60)
        val normalized = wf.copy(
            id = wf.id.ifBlank { "wf_" + System.currentTimeMillis() },
            name = cleanName,
            updatedAtMs = System.currentTimeMillis(),
            schemaVersion = SCHEMA_VERSION
        )
        validateWorkflow(normalized)?.let { return false to it }
        val next = listWorkflows(ctx).filterNot { it.id == normalized.id } + normalized
        val arr = JSONArray()
        next.forEach { arr.put(toJson(it)) }
        return if (Ap1State.saveJsonArray(ctx, WORKFLOWS_KEY, arr)) {
            true to "已保存工作流「$cleanName」"
        } else false to "保存工作流失败"
    }

    fun deleteWorkflow(ctx: Context, id: String): Boolean {
        val next = listWorkflows(ctx).filterNot { it.id == id }
        val arr = JSONArray()
        next.forEach { arr.put(toJson(it)) }
        return Ap1State.saveJsonArray(ctx, WORKFLOWS_KEY, arr)
    }

    /** 将模板变量 {{key}} 替换为真实输入并生成拓扑排序后的 ToolOrchestrator 执行计划。 */
    fun compilePlan(
        wf: AutomationWorkflow,
        variables: Map<String, String> = emptyMap()
    ): ToolOrchestrator.ExecutionPlan {
        val ordered = topologicalOrder(wf.steps)
            ?: throw IllegalStateException("工作流存在循环依赖，无法编译执行计划")
        val intent = ToolOrchestrator.classifyIntent(wf.name + " " + wf.description)
        val steps = ordered.mapIndexed { idx, s ->
            var rendered = s.inputTemplate
            variables.forEach { (k, v) -> rendered = rendered.replace("{{$k}}", v) }
            ToolOrchestrator.PlanStep(
                id = s.id.ifBlank { "step_${idx + 1}" },
                toolName = s.toolName,
                input = rendered,
                domain = s.domain,
                risk = s.risk,
                dependsOn = s.dependsOn,
                timeoutMs = s.timeoutMs,
                maxRetries = if (s.risk == Risk.SAFE) s.maxRetries.coerceIn(0, 2) else 0,
                requiresConfirmation = s.risk != Risk.SAFE
            )
        }
        return ToolOrchestrator.ExecutionPlan(intent, steps)
    }

    /** 支持依赖拓扑排序、条件分支、有限重试（敏感操作不重试）、取消与断点恢复的工作流执行器。 */
    fun runWorkflowWithRecovery(
        wf: AutomationWorkflow,
        variables: Map<String, String> = emptyMap(),
        alreadyCompletedIds: Set<String> = emptySet(),
        permissionApprover: (WorkflowStep) -> Boolean = { it.risk == Risk.SAFE },
        isCancelled: () -> Boolean = { Stop.shouldAbort() },
        executor: (toolName: String, input: String) -> ToolResult
    ): WorkflowRunReport {
        validateWorkflow(wf)?.let {
            return WorkflowRunReport(wf.id, emptyList(), alreadyCompletedIds, validationError = it)
        }
        val ordered = topologicalOrder(wf.steps)!!
        val completed = LinkedHashSet(alreadyCompletedIds)
        val records = ArrayList<StepRunRecord>()
        var lastOk = true
        var lastOutput = ""

        for (step in ordered) {
            if (isCancelled()) {
                return WorkflowRunReport(wf.id, records, completed, aborted = true)
            }
            if (step.id in completed) {
                records += StepRunRecord(step.id, step.toolName, skipped = true, skipReason = "checkpoint_completed", ok = true, attempts = 0, output = "")
                continue
            }
            val shouldRun = when (step.condition) {
                StepCondition.ALWAYS -> true
                StepCondition.IF_PREV_OK -> lastOk
                StepCondition.IF_PREV_FAILED -> !lastOk
                StepCondition.IF_OUTPUT_CONTAINS -> step.conditionToken.isNotBlank() && step.conditionToken in lastOutput
            }
            if (!shouldRun) {
                records += StepRunRecord(step.id, step.toolName, skipped = true, skipReason = "condition_not_met", ok = true, attempts = 0, output = "")
                continue
            }
            if (step.risk != Risk.SAFE && !permissionApprover(step)) {
                records += StepRunRecord(step.id, step.toolName, skipped = false, skipReason = "confirmation_required", ok = false, attempts = 0, output = "等待用户确认")
                return WorkflowRunReport(wf.id, records, completed, failedStepId = step.id)
            }

            var rendered = step.inputTemplate
            variables.forEach { (k, v) -> rendered = rendered.replace("{{$k}}", v) }
            val allowedRetries = if (step.risk == Risk.SAFE) step.maxRetries.coerceIn(0, 2) else 0
            var attempts = 0
            var res = ToolResult(false, "未执行")
            while (attempts <= allowedRetries) {
                if (isCancelled()) {
                    return WorkflowRunReport(wf.id, records, completed, aborted = true)
                }
                attempts++
                res = runCatching { executor(step.toolName, rendered) }
                    .getOrElse { ToolResult(false, "异常：${ErrorText.of(it, "执行失败")}") }
                if (res.ok) break
            }
            records += StepRunRecord(step.id, step.toolName, skipped = false, ok = res.ok, attempts = attempts, output = res.text)
            lastOk = res.ok
            lastOutput = res.text
            if (res.ok) {
                completed += step.id
            } else {
                // 若后续没有 IF_PREV_FAILED 分支兜底，则保留 checkpoint 并中止返回 failedStepId
                val hasFallbackBranch = ordered.any { it.id !in completed && it.condition == StepCondition.IF_PREV_FAILED }
                if (!hasFallbackBranch) {
                    return WorkflowRunReport(wf.id, records, completed, failedStepId = step.id)
                }
            }
        }
        return WorkflowRunReport(wf.id, records, completed)
    }

    fun runWorkflow(
        wf: AutomationWorkflow,
        variables: Map<String, String> = emptyMap(),
        permissionApprover: (ToolOrchestrator.PlanStep) -> Boolean = { !it.requiresConfirmation },
        executor: (toolName: String, input: String) -> ToolResult
    ): ToolOrchestrator.PlanReport {
        val plan = compilePlan(wf, variables)
        return ToolOrchestrator.executePlan(
            plan = plan,
            permissionApprover = permissionApprover,
            executor = executor
        )
    }

    fun toJson(a: AgentProfile): JSONObject = JSONObject()
        .put("id", a.id)
        .put("name", a.name)
        .put("systemPrompt", a.systemPrompt)
        .put("allowedTools", JSONArray(a.allowedTools))
        .put("preferredModel", a.preferredModel)
        .put("enabled", a.enabled)
        .put("updatedAtMs", a.updatedAtMs)

    fun parseAgent(o: JSONObject): AgentProfile? {
        val id = o.optString("id").trim()
        val name = o.optString("name").trim()
        if (id.isBlank() || name.isBlank()) return null
        val toolsArr = o.optJSONArray("allowedTools") ?: JSONArray()
        val tools = (0 until toolsArr.length()).mapNotNull {
            toolsArr.optString(it).takeIf { s -> s.isNotBlank() }
        }
        return AgentProfile(
            id = id,
            name = name,
            systemPrompt = o.optString("systemPrompt"),
            allowedTools = tools,
            preferredModel = o.optString("preferredModel"),
            enabled = o.optBoolean("enabled", true),
            updatedAtMs = o.optLong("updatedAtMs", 0L)
        )
    }

    fun toJson(w: AutomationWorkflow): JSONObject {
        val stepsArr = JSONArray()
        w.steps.forEach { s ->
            stepsArr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("toolName", s.toolName)
                    .put("inputTemplate", s.inputTemplate)
                    .put("domain", s.domain)
                    .put("risk", s.risk.name)
                    .put("timeoutMs", s.timeoutMs)
                    .put("maxRetries", s.maxRetries)
                    .put("dependsOn", JSONArray(s.dependsOn))
                    .put("condition", s.condition.name)
                    .put("conditionToken", s.conditionToken)
            )
        }
        return JSONObject()
            .put("schemaVersion", w.schemaVersion)
            .put("id", w.id)
            .put("name", w.name)
            .put("description", w.description)
            .put("trigger", w.trigger.name)
            .put("cronOrRule", w.cronOrRule)
            .put("steps", stepsArr)
            .put("enabled", w.enabled)
            .put("updatedAtMs", w.updatedAtMs)
    }

    fun parseWorkflow(o: JSONObject): AutomationWorkflow? {
        val version = o.optInt("schemaVersion", 1)
        if (version > SCHEMA_VERSION) return null
        val id = o.optString("id").trim()
        val name = o.optString("name").trim()
        if (id.isBlank() || name.isBlank()) return null
        val stepsArr = o.optJSONArray("steps") ?: JSONArray()
        val steps = (0 until stepsArr.length()).mapNotNull { i ->
            val so = stepsArr.optJSONObject(i) ?: return@mapNotNull null
            val toolName = so.optString("toolName").trim()
            if (toolName.isBlank()) return@mapNotNull null
            val risk = runCatching { Risk.valueOf(so.optString("risk", "SAFE")) }
                .getOrDefault(Risk.SAFE)
            val cond = runCatching { StepCondition.valueOf(so.optString("condition", "ALWAYS")) }
                .getOrDefault(StepCondition.ALWAYS)
            val depsArr = so.optJSONArray("dependsOn") ?: JSONArray()
            val deps = (0 until depsArr.length()).mapNotNull { j ->
                depsArr.optString(j).takeIf { it.isNotBlank() }
            }
            WorkflowStep(
                id = so.optString("id").ifBlank { "step_${i + 1}" },
                toolName = toolName,
                inputTemplate = so.optString("inputTemplate"),
                domain = so.optString("domain", "general"),
                risk = risk,
                timeoutMs = so.optLong("timeoutMs", 20_000L),
                maxRetries = so.optInt("maxRetries", 1).coerceIn(0, 2),
                dependsOn = deps,
                condition = cond,
                conditionToken = so.optString("conditionToken")
            )
        }
        val trigger = runCatching { TriggerType.valueOf(o.optString("trigger", "MANUAL")) }
            .getOrDefault(TriggerType.MANUAL)
        return AutomationWorkflow(
            id = id,
            name = name,
            description = o.optString("description"),
            trigger = trigger,
            cronOrRule = o.optString("cronOrRule"),
            steps = steps,
            enabled = o.optBoolean("enabled", true),
            updatedAtMs = o.optLong("updatedAtMs", 0L),
            schemaVersion = version
        )
    }
}
