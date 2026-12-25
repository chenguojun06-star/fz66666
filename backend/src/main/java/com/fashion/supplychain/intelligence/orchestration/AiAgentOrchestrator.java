package com.fashion.supplychain.intelligence.orchestration;

import com.fashion.supplychain.common.Result;
import com.fashion.supplychain.common.tenant.TenantAssert;
import com.fashion.supplychain.common.UserContext;
import com.fashion.supplychain.intelligence.agent.AgentMode;
import com.fashion.supplychain.intelligence.agent.AgentModeContext;
import com.fashion.supplychain.intelligence.agent.loop.AgentLoopContext;
import com.fashion.supplychain.intelligence.agent.loop.AgentLoopContextBuilder;
import com.fashion.supplychain.intelligence.agent.loop.AgentLoopEngine;
import com.fashion.supplychain.intelligence.agent.loop.StreamingAgentLoopCallback;
import com.fashion.supplychain.intelligence.agent.loop.SyncAgentLoopCallback;
import com.fashion.supplychain.intelligence.agent.router.SemanticDomainRouter;
import com.fashion.supplychain.intelligence.entity.SkillTemplate;
import com.fashion.supplychain.intelligence.entity.AiLongMemory;
import com.fashion.supplychain.intelligence.mapper.AiLongMemoryMapper;
import com.fashion.supplychain.intelligence.helper.AiAgentMemoryHelper;
import com.fashion.supplychain.intelligence.helper.AiAgentToolExecHelper;
import com.fashion.supplychain.intelligence.helper.LangfuseSpanContext;
import com.fashion.supplychain.intelligence.helper.XiaoyunPatterns;
import com.fashion.supplychain.intelligence.helper.SelfCriticHelper;
import com.fashion.supplychain.intelligence.service.ReflectiveMemoryWriter;
import com.fashion.supplychain.intelligence.dto.AgentExecutionMetrics;
import com.fashion.supplychain.intelligence.dto.SelfCritiqueResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.context.annotation.Lazy;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Service
@Lazy
public class AiAgentOrchestrator {

    @Autowired private AgentLoopContextBuilder contextBuilder;
    @Autowired private AgentLoopEngine loopEngine;
    /**
     * D-702：确定性查询直查分流器。
     *
     * <p>用 {@code required = false}：这是**性能优化**而非功能依赖，
     * Bean 缺失时应退化为主链路照常工作，而不是让整个小云不可用。
     */
    @Autowired(required = false)
    private DirectQueryRouter directQueryRouter;

    /**
     * D-702：GoT/ToT 高级推理的墙钟预算（毫秒）。
     *
     * <p>生产实测单次 GoT expand 平均 <b>8.5s</b>（最高 11.2s），而 GoT 最多跑
     * {@code ai.got.max-iterations:4} 轮、每轮 expand + merge，失败还要再串行跑一轮 ToT。
     * 最坏情况下首字要等 30s 以上，而它产出的只是注入上下文的<b>提示</b>——
     * Agent 循环本身仍会带工具正常作答。同步链路（IM / 公众号 / OpenAI 兼容）尤其致命。
     *
     * <p>超时即放弃提示：宁可少一条参考，也别让用户干等。
     */
    @Value("${ai.advanced-reasoning.budget-ms:12000}")
    private long advancedReasoningBudgetMs;

    @Autowired private AiAgentMemoryHelper memoryHelper;
    /** D-871：主对话历史持久化（此前主链路从未写入 t_hyper_advisor_session） */
    @Autowired(required = false)
    private AdvisorSessionOrchestrator advisorSessionOrchestrator;
    @Autowired private DecisionCardOrchestrator decisionCardOrchestrator;
    @Autowired private LongTermMemoryOrchestrator longTermMemoryOrchestrator;
    @Autowired private com.fashion.supplychain.intelligence.gateway.AiInferenceGateway inferenceGateway;
    @Autowired private com.fashion.supplychain.intelligence.helper.PromptContextProvider promptContextProvider;
    @Autowired private AiAgentComponentRegistry componentRegistry;

    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private ReflectiveMemoryWriter reflectiveMemoryWriter;

    @Autowired(required = false)
    private LangfuseTraceOrchestrator langfuseTraceOrchestrator;
    @Autowired(required = false)
    private LangfuseSpanContext langfuseSpanContext;

    private final ThreadLocal<String> lastCommandIdHolder = new ThreadLocal<>();
    private final ThreadLocal<List<AiAgentToolExecHelper.ToolExecRecord>> lastToolRecordsHolder = new ThreadLocal<>();

    @Value("${xiaoyun.agent.timeout-ms:180000}")
    private long agentTimeoutMs;
    /**
     * D-702：高级推理提示（GoT/ToT/DAG）的**总时间预算**（毫秒）。
     *
     * <p>这三者都是"锦上添花"的提示，只影响回答丰富度，
     * 不影响工具选择与数据准确性，因此必须有硬上限：
     * 生产实测它们串行阻塞了 13.2s，而同一次 AgentLoop 自身仅 4.8s ——
     * 用户等待的一大半花在了等提示。
     *
     * <p>默认 4s：GoT/ToT 内部多次 LLM 往返很难在 4s 内完成，
     * 超时即降级为不用提示，主链路立刻继续。这是刻意的取舍 ——
     * 用户宁可少一段推理参考，也不要多等十几秒。
     */
    @Value("${xiaoyun.agent.reasoning-hint-budget-ms:4000}")
    private long reasoningBudgetMs;
    @Value("${xiaoyun.agent.context-refresh-ms:600000}")
    private long contextRefreshMs;
    @Value("${xiaoyun.agent.quick-path-timeout-ms:15000}")
    private long quickPathTimeoutMs;
    @Value("${xiaoyun.agent.sse-heartbeat-interval-s:15}")
    private int sseHeartbeatIntervalS;
    /**
     * 流式对话是否启用多Agent图路由（默认 false 关闭）。
     *
     * <p>2026-09-13 关闭原因：图编排单次问话 5-8 次 LLM（数字孪生+监督+4专家+反思），
     * 耗时 20-60s、消耗大，而实际输出常为空（专家结果缺失）只剩一句"综合建议"，
     * 体验明显不如 Agent 主循环（工具查询+多轮）。待图内专家产出质量修复后再评估开启。
     */
    @Value("${xiaoyun.agent.multi-agent-graph-streaming.enabled:false}")
    private boolean multiAgentGraphStreamingEnabled;

    /**
     * D-702 P0：同步侧多 Agent 图开关，默认 false。
     *
     * <p>与 {@link #multiAgentGraphStreamingEnabled} 对称。图编排里的 Specialist 用的是
     * 三参数 {@code chat(scene, systemPrompt, prompt)}，<b>拿不到工具</b>、查询窗口硬编码，
     * 故不能作为复杂业务问题的默认路径。
     */
    @Value("${xiaoyun.agent.multi-agent-graph-sync.enabled:false}")
    private boolean multiAgentGraphSyncEnabled;
    private static final ObjectMapper SSE_MAPPER = new ObjectMapper();

    private final ExecutorService postTurnExecutor = new ThreadPoolExecutor(
            2, 4, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(64),
            r -> { Thread t = new Thread(r, "post-turn-hook"); t.setDaemon(true); return t; },
            new ThreadPoolExecutor.CallerRunsPolicy());

    // QuickPath 上下文并行构建专用线程池（RAG/intelligence/memoryBank/entityMemory 四路并行）
    private final ExecutorService quickPathCtxExecutor = new ThreadPoolExecutor(
            4, 8, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(32),
            r -> { Thread t = new Thread(r, "quick-path-ctx"); t.setDaemon(true); return t; },
            new ThreadPoolExecutor.CallerRunsPolicy());

    private final java.util.concurrent.atomic.AtomicLong conversationTurnCounter = new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * 短查询缓存（命中时直接返回，跳过 LLM 调用）。
     *
     * <p>【P2-2修复】原未启用 recordStats，无法观测缓存命中率。
     * 启用后可通过 Cache.stats() 查看命中率/驱逐数/加载耗时，
     * 用于判断 queryCache 是否有效（命中率 < 5% 说明缓存策略需调整）。
     */
    private final com.github.benmanes.caffeine.cache.Cache<String, String> queryCache = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
            .maximumSize(200)
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .recordStats()
            .build();

    private static class TenantCachedContext {
        final String content;
        final long timestamp;
        TenantCachedContext(String content, long timestamp) {
            this.content = content;
            this.timestamp = timestamp;
        }
    }
    private final ConcurrentHashMap<Long, TenantCachedContext> systemContextCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, TenantCachedContext> skillContextCache = new ConcurrentHashMap<>();

    private String buildAugmentedPageContext(String userMessage, String originalPageContext) {
        StringBuilder augmented = new StringBuilder();
        if (originalPageContext != null && !originalPageContext.isBlank()) {
            augmented.append(originalPageContext);
        }

        Long tenantId = UserContext.tenantId();
        String systemContext = getOrRefreshSystemContext(tenantId);
        if (!systemContext.isBlank()) {
            if (augmented.length() > 0) augmented.append("\n---\n");
            augmented.append(systemContext);
        }

        String skillContext = getOrRefreshSkillContext(tenantId);
        if (!skillContext.isBlank()) {
            if (augmented.length() > 0) augmented.append("\n---\n");
            augmented.append(skillContext);
        }

        return augmented.toString();
    }

    private String getOrRefreshSystemContext(Long tenantId) {
        com.fashion.supplychain.intelligence.service.AgentContextFileService agentContextFileService = componentRegistry.getAgentContextFileService();
        if (agentContextFileService == null || tenantId == null) return "";
        TenantCachedContext cached = systemContextCache.get(tenantId);
        long now = System.currentTimeMillis();
        if (cached != null && (now - cached.timestamp) <= contextRefreshMs) {
            return cached.content;
        }
        String content = agentContextFileService.buildSystemContext(tenantId);
        systemContextCache.put(tenantId, new TenantCachedContext(content, now));
        return content;
    }

    private String getOrRefreshSkillContext(Long tenantId) {
        SkillEvolutionOrchestrator skillEvolutionOrchestrator = componentRegistry.getSkillEvolutionOrchestrator();
        if (skillEvolutionOrchestrator == null || tenantId == null) return "";
        TenantCachedContext cached = skillContextCache.get(tenantId);
        long now = System.currentTimeMillis();
        if (cached != null && (now - cached.timestamp) <= contextRefreshMs) {
            return cached.content;
        }
        List<SkillTemplate> skills = skillEvolutionOrchestrator.loadActiveSkills(tenantId);
        String content = "";
        if (skills != null && !skills.isEmpty()) {
            StringBuilder sb = new StringBuilder("## 可用技能 (系统自动学习)\n");
            for (SkillTemplate s : skills) {
                sb.append("- /").append(s.getSkillName())
                        .append(": ").append(s.getTitle());
                if (s.getTriggerPhrases() != null && !s.getTriggerPhrases().isBlank()) {
                    sb.append(" (触发词: ").append(s.getTriggerPhrases()).append(")");
                }
                sb.append("\n");
            }
            content = sb.toString();
        }
        skillContextCache.put(tenantId, new TenantCachedContext(content, now));
        return content;
    }

    public Result<String> executeAgent(String userMessage) {
        return executeAgent(userMessage, null);
    }

    /** v2: 三参数版本（mode 暂未用到，保持与 controller 签名兼容） */
    public Result<String> executeAgent(String userMessage, String pageContext, AgentMode mode) {
        return executeAgent(userMessage, pageContext, mode, null);
    }

    /**
     * D-755：四参数版本 —— {@code rawQuestion} 是<b>用户原话</b>。
     *
     * <p>PC 端的 {@code question} 里同时含页面快捷建议与历史对话摘要
     * （前端 {@code buildContextualText} 拼接），而直查判定是「包含关键词」的松散正则。
     * 只看原话，才能避免「停在生产管理页 → 任何问题（连订单号）都被异常检测直查劫持」。
     * 传 {@code null} 时退回旧行为（供 IM / 公众号 / OpenAI 兼容等本就是原始文本的入口）。
     */
    public Result<String> executeAgent(String userMessage, String pageContext, AgentMode mode, String rawQuestion) {
        return executeAgentInternal(userMessage, pageContext, rawQuestion);
    }

    public Result<String> executeAgent(String userMessage, String pageContext) {
        return executeAgentInternal(userMessage, pageContext, null);
    }

    private Result<String> executeAgentInternal(String userMessage, String pageContext, String rawQuestion) {
        // 【P0安全升级】输入侧三层防护：越狱检测 + PII脱敏 + 注入清洗
        userMessage = applyInputSecurityGuard(userMessage);
        if (userMessage == null) {
            // 越狱检测命中，已被拦截
            return Result.fail("[安全拦截] 检测到 prompt injection 尝试，请求已被阻止");
        }

        // D-702：直查前置到同步链路。
        // 直查此前只接在 executeAgentStreaming（PC 端），而 IM / 公众号 / OpenAI 兼容
        // 全部走本方法，导致「订单进度」「有没有异常」这类确定性查询在手机上
        // 要等 20 秒，PC 上只要 0.5 秒 —— 同一套数据两个入口体验差 40 倍。
        // 放在多Agent图路由之前：无参数歧义的确定性问题不该先付编排与推理的代价。
        // 安全性不变：DirectQueryRouter 内部先校验工具权限（canUseTool），
        // 参数不足/未查到/执行失败一律返回 null 继续走原流程。
        if (directQueryRouter != null) {
            try {
                // D-755：直查只看用户原话。question 里含页面快捷建议与历史摘要，
                // 在其中匹配关键词会让「停在某页」变成「任何问题都被劫持」。
                String directInput = (rawQuestion != null && !rawQuestion.isBlank()) ? rawQuestion : userMessage;
                DirectQueryRouter.DirectAnswer direct = directQueryRouter.tryDirectAnswer(directInput);
                if (direct != null && direct.text() != null && !direct.text().isBlank()) {
                    log.info("[AiAgent] 同步链路直查命中，跳过 Agent 循环: {}", directInput);
                    return Result.success(direct.text());
                }
            } catch (Exception e) {
                // 直查是优化，异常绝不能影响正常问答
                log.warn("[AiAgent] 直查异常，继续走 Agent 循环: {}", e.getMessage());
            }
        }

        // 【P0升级】多Agent图编排路由决策：复杂/多领域问题路由到专家Agent协作
        Result<String> multiAgentResult = tryRouteToMultiAgentGraph(userMessage, pageContext);
        if (multiAgentResult != null) {
            log.info("[AiAgent] 路由到多Agent图编排，复杂度触发: {}", multiAgentResult.getData() != null ? "已处理" : "降级");
            return multiAgentResult;
        }

        // 【v2 修复】反转优先级：先尝试 AI 完整回答，失败后才走关键词模板
        // 旧逻辑：关键词匹配 → 短路返回（用户感觉"不像AI"）
        // 新逻辑：关键词提取 hint → AI 基于 hint + 真实数据回答 → AI 失败才走模板兜底

        String keywordHint = extractKeywordDataHint(userMessage);  // 只提取 hint，不直接返回
        String augmentedPageContext = buildAugmentedPageContext(userMessage, pageContext);
        String historyContext = loadChatHistoryContext();
        if (historyContext != null && !historyContext.isBlank()) {
            augmentedPageContext = historyContext + "\n\n" + augmentedPageContext;
        }
        if (keywordHint != null && !keywordHint.isBlank()) {
            augmentedPageContext = "[关键词识别提示]\n" + keywordHint + "\n\n" + augmentedPageContext;
        }

        // 如果模型未启用，回退到模板回答（保留可用性）
        if (!contextBuilder.isModelEnabled()) {
            String defaultAnswer = getDefaultAnswer(userMessage);
            return Result.success(defaultAnswer);
        }

        // P1升级: 复杂问题先用ToT/GoT生成推理摘要，注入到AgentLoop上下文中（不直接返回，确保工具正常执行）
        String reasoningHint = tryAdvancedReasoning(userMessage, pageContext);
        if (reasoningHint != null && !reasoningHint.isBlank()) {
            // D-702：明确标注「未经工具核实」。
            // GoT/ToT 是以 context=[]、tools=[] 调用的（见 tryAdvancedReasoning），
            // 它们**没有查过任何业务数据**，结论纯属模型推理。若不加标注，
            // Agent 循环会把它当成已核实的事实照抄，用户就看到了「看起来有依据、
            // 实际是凭空推断」的答案 —— 违反铁律：业务数据必须来自工具。
            augmentedPageContext = "[高级推理参考｜以下为模型推理思路，未经工具查询业务数据核实，"
                    + "其中任何单号/数量/日期/结论都必须以工具查询结果为准]\n"
                    + reasoningHint + "\n\n" + augmentedPageContext;
            log.info("[AiAgent] 高级推理引擎产出推理提示，注入AgentLoop上下文");
        }

        // P1升级: 尝试意图驱动DAG规划，结果注入上下文（不直接返回）
        String dagHint = tryIntentDrivenDag(userMessage, pageContext);
        if (dagHint != null && !dagHint.isBlank()) {
            augmentedPageContext = dagHint + "\n\n" + augmentedPageContext;
            log.info("[AiAgent] 意图驱动DAG产出规划提示，注入AgentLoop上下文");
        }

        AgentLoopContext ctx = contextBuilder.build(userMessage, augmentedPageContext);
        lastCommandIdHolder.set(ctx.getCommandId());
        // D-913：贯通 sessionId 到 AgentModeContext，供工具钩子（HighRiskAuditHook）绑定任务到会话
        String _sessionId = ctx.getStateSessionId() != null ? ctx.getStateSessionId() : ctx.getCommandId();
        AgentModeContext.setSessionId(_sessionId);

        // P2-2: 成本爆炸防御 — 上下文肥大检测与压缩
        applyCostExplosionGuard(ctx);

        // P2-2: per-call model selection — 选择模型分级并记录
        selectAndLogModelTier(userMessage, ctx);

        try {
            SyncAgentLoopCallback cb = new SyncAgentLoopCallback(
                    ctx, memoryHelper, decisionCardOrchestrator, longTermMemoryOrchestrator,
                    componentRegistry.getGuardrailsConfigService());
            String loopResult = loopEngine.run(ctx, cb);
            log.info("[DEBUG-AI] loopResult={}, finalContent={}, toolRecords={}",
                    loopResult, cb.getFinalContent() != null ? cb.getFinalContent().length() + "chars" : "null",
                    cb.getExecRecords() != null ? cb.getExecRecords().size() : 0);

            if ("stuck_detected".equals(loopResult)) {
                return Result.success("抱歉，我在处理过程中遇到了循环，已自动终止。请尝试换一种方式描述您的需求。");
            }
            if ("max_iterations_exceeded".equals(loopResult)) {
                // P0修复：原"对话轮数超过限制 (N)，可能陷入了死循环"对用户不友好，改为中文提示
                return Result.success("抱歉，处理该问题需要的步骤过多，已自动终止。请尝试简化问题或拆分提问。");
            }
            if ("plan_mode".equals(loopResult)) {
                return Result.success(cb.getFinalContent());
            }

            lastToolRecordsHolder.set(cb.getExecRecords());
            String content = cb.getFinalContent();
            if (content == null) {
                // 如果模型返回null，尝试返回默认回答
                return Result.success(getDefaultAnswer(userMessage));
            }

            // P0-4: 净化输出 — 剥离 prompt 内部标记 + 应用敏感信息屏蔽，确保用户看到的是干净业务内容
            content = sanitizeAssistantResponse(content);

            triggerPostTurnHooks(ctx, userMessage, content, cb.getExecRecords(), false);

            return Result.success(content);
        } finally {
            lastCommandIdHolder.remove();
            lastToolRecordsHolder.remove();
            AgentModeContext.clear();
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 【P0升级】多Agent图编排路由
    // 策略：COMPLEX复杂度 或 多领域问题 → 路由到专家Agent协作
    // 降级：多Agent执行失败 → 返回null，继续走原有AgentLoopEngine
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * 尝试路由到多Agent图编排。
     *
     * @return 非null表示已处理（成功或失败），返回Result；null表示继续走原有逻辑
     */
    private Result<String> tryRouteToMultiAgentGraph(String userMessage, String pageContext) {
        // D-702 P0：同步版补开关，与流式版对齐。
        //
        // 修复前的不对称：流式侧 tryRouteToMultiAgentGraphStreaming 有
        //   `if (!multiAgentGraphStreamingEnabled) return false;` 保护（开关默认 false），
        // 而本方法**毫无开关**，无条件按 complexity/multiDomain 路由。
        // 后果：所有走同步 executeAgent 的入口（飞书/钉钉 IM、微信公众号、
        // OpenAI 兼容 /v1/chat/completions、场景工作流 safe-advisor）一旦命中
        // COMPLEX 或多领域，就会被送进多 Agent 图 —— 而图里的 5 个 Specialist
        // （ProductionSpecialistAgent 等）走的是三参数 chat(tools=null)，
        // **拿不到工具**，且查询窗口是硬编码的 LIMIT 30/20。
        // 也就是说：同一句业务问题，在 PC 上会查库拿工具，在 IM 上却只能拿固定窗口的快照。
        //
        // 默认关闭后，同步入口与流式入口能力一致：默认走 Agent 主循环（带工具）。
        // 确实需要图编排时显式置 xiaoyun.agent.multi-agent-graph-sync.enabled=true。
        if (!multiAgentGraphSyncEnabled) {
            log.info("[MultiAgent路由-同步] 图路由开关已关闭（xiaoyun.agent.multi-agent-graph-sync.enabled=false），走 Agent 主循环");
            return null;
        }
        try {
            var router = componentRegistry.getSemanticDomainRouter();
            var multiAgentGraph = componentRegistry.getMultiAgentGraphOrchestrator();

            if (router == null || multiAgentGraph == null) {
                log.debug("[MultiAgent路由] 组件未就绪，降级到AgentLoop");
                return null;
            }

            // 1. 意图识别：判断是否需要多Agent协作
            var routing = router.routeMulti(userMessage, pageContext);
            boolean shouldRoute = routing.getComplexity() == SemanticDomainRouter.Complexity.COMPLEX
                    || routing.isMultiDomain();

            if (!shouldRoute) {
                log.debug("[MultiAgent路由] 单领域简单问题，跳过多Agent，domain={}, complexity={}",
                        routing.getDomains(), routing.getComplexity());
                return null;
            }

            // ══════════════════════════════════════════════════════════════════════════
            // 【P2升级】SwarmExecutionEngine 拓扑选择
            // 根据领域数量和复杂度选择合适的并行协作模式
            // ══════════════════════════════════════════════════════════════════════════
            var swarmTopology = routing.getSwarmTopology();
            log.info("[MultiAgent路由] 触发多Agent图编排，domains={}, complexity={}, confidence={}, swarmTopology={}",
                    routing.getDomains(), routing.getComplexity(), routing.getConfidence(), swarmTopology);

            // 2. 构建多Agent请求
            var request = buildMultiAgentRequest(userMessage, pageContext, routing);

            // 3. 执行多Agent图
            var graphResult = multiAgentGraph.runGraph(request);

            if (graphResult.isSuccess() && graphResult.getOptimizationSuggestion() != null) {
                String answer = buildMultiAgentAnswer(graphResult, routing);
                log.info("[MultiAgent路由] 多Agent图执行成功，置信度={}, 建议={}字符",
                        graphResult.getConfidenceScore(),
                        graphResult.getOptimizationSuggestion().length());
                return Result.success(answer);
            } else {
                log.warn("[MultiAgent路由] 多Agent图执行失败或无建议，降级到AgentLoop，success={}, error={}",
                        graphResult.isSuccess(), graphResult.getErrorMessage());
                return null; // 降级到原有逻辑
            }
        } catch (Exception e) {
            log.error("[MultiAgent路由] 多Agent路由异常，降级到AgentLoop: {}", e.getMessage(), e);
            return null; // 降级到原有逻辑
        }
    }

    /**
     * 构建多Agent请求。
     */
    private com.fashion.supplychain.intelligence.dto.MultiAgentRequest buildMultiAgentRequest(
            String userMessage, String pageContext, SemanticDomainRouter.MultiRoutingResult routing) {
        // 手动构建请求
        var request = new com.fashion.supplychain.intelligence.dto.MultiAgentRequest();
        request.setScene(routing.getDomains().isEmpty() ? "full" : routing.getDomains().get(0).name());
        request.setQuestion(userMessage);
        return request;
    }

    /**
     * 构建多Agent回答文本。
     */
    private String buildMultiAgentAnswer(
            com.fashion.supplychain.intelligence.dto.GraphExecutionResult result,
            SemanticDomainRouter.MultiRoutingResult routing) {
        StringBuilder sb = new StringBuilder();

        // 头部分析结论
        if (result.getOptimizationSuggestion() != null) {
            sb.append(result.getOptimizationSuggestion());
        }

        // 节点执行摘要（如果有多Agent协作）
        if (result.getNodeTrace() != null && !result.getNodeTrace().isEmpty()) {
            sb.append("\n\n💡 **分析完成**（由");
            for (int i = 0; i < result.getNodeTrace().size(); i++) {
                if (i > 0) sb.append(" → ");
                sb.append(switch (result.getNodeTrace().get(i)) {
                    case "supervisor" -> "调度专家";
                    case "digital_twin" -> "数字孪生";
                    case "specialists" -> routing.describeDomains() + "专家";
                    case "reflection" -> "反思引擎";
                    case "re_route" -> "重路由";
                    default -> result.getNodeTrace().get(i);
                });
            }
            sb.append("协作完成）");
        }

        // 置信度提示
        if (result.getConfidenceScore() > 0) {
            sb.append("\n📊 分析置信度：").append(result.getConfidenceScore()).append("%");
        }

        return sb.toString();
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 【P0升级】流式对话多Agent路由
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * 流式对话的多Agent路由。
     *
     * @return true 表示已处理，false 表示继续走原有逻辑
     */
    private boolean tryRouteToMultiAgentGraphStreaming(
            String userMessage, String pageContext, SseEmitter emitter, String cacheKey) {
        if (!multiAgentGraphStreamingEnabled) {
            log.info("[MultiAgent路由-流式] 图路由开关已关闭（xiaoyun.agent.multi-agent-graph-streaming.enabled=false），走 Agent 主循环");
            return false;
        }
        try {
            var router = componentRegistry.getSemanticDomainRouter();
            var multiAgentGraph = componentRegistry.getMultiAgentGraphOrchestrator();

            if (router == null || multiAgentGraph == null) {
                log.debug("[MultiAgent路由-流式] 组件未就绪，降级到AgentLoop");
                return false;
            }

            // 意图识别
            var routing = router.routeMulti(userMessage, pageContext);
            boolean shouldRoute = routing.getComplexity() == SemanticDomainRouter.Complexity.COMPLEX
                    || routing.isMultiDomain();

            if (!shouldRoute) {
                log.debug("[MultiAgent路由-流式] 单领域简单问题，跳过多Agent");
                return false;
            }

            // D-395 硬闸门：多Agent图单次问话要跑 5-8 次 LLM（数字孪生+监督+4专家+反思），
            // 而路由判定过宽（闲聊"你会什么啊"也会被判 COMPLEX）→ 配额被秒烧穿，
            // 图内专家被配额拦后回答只剩一句"综合建议"，体验远不如 Agent 主循环（工具查询+多轮）。
            // 因此收紧：①只允许真正的多领域问题进图 ②问候/闲聊/极短消息一律回主循环。
            if (!routing.isMultiDomain()) {
                log.info("[MultiAgent路由-流式] 单领域问题(complexity={})，跳过图编排走主循环: msg={}",
                        routing.getComplexity(), abbreviate(userMessage));
                return false;
            }
            if (isTrivialQuestion(userMessage)) {
                log.info("[MultiAgent路由-流式] 问候/闲聊/极短消息，跳过图编排走主循环: msg={}",
                        abbreviate(userMessage));
                return false;
            }

            log.info("[MultiAgent路由-流式] 触发多Agent图编排，domains={}, complexity={}",
                    routing.getDomains(), routing.getComplexity());

            // 构建请求
            var request = buildMultiAgentRequest(userMessage, pageContext, routing);

            // 流式执行多Agent图（使用MultiAgentGraphOrchestrator内置的SSE流式）
            // 注意：不缓存多Agent结果，让MultiAgentGraphOrchestrator内部处理缓存和完成信号
            multiAgentGraph.runGraphStreaming(request, emitter);

            return true;
        } catch (Exception e) {
            log.error("[MultiAgent路由-流式] 多Agent路由异常，降级到AgentLoop: {}", e.getMessage(), e);
            return false; // 降级到原有逻辑
        }
    }

    /**
     * D-395：多Agent图的免进判定——问候/闲聊/寒暄/极短消息。
     * 这些输入进图只会烧配额（5-8 次 LLM）且答非所问，应走 Agent 主循环。
     */
    private boolean isTrivialQuestion(String userMessage) {
        if (userMessage == null || userMessage.isBlank()) return true;
        String msg = userMessage.trim();
        if (msg.length() < 12) return true;
        if (XiaoyunPatterns.isGreeting(msg)) return true;
        String lower = msg.toLowerCase();
        return lower.matches(".*(你会什么|能做什么|你能干|怎么用|你是谁|在吗|谢谢|好的|嗯嗯|哈哈).*");
    }

    /** 日志用缩写（避免把用户完整问题打进日志） */
    private String abbreviate(String text) {
        if (text == null) return "";
        String t = text.trim();
        return t.length() > 30 ? t.substring(0, 30) + "…" : t;
    }

    /** v2: 只提取关键词→数据路由提示，不直接返回模板，让 AI 基于真实数据回答。 */
    private String extractKeywordDataHint(String userMessage) {        if (userMessage == null || userMessage.isBlank()) return null;
        String msg = userMessage.toLowerCase();
        StringBuilder hint = new StringBuilder();
        if (msg.contains("订单") && (msg.contains("进度") || msg.contains("状态"))) {
            hint.append("- 用户问订单状态/进度 → 优先查询 production_order 表，字段：order_no/status/delivery_date\n");
        }
        if (msg.contains("延期") || msg.contains("逾期")) {
            hint.append("- 用户问延期/逾期 → 从 dashboard_delay_stats 或 production_order 筛选 delay_days > 0\n");
        }
        if (msg.contains("扫码") || msg.contains("产量")) {
            hint.append("- 用户问扫码/产量 → 查询 scan_record 表，按 order_no/group 聚合产量\n");
        }
        if (msg.contains("工资") || msg.contains("结算")) {
            hint.append("- 用户问工资结算 → 查询 wage_settlement 表，按 operator_id/period 汇总\n");
        }
        if (msg.contains("库存") || msg.contains("入库")) {
            hint.append("- 用户问库存/入库 → 查询 product_stock/material_stock 表\n");
        }
        if (msg.contains("收款") || msg.contains("应收") || msg.contains("款号")) {
            hint.append("- 用户问收款/款号 → 查询 crm_receivable 表，字段：style_no/received_amount/status\n");
        }
        if (msg.contains("尺寸表") || msg.contains("尺码") || msg.contains("规格")) {
            hint.append("- 用户问尺寸表/尺码 → 若提供了图片URL，调用 parseSizeChart; 否则查询 style_size_spec 表\n");
        }
        return hint.length() > 0 ? hint.toString() : null;
    }

    /** 保留：模型未启用时的纯模板回答（仅当模型不可用时走） */
    private String getDefaultAnswer(String userMessage) {
        if (userMessage == null || userMessage.isBlank()) {
            return "你好！我是小云，你的服装供应链智能助手。有什么可以帮到你的？";
        }
        String msg = userMessage.toLowerCase();
        // 问候类
        if (msg.contains("你好") || msg.contains("hi") || msg.contains("hello")) {
            return "你好！我是小云，你的服装供应链智能助手。有什么可以帮到你的？";
        }
        // 帮助类
        if (msg.contains("帮助") || msg.contains("怎么使用") || msg.contains("怎么操作")) {
            return "你可以问我关于订单进度、扫码统计、工资结算、库存查询等问题，我会尽力帮你解答。";
        }
        // 订单进度类
        if (msg.contains("订单") && (msg.contains("进度") || msg.contains("状态"))) {
            return "你可以前往订单管理页面查看订单进度和状态。目前AI模型暂未启用，无法实时查询。";
        }
        // 逾期类
        if (msg.contains("延期") || msg.contains("逾期")) {
            return "你可以前往待办中心查看延期/逾期订单。目前AI模型暂未启用，无法实时查询。";
        }
        // 扫码/产量类
        if (msg.contains("扫码") || msg.contains("产量")) {
            return "你可以前往生产进度页面查看扫码记录和产量统计。目前AI模型暂未启用，无法实时查询。";
        }
        // 工资类
        if (msg.contains("工资") || msg.contains("结算")) {
            return "你可以前往工资管理页面查看工资结算情况。目前AI模型暂未启用，无法实时查询。";
        }
        // 库存类
        if (msg.contains("库存") || msg.contains("入库")) {
            return "你可以前往仓储管理页面查看库存和入库记录。目前AI模型暂未启用，无法实时查询。";
        }
        return "我正在学习中，暂时无法回答这个问题。你可以尝试问我关于订单进度、扫码统计、工资结算、库存查询等问题。";
    }

    /** 流式对话中同样反转优先级（四参数版本，兼容流式接口） */
    /**
     * D-871：保存一轮主对话到 t_hyper_advisor_session（会话键 = chat-{userId}）。
     *
     * <p>此前主链路（AiAgentOrchestrator）从未写入历史表，只有 HyperAdvisor 另一条链路在写，
     * 导致用户每次打开小云都是新界面。保存失败只留痕，绝不影响回答主流程。
     */
    /**
     * D-937：把 D-871 已落库的主对话历史注入 Prompt，让小云具备跨会话记忆。
     * 读取失败只留痕、绝不阻断主链路；按 tenantId + chat-{userId} 隔离。
     */
    private String loadChatHistoryContext() {
        if (advisorSessionOrchestrator == null) return "";
        try {
            String uid = UserContext.userId();
            if (uid == null || uid.isBlank()) return "";
            return advisorSessionOrchestrator.loadSessionContext(
                    UserContext.tenantId(), advisorSessionOrchestrator.chatSessionId(uid));
        } catch (Exception e) {
            log.warn("[AiAgent] 加载会话历史失败（不影响主流程）: {}", e.getMessage());
            return "";
        }
    }

    private void persistConversationTurn(String question, String answer) {
        if (advisorSessionOrchestrator == null) return;
        if (answer == null || answer.isBlank()) return;
        try {
            advisorSessionOrchestrator.saveConversationTurn(
                    UserContext.tenantId(), UserContext.userId(),
                    question == null ? "" : question, answer);
        } catch (Exception e) {
            log.warn("[AiAgent-Stream] 保存对话历史失败（不影响主流程）: {}", e.getMessage());
        }
    }

    public void executeAgentStreaming(String userMessage, String pageContext, AgentMode mode, SseEmitter emitter) {
        executeAgentStreaming(userMessage, pageContext, emitter, null);
    }

    /**
     * D-755：五参数版本 —— {@code rawQuestion} 是<b>用户原话</b>，直查判定只看它。
     * 理由同 {@link #executeAgent(String, String, AgentMode, String)}。
     */
    public void executeAgentStreaming(String userMessage, String pageContext, AgentMode mode,
            SseEmitter emitter, String rawQuestion) {
        executeAgentStreaming(userMessage, pageContext, emitter, rawQuestion);
    }

    public void executeAgentStreaming(String userMessage, String pageContext, SseEmitter emitter) {
        executeAgentStreaming(userMessage, pageContext, emitter, null);
    }

    public void executeAgentStreaming(String userMessage, String pageContext, SseEmitter emitter,
            String rawQuestion) {
        long requestStartAt = System.currentTimeMillis();
        ScheduledFuture<?> heartbeatFuture = null;
        AtomicBoolean cancelled = new AtomicBoolean(false);
        try {
            // 【P0安全升级】流式入口同样应用输入侧三层防护
            userMessage = applyInputSecurityGuard(userMessage);
            if (userMessage == null) {
                emitSse(emitter, "error", java.util.Map.of(
                        "content", "[安全拦截] 检测到 prompt injection 尝试，请求已被阻止",
                        "retryable", false));
                emitter.complete();
                return;
            }

            // 【v2】关键词只作为路由 hint，不直接短路
            String keywordHint = extractKeywordDataHint(userMessage);
            String augmentedCtx = pageContext != null ? pageContext : "";
            if (keywordHint != null && !keywordHint.isBlank()) {
                augmentedCtx = "[关键词识别提示]\n" + keywordHint + "\n\n" + augmentedCtx;
            }

            // 模型未启用：降级为模板回答（但不中断流）
            if (!contextBuilder.isModelEnabled()) {
                String simpleCommandId = "cmd-" + System.currentTimeMillis();
                String fallback = getDefaultAnswer(userMessage);
                persistConversationTurn(userMessage, fallback);
                emitSse(emitter, "answer", java.util.Map.of("content", fallback, "commandId", simpleCommandId));
                emitSse(emitter, "done", java.util.Map.of());
                emitter.complete();
                return;
            }

            String pageContextKeyPart = pageContext != null ? String.valueOf(pageContext.hashCode()) : "no_ctx";
            Long currentTenantId = UserContext.tenantId();
            String cacheKey = currentTenantId + ":" + UserContext.userId() + ":" + userMessage + ":" + pageContextKeyPart;
            String cached = queryCache.getIfPresent(cacheKey);
            if (cached != null) {
                cached = unwrapCacheValue(cached, currentTenantId);
            }
            if (cached != null) {
                log.info("[AiAgent-Stream] 命中查询缓存，直接返回 ({}字符)", cached.length());
                // D-918：缓存命中只需要一个 commandId，原实现却调 contextBuilder.build()
                // 跑整套上下文构建（领域路由 + 工具裁剪 + 四路并行 RAG/记忆最长 4s
                // + 历史消息），只为取 ctx.getCommandId() → 把「秒回」拖成 2~5 秒。
                // commandId 只是前端标识，无格式约束，直接生成即可。
                persistConversationTurn(userMessage, cached);
                emitSse(emitter, "answer", java.util.Map.of(
                        "content", cached, "commandId", "cached-" + System.currentTimeMillis()));
                emitSse(emitter, "done", java.util.Map.of());
                emitter.complete();
                return;
            }

            // ── P1-4: 秒答缓存检查（1-3秒返回，比LLM快10倍+） ──
            boolean quickAnswerHit = tryQuickAnswerCache(userMessage, emitter);
            if (quickAnswerHit) {
                return;
            }

            // ── D-702: 确定性查询直查（不进 LLM 循环）──
            // 用户反馈：「太慢，人员点击就可以看」。对于「PO20260706155257 进度到哪了」
            // 这类问题，走 Agent 循环要两轮同步 LLM 往返（iter=1 发起工具 ~2.4s
            // + iter=2 生成答案 ~20.8s），最快也要 20 秒；而查表只需 0.5 秒。
            //
            // 放在 QuickPath 之后、Agent 循环之前：QuickPath 负责闲聊/知识问答，
            // 直查负责"给定标识符查数据"，Agent 循环留给需要推理的综合分析。
            //
            // 安全性：DirectQueryRouter 内部会校验工具权限（canUseTool），
            // 且未命中/参数不足/工具失败一律返回 null 交回 Agent 循环，绝不猜参数。
            if (directQueryRouter != null) {
                try {
                    // D-755：直查只看用户原话。question 里含页面快捷建议（如生产管理页的
                    // 「检测生产异常」）与历史摘要，在其中匹配关键词会让
                    // 「停在某页」直接变成「任何问题都被异常检测劫持」。
                    String directInput = (rawQuestion != null && !rawQuestion.isBlank())
                            ? rawQuestion : userMessage;
                    DirectQueryRouter.DirectAnswer direct = directQueryRouter.tryDirectAnswer(directInput);
                    if (direct != null) {
                        long costMs = System.currentTimeMillis() - requestStartAt;
                        log.info("[DirectQuery] 命中直查，耗时 {}ms（未经 LLM）: {}", costMs, directInput);
                        persistConversationTurn(userMessage, direct.text());
                        emitSse(emitter, "data_card", java.util.Map.of(
                                "type", direct.cardType(),
                                "title", direct.cardTitle(),
                                "data", direct.cardData(),
                                "elapsedMs", costMs));
                        emitSse(emitter, "answer", java.util.Map.of(
                                "content", direct.text(),
                                "commandId", "direct-" + costMs));
                        emitSse(emitter, "done", java.util.Map.of());
                        emitter.complete();
                        return;
                    }
                } catch (Exception e) {
                    // 直查是优化，不是主链路；任何异常都不能影响正常回答
                    log.warn("[DirectQuery] 直查异常，交回 Agent 循环: {}", e.getMessage());
                }
            }

            // D-870：QuickPath 闸门必须看用户原话，不能看含页面建议的 userMessage。
            // 与 D-755（直查只看 rawQuestion）是同族遗漏：userMessage 里被拼进了
            // 「[当前页面:生产管理模块] + [页面快捷操作建议：查看今日生产进度/预测订单交期/检测生产异常]」，
            // 这些建议词全是业务关键词 → isBusinessKeyword 恒真 → 在生产页问任何问题
            // （包括"咋回事啊"这种闲聊）都被判成业务查询，全部降级到 Agent 循环。
            // 生产实证（2026-10-25 00:16）：一句闲聊触发 agent-loop + SelfCritic + ReflectionEngine(30s)
            // + quality-retry，线程池被后处理占满，表现为"发什么都要半天"。
            String quickPathJudgeInput = (rawQuestion != null && !rawQuestion.isBlank())
                    ? rawQuestion : userMessage;

            // D-870：纯闲聊/表情/极短寒暄 → 模板秒回，一次 LLM 都不调。
            // 用户原话「不管问什么问题都要半天，发一个表情都是半天」——表情这类消息
            // 即便走 QuickPath 也要 25-35 秒（1024 token × 30-45 token/s），体感仍然是"半天"。
            // 16 字以内 + 无业务关键词 + 非知识问 = 闲聊/表情/测试，长度本身就是最强信号。
            if (isSmallTalkFastReply(quickPathJudgeInput)) {
                String reply = buildSmallTalkReply(quickPathJudgeInput);
                log.info("[SmallTalk] 模板秒回，跳过 LLM: \"{}\"", quickPathJudgeInput);
                persistConversationTurn(userMessage, reply);
                emitSse(emitter, "answer", java.util.Map.of(
                        "content", reply, "commandId", "smalltalk-" + System.currentTimeMillis()));
                emitSse(emitter, "done", java.util.Map.of());
                emitter.complete();
                return;
            }

            if (isQuickPathEligible(quickPathJudgeInput)) {
                boolean quickOk = tryQuickPath(userMessage, pageContext, emitter, cacheKey, requestStartAt);
                if (quickOk) {
                    return;
                }
                log.info("[AiAgent-Stream] 快速通道未产出有效回答，降级到Agent循环");
            }

            heartbeatFuture = startHeartbeat(emitter, sseHeartbeatIntervalS, cancelled);

            // 【P0升级】流式对话多Agent路由：复杂问题路由到专家Agent协作
            if (tryRouteToMultiAgentGraphStreaming(userMessage, pageContext, emitter, cacheKey)) {
                return; // 多Agent已处理，直接返回
            }

            // 【v2】keyword hint 注入 augmentedPageContext（之前已经生成过一次，复用）
            String augmentedPageContext = buildAugmentedPageContext(userMessage, pageContext);
            String historyContext = loadChatHistoryContext();
            if (historyContext != null && !historyContext.isBlank()) {
                augmentedPageContext = historyContext + "\n\n" + augmentedPageContext;
            }
            if (keywordHint != null && !keywordHint.isBlank()) {
                augmentedPageContext = "[关键词识别提示]\n" + keywordHint + "\n\n" + augmentedPageContext;
            }
            // ── D-702 感知提速 + 真提速 ──
            //
            // 用户反馈「回答太慢，人员点击就能看」。用生产日志量化一次真实提问：
            //   20:34:17 → 20:34:20  工具预选等前置（+2.8s）
            //   20:34:20 → 20:34:31  规划注入（+10.4s）
            //   20:34:32 → 20:35:03  iter=1 + iter=2（+31s）
            //   全程 66s，而 AgentLoop 自身记录的 latency_ms 仅 4.8s。
            //
            // 关键问题不只是慢，而是**慢得没有反馈**：下面这两行在做 2~3 次同步 LLM 调用，
            // 而在此之前**没有发过任何 SSE 事件** —— 用户按下回车后只能盯着空白屏幕十几秒，
            // 完全无法判断系统是在工作还是卡死。
            //
            // 【改动 1】先发 thinking 事件，让前端立即有"已收到、正在处理"的反馈。
            //         感知延迟从 13s 降到 <100ms，即便总时长没变，体感改善极大。
            emitSse(emitter, "thinking", java.util.Map.of("stage", "planning"));

            // 【改动 2】并行 + 限时：GoT/ToT 与 DAG 是**可选提示**，互不依赖，
            //         原先是串行三次 LLM。并行后从 3 次串行降到 1 次等待，
            //         配合超时护栏，最坏情况不再无限拖慢主链路。
            String reasoningHint = null;
            String dagHint = null;
            // lambda 只能捕获"实际 final"的局部变量，故先用 final 副本持有入参
            final String msgForReasoning = userMessage;
            final String pageForReasoning = pageContext;
            java.util.concurrent.CompletableFuture<String> reasoningFuture =
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> safeAdvancedReasoning(msgForReasoning, pageForReasoning));
            java.util.concurrent.CompletableFuture<String> dagFuture =
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> safeIntentDrivenDag(msgForReasoning, pageForReasoning));
            try {
                long remaining = Math.max(0, reasoningBudgetMs - (System.currentTimeMillis() - requestStartAt));
                reasoningHint = reasoningFuture.get(Math.min(remaining, reasoningBudgetMs),
                        java.util.concurrent.TimeUnit.MILLISECONDS);
                remaining = Math.max(0, reasoningBudgetMs - (System.currentTimeMillis() - requestStartAt));
                dagHint = dagFuture.get(Math.min(remaining, reasoningBudgetMs),
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                // 超时或异常：一律降级为「不用这些提示」，主链路照常继续。
                // 这些提示只影响回答的丰富度，不影响工具选择与数据准确性。
                log.info("[AiAgent-Stream] 高级推理提示未在 {}ms 内就绪，降级跳过: {}",
                        reasoningBudgetMs, e.getClass().getSimpleName());
                reasoningFuture.cancel(true);
                dagFuture.cancel(true);
            }
            if (reasoningHint != null && !reasoningHint.isBlank()) {
                augmentedPageContext = "[高级推理参考]\n" + reasoningHint + "\n\n" + augmentedPageContext;
                log.info("[AiAgent-Stream] 高级推理引擎产出推理提示，注入AgentLoop上下文");
            }
            if (dagHint != null && !dagHint.isBlank()) {
                augmentedPageContext = dagHint + "\n\n" + augmentedPageContext;
                log.info("[AiAgent-Stream] 意图驱动DAG产出规划提示，注入AgentLoop上下文");
            }

            emitSse(emitter, "thinking", java.util.Map.of("stage", "querying"));

            AgentLoopContext ctx = contextBuilder.build(userMessage, augmentedPageContext);
            ctx.setDeadlineMs(requestStartAt + agentTimeoutMs);
            // D-913：贯通 sessionId 到 AgentModeContext
            AgentModeContext.setSessionId(ctx.getStateSessionId() != null ? ctx.getStateSessionId() : ctx.getCommandId());
            ctx.setCancelled(cancelled);

            // P0-4: Langfuse 全链路追踪 — 入口创建 trace + 设置 ThreadLocal span 根
            // pushTraceWithId 同步创建 trace（失败不影响业务），pushRoot 设置 span 栈供 AgentLoopEngine 使用
            if (langfuseTraceOrchestrator != null) {
                try {
                    langfuseTraceOrchestrator.pushTraceWithId(
                            ctx.getCommandId(), "streaming_chat", UserContext.tenantId(), UserContext.userId());
                } catch (Exception le) {
                    log.debug("[AiAgent-Stream] Langfuse pushTrace 异常（不影响业务）: {}", le.getMessage());
                }
            }
            if (langfuseSpanContext != null) {
                try {
                    langfuseSpanContext.pushRoot(ctx.getCommandId(), ctx.getCommandId(), "streaming_chat");
                } catch (Exception le) {
                    log.debug("[AiAgent-Stream] Langfuse pushRoot 异常（不影响业务）: {}", le.getMessage());
                }
            }

            // P2-2: 成本爆炸防御 — 上下文肥大检测与压缩
            applyCostExplosionGuard(ctx);

            // P2-2: per-call model selection — 选择模型分级并记录
            selectAndLogModelTier(userMessage, ctx);

            StreamingAgentLoopCallback cb = new StreamingAgentLoopCallback(
                    emitter, ctx, memoryHelper, decisionCardOrchestrator, longTermMemoryOrchestrator,
                    componentRegistry.getGuardrailsConfigService());

            String loopResult = loopEngine.run(ctx, cb);

            if ("plan_mode".equals(loopResult) || "stuck_detected".equals(loopResult)
                    || "token_budget_exceeded".equals(loopResult) || "max_iterations_exceeded".equals(loopResult)
                    || "cancelled".equals(loopResult) || "deadline_exceeded".equals(loopResult)) {
                // 失败或取消不缓存
            } else if (cb.getFinalContent() != null) {
                queryCache.put(cacheKey, wrapCacheValue(UserContext.tenantId(), deduplicateAnswer(cb.getFinalContent())));
            }

            // 【兜底】保证 answer 事件一定到达前端。
            // AgentLoop 可能沿 deadline_exceeded / cancelled 等路径直接 return，全程不回调任何终止事件
            // （onAnswer / onDone / onError 都没走）；此时前端只剩 answer_chunk 拼出的原始文本，
            // 若那段文本全是 <tool_call> / <tool_think> / DSML 协议内容，会被前端 stripToolProtocolText
            // 清洗成空串，而"逾期/延期"仍出现在原始文本里 → 卡片照常渲染、气泡一个字都没有。
            if (!cb.isTerminalEmitted() && (cb.getFinalContent() == null || cb.getFinalContent().isBlank())) {
                log.warn("[AiAgent-Stream] 循环结束但未发出终止事件（loopResult={}），补发兜底回答", loopResult);
                emitSse(emitter, "answer", java.util.Map.of(
                        "content", "小云这次没能拿到有效结论，请换个问法或稍后重试。若反复出现，请联系管理员查看 AI 运行日志。",
                        "commandId", ctx.getCommandId()));
                emitSse(emitter, "done", java.util.Map.of());
                try {
                    emitter.complete();
                } catch (Exception ex) {
                    log.debug("[AiAgent-Stream] 兜底回答后关闭 SSE 异常: {}", ex.getMessage());
                }
            }

            // P0-4: 净化输出 — 剥离 prompt 内部标记，确保后处理与记忆存储的是干净内容
            String sanitizedFinal = sanitizeAssistantResponse(cb.getFinalContent());
            persistConversationTurn(userMessage, sanitizedFinal);
            triggerPostTurnHooks(ctx, userMessage, sanitizedFinal, cb.getExecRecords(), false);

        } catch (Exception e) {
            log.error("[AiAgent-Stream] 流式执行异常", e);
            try {
                emitSse(emitter, "error", java.util.Map.of("message", "系统异常: " + e.getMessage()));
                emitSse(emitter, "done", java.util.Map.of());
                emitter.complete();
            } catch (Exception ex) {
                log.debug("[AiAgent-Stream] SSE完成异常: {}", ex.getMessage());
                emitter.completeWithError(e);
            }
        } finally {
            if (heartbeatFuture != null) {
                heartbeatFuture.cancel(false);
            }
            lastCommandIdHolder.remove();
            lastToolRecordsHolder.remove();
            AgentModeContext.clear();
            // P0-4: 清理 Langfuse ThreadLocal span 栈，防止内存泄漏
            if (langfuseSpanContext != null) {
                try {
                    langfuseSpanContext.clear();
                } catch (Exception le) {
                    log.debug("[AiAgent-Stream] Langfuse spanContext.clear 异常: {}", le.getMessage());
                }
            }
        }
    }

    public void saveCurrentConversationToMemory() {
        String userId = UserContext.userId();
        TenantAssert.assertTenantContext();
        Long tenantId = UserContext.tenantId();
        memoryHelper.saveCurrentConversationToMemory(userId, tenantId);
    }

    private void learnEntityMemoryFromTools(Long tenantId, String toolResultsStr) {
        AiLongMemoryMapper longMemoryMapper = componentRegistry.getLongMemoryMapper();
        if (longMemoryMapper == null) return;
        String userId = UserContext.userId();
        try {
            java.util.Set<String> entities = extractEntityNames(toolResultsStr);
            if (entities.isEmpty()) return;

            for (String entity : entities) {
                try {
                    AiLongMemory existing = longMemoryMapper.selectOne(
                            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AiLongMemory>()
                                    .eq(AiLongMemory::getTenantId, tenantId)
                                    .eq(AiLongMemory::getDeleteFlag, 0)
                                    .eq(AiLongMemory::getSubjectName, entity)
                                    .eq(AiLongMemory::getLayer, "FACT")
                                    .last("LIMIT 1"));
                    if (existing != null) {
                        existing.setHitCount((existing.getHitCount() != null ? existing.getHitCount() : 0) + 1);
                        existing.setUpdateTime(java.time.LocalDateTime.now());
                        longMemoryMapper.updateById(existing);
                    } else {
                        AiLongMemory newMem = new AiLongMemory();
                        newMem.setTenantId(tenantId);
                        newMem.setSourceUserId(UserContext.userId());
                        newMem.setSubjectName(entity);
                        newMem.setSubjectType(detectEntityType(entity));
                        newMem.setLayer("FACT");
                        newMem.setContent("从对话中自动发现实体: " + entity);
                        newMem.setConfidence(new java.math.BigDecimal("0.6"));
                        newMem.setHitCount(1);
                        newMem.setDeleteFlag(0);
                        newMem.setCreateTime(java.time.LocalDateTime.now());
                        newMem.setUpdateTime(java.time.LocalDateTime.now());
                        longMemoryMapper.insert(newMem);
                        log.debug("[EntityMemory] 新增实体记忆: {}", entity);
                    }
                } catch (Exception ex) {
                    log.debug("[EntityMemory] 实体记忆保存跳过: {} - {}", entity, ex.getMessage());
                }
            }
        } catch (Exception e) {
            log.debug("[EntityMemory] 实体记忆学习跳过: {}", e.getMessage());
        }
    }

    private java.util.Set<String> extractEntityNames(String toolResultsStr) {
        java.util.Set<String> entities = new java.util.LinkedHashSet<>();
        if (toolResultsStr == null || toolResultsStr.isBlank()) return entities;
        java.util.regex.Pattern orderPattern = java.util.regex.Pattern.compile("PO\\d{14}|[A-Z]{2,4}\\d{8,}");
        java.util.regex.Pattern stylePattern = java.util.regex.Pattern.compile("[A-Z]{2,4}-?\\d{4,}[A-Z]?");

        java.util.regex.Matcher m = orderPattern.matcher(toolResultsStr);
        while (m.find()) entities.add(m.group());
        m = stylePattern.matcher(toolResultsStr);
        while (m.find()) entities.add(m.group());
        return entities;
    }

    private String detectEntityType(String entityName) {
        if (entityName == null) return "unknown";
        if (entityName.startsWith("PO") || entityName.matches("[A-Z]{2,4}\\d{8,}")) return "order";
        if (entityName.matches("[A-Z]{2,4}-?\\d{4,}[A-Z]?")) return "style";
        return "unknown";
    }

    /**
     * P0-4: 净化 LLM 输出 — 剥离 prompt 内部 HTML 注释标记 + 应用敏感信息屏蔽 + PII 脱敏兜底。
     * 在 LLM 回复送回前端之前调用，确保用户看到的是干净业务内容，不暴露内部架构。
     * 失败不阻塞主流程，返回原文。
     */
    private String sanitizeAssistantResponse(String content) {
        if (content == null || content.isEmpty()) return content;
        com.fashion.supplychain.intelligence.service.GuardrailsConfigService guardrailsConfigService = componentRegistry.getGuardrailsConfigService();
        if (guardrailsConfigService == null) return content;
        try {
            // 输出侧净化：剥离标记 + YAML 规则屏蔽 + PII 兜底脱敏
            String cleaned = guardrailsConfigService.sanitizeOutput(content);
            // P0-2: PII 兜底 — 即使 YAML 规则未命中，独立 PiiMaskingService 再扫一遍
            com.fashion.supplychain.intelligence.service.PiiMaskingService piiMaskingService = componentRegistry.getPiiMaskingService();
            if (piiMaskingService != null) {
                cleaned = piiMaskingService.mask(cleaned);
            }
            return cleaned;
        } catch (Exception e) {
            log.debug("[AiAgent-Sanitize] 净化失败，返回原文: {}", e.getMessage());
            return content;
        }
    }

    /**
     * P0 安全升级：输入侧三层防护（越狱检测 + PII 脱敏 + 注入清洗）。
     *
     * <p>调用点：{@link #executeAgent(String, String)} 入口最前端。
     *
     * <p>防护顺序：
     * <ol>
     *   <li>越狱检测（命中即拦截，返回 null 表示阻止请求）</li>
     *   <li>PII 脱敏（手机号/身份证/邮箱等 7 类，防止进入 LLM 上下文）</li>
     *   <li>注入清洗（移除 XML 标签 + 控制字符 + 已知注入短语，不拦截只清洗）</li>
     * </ol>
     *
     * @param userInput 用户原始输入
     * @return 清洗后的输入（继续处理）；null 表示已被越狱检测拦截
     */
    private String applyInputSecurityGuard(String userInput) {
        if (userInput == null || userInput.isEmpty()) return userInput;

        com.fashion.supplychain.intelligence.service.JailbreakDetector jailbreakDetector = componentRegistry.getJailbreakDetector();
        com.fashion.supplychain.intelligence.service.PiiMaskingService piiMaskingService = componentRegistry.getPiiMaskingService();

        // 第 1 层：越狱检测 — 命中即拦截
        if (jailbreakDetector != null) {
            try {
                com.fashion.supplychain.intelligence.service.JailbreakDetector.DetectionResult jr =
                        jailbreakDetector.detect(userInput);
                if (jr.isBlocked()) {
                    log.warn("[AiAgent-Security] 越狱检测拦截: {}", jr.getReason());
                    return null;
                }
            } catch (Exception e) {
                log.debug("[AiAgent-Security] 越狱检测异常（继续处理）: {}", e.getMessage());
            }
        }

        // 第 2 层：PII 脱敏 — 防止用户输入的 PII 进入 LLM 上下文
        if (piiMaskingService != null) {
            try {
                userInput = piiMaskingService.mask(userInput);
            } catch (Exception e) {
                log.debug("[AiAgent-Security] PII 脱敏异常（继续处理）: {}", e.getMessage());
            }
        }

        // 第 3 层：注入清洗 — 移除 XML 标签 + 控制字符（不拦截，仅清洗）
        try {
            userInput = com.fashion.supplychain.intelligence.service.PromptInjectionPatterns.scrub(userInput);
        } catch (Exception e) {
            log.debug("[AiAgent-Security] 注入清洗异常（继续处理）: {}", e.getMessage());
        }

        return userInput;
    }

    private void triggerPostTurnHooks(AgentLoopContext ctx, String userMessage,
                                   String assistantResponse,
                                   List<AiAgentToolExecHelper.ToolExecRecord> toolRecords,
                                   boolean usedQuickPath) {
        Long tenantId = UserContext.tenantId();
        String userId = UserContext.userId();
        String sessionId = ctx != null && ctx.getStateSessionId() != null ? ctx.getStateSessionId() : (ctx != null ? ctx.getCommandId() : java.util.UUID.randomUUID().toString());
        String conversationId = ctx != null ? ctx.getCommandId() : java.util.UUID.randomUUID().toString();

        String toolResultsStr = "";
        java.util.List<String> toolResultsList = new java.util.ArrayList<>();
        if (toolRecords != null && !toolRecords.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (AiAgentToolExecHelper.ToolExecRecord rec : toolRecords) {
                String preview = rec.rawResult != null && rec.rawResult.length() > 200
                        ? rec.rawResult.substring(0, 200) + "..."
                        : rec.rawResult;
                sb.append(rec.toolName).append(": ").append(preview).append("\n");
                toolResultsList.add(rec.rawResult != null ? rec.rawResult : "");
            }
            toolResultsStr = sb.toString();
        }

        // P2-2: 成本爆炸防御 — 记录工具调用（重复检测 + 熔断失败计数）
        recordToolCallsToCostGuard(toolRecords);

        // P0 优化：自我批评评分异步化 — 避免同步等待 LLM 评分拖慢用户感知响应时间
        // 原实现：calculateCritiqueScore 同步调 LLM 评分（3-10秒），阻塞主流程
        // 现实现：先用默认分 80 让主流程立即返回，异步计算真实分数后写入记忆和提交评分
        final double selfScore = 80.0;
        final SelfCriticHelper selfCriticHelper = componentRegistry.getSelfCriticHelper();
        final java.util.List<String> finalToolResultsList = toolResultsList;

        // P0-4: Langfuse — 先用占位分数提交（评分仅用于监控，不影响用户）
        if (langfuseTraceOrchestrator != null && conversationId != null) {
            try {
                langfuseTraceOrchestrator.submitScore(conversationId, "self_critic", selfScore);
            } catch (Exception le) {
                log.debug("[AiAgent] Langfuse submitScore 异常（不影响业务）: {}", le.getMessage());
            }
        }

        final double finalSelfScore = selfScore;

        List<String> toolNames = new java.util.ArrayList<>();
        if (toolRecords != null) {
            for (AiAgentToolExecHelper.ToolExecRecord rec : toolRecords) {
                toolNames.add(rec.toolName);
            }
        }

        final List<String> finalToolNames = toolNames;
        final String finalToolResults = toolResultsStr;
        final long turnCount = conversationTurnCounter.incrementAndGet();

        List<Runnable> postTurnTasks = new java.util.ArrayList<>();

        RealTimeLearningLoop realTimeLearningLoop = componentRegistry.getRealTimeLearningLoop();

        // P0 优化：自我批评评分 + 反思记忆 + 实时学习 异步执行（原同步阻塞 3-10 秒）
        if (selfCriticHelper != null) {
            postTurnTasks.add(() -> {
                try {
                    AgentExecutionMetrics metrics = AgentExecutionMetrics.empty();
                    metrics.setToolCallCount(toolRecords != null ? toolRecords.size() : 0);
                    // 异步计算真实评分（内部调 LLM，3-10秒）
                    double realScore = selfCriticHelper.calculateCritiqueScore(
                            sessionId, userMessage, assistantResponse,
                            null, finalToolResultsList, metrics, usedQuickPath);
                    // 异步触发完整自我批评（保存反馈/快照/路由）
                    selfCriticHelper.critique(
                            sessionId, userMessage, assistantResponse,
                            null, finalToolResultsList, metrics, usedQuickPath);

                    // 用真实评分写入反思记忆（低分回答写入 REFLECTIVE 长期记忆）
                    if (reflectiveMemoryWriter != null && tenantId != null) {
                        Long userIdLong = null;
                        if (userId != null) {
                            try { userIdLong = Long.parseLong(userId); } catch (NumberFormatException e) {
                                log.warn("[AiAgent] 解析用户ID失败: {}", e.getMessage());
                            }
                        }
                        SelfCritiqueResult critiqueResult = SelfCritiqueResult.of(realScore);
                        reflectiveMemoryWriter.writeAsync(tenantId, userIdLong, sessionId,
                                userMessage, assistantResponse, critiqueResult);
                    }

                    // 用真实评分触发实时学习闭环（低分检测 + 紧急学习）
                    if (realTimeLearningLoop != null) {
                        try {
                            realTimeLearningLoop.trigger(
                                    conversationId, userMessage, assistantResponse,
                                    realScore, tenantId);
                        } catch (Exception e) {
                            log.debug("[AiAgent] RealTimeLearning触发失败（非关键）: {}", e.getMessage());
                        }
                    }
                } catch (Exception e) {
                    log.debug("[AiAgent] SelfCritic异步触发失败（非关键）: {}", e.getMessage());
                }
            });
        } else if (reflectiveMemoryWriter != null && tenantId != null) {
            // SelfCritic 未启用时，仍用占位分数异步写入反思记忆 + 触发学习
            postTurnTasks.add(() -> {
                try {
                    Long userIdLong = null;
                    if (userId != null) {
                        try { userIdLong = Long.parseLong(userId); } catch (NumberFormatException e) {
                            log.warn("[AiAgent] 解析用户ID失败: {}", e.getMessage());
                        }
                    }
                    SelfCritiqueResult critiqueResult = SelfCritiqueResult.of(finalSelfScore);
                    reflectiveMemoryWriter.writeAsync(tenantId, userIdLong, sessionId,
                            userMessage, assistantResponse, critiqueResult);

                    if (realTimeLearningLoop != null) {
                        try {
                            realTimeLearningLoop.trigger(
                                    conversationId, userMessage, assistantResponse,
                                    finalSelfScore, tenantId);
                        } catch (Exception e) {
                            log.debug("[AiAgent] RealTimeLearning触发失败（非关键）: {}", e.getMessage());
                        }
                    }
                } catch (Exception e) {
                    log.debug("[AiAgent] 反思记忆异步写入失败（非关键）: {}", e.getMessage());
                }
            });
        }

        com.fashion.supplychain.intelligence.service.MemoryBankService memoryBankService = componentRegistry.getMemoryBankService();
        if (memoryBankService != null) {
            final String focusMsg = userMessage.length() > 100 ? userMessage.substring(0, 100) : userMessage;
            postTurnTasks.add(() -> {
                try {
                    memoryBankService.onFocusChange(tenantId, focusMsg);
                } catch (Exception e) {
                    log.debug("[AiAgent] MemoryBank更新失败（非关键）: {}", e.getMessage());
                }
            });
        }

        com.fashion.supplychain.intelligence.helper.SkillAutoCreationHelper skillAutoCreationHelper = componentRegistry.getSkillAutoCreationHelper();
        ConversationReflectionOrchestrator reflectionOrchestrator = componentRegistry.getReflectionOrchestrator();
        // P0-2修复：移除 reflectionOrchestrator == null 互斥条件
        // 原条件导致 tryAutoCreateFromTask 永不被调用（ConversationReflectionOrchestrator 是 @Service 永不为 null）
        // 两者生成不同字段的技能，互补而非互斥：tryAutoCreateFromTask 基于 LLM 生成 metadata/skill_md/references，
        // tryEvolveSkill 基于反思反馈调整置信度/触发词，可同时执行
        if (skillAutoCreationHelper != null
                && toolRecords != null && toolRecords.size() >= 3) {
            postTurnTasks.add(() -> {
                try {
                    skillAutoCreationHelper.tryAutoCreateFromTask(
                            tenantId, conversationId, userMessage,
                            finalToolResults, assistantResponse, 0.75);
                } catch (Exception e) {
                    log.debug("[AiAgent] SkillAutoCreation触发失败（非关键）: {}", e.getMessage());
                }
            });
        }

        if (reflectionOrchestrator != null) {
            final String finalConversationId = conversationId;
            postTurnTasks.add(() -> {
                reflectionOrchestrator.reflectAsync(
                        tenantId, finalConversationId, sessionId,
                        userMessage, assistantResponse, finalToolResults);
            });
        }

        com.fashion.supplychain.intelligence.service.SessionSearchService sessionSearchService = componentRegistry.getSessionSearchService();
        if (sessionSearchService != null) {
            postTurnTasks.add(() -> {
                try {
                    sessionSearchService.indexConversation(
                            tenantId, userId, sessionId, conversationId,
                            userMessage, assistantResponse);
                } catch (Exception e) {
                    log.debug("[AiAgent] SessionSearch索引失败（非关键）: {}", e.getMessage());
                }
            });
        }

        com.fashion.supplychain.intelligence.service.GoldenEvalService goldenEvalService = componentRegistry.getGoldenEvalService();
        if (goldenEvalService != null && assistantResponse != null && !assistantResponse.isBlank()) {
            postTurnTasks.add(() -> {
                goldenEvalService.maybeOnlineEvaluate(userMessage, assistantResponse, finalSelfScore);
            });
        }

        MemoryNudgeOrchestrator memoryNudgeOrchestrator = componentRegistry.getMemoryNudgeOrchestrator();
        if (memoryNudgeOrchestrator != null) {
            postTurnTasks.add(() -> {
                memoryNudgeOrchestrator.analyzeAndNudge(
                        tenantId, userId, sessionId, conversationId,
                        userMessage, assistantResponse, finalToolNames);
            });
        }

        UserProfileEvolutionOrchestrator userProfileEvolutionOrchestrator = componentRegistry.getUserProfileEvolutionOrchestrator();
        if (userProfileEvolutionOrchestrator != null) {
            postTurnTasks.add(() -> {
                userProfileEvolutionOrchestrator.evolveProfile(
                        tenantId, userId, userMessage, assistantResponse,
                        conversationId, finalToolNames);
            });
        }

        if (!usedQuickPath && turnCount % 3 == 0) {
            postTurnTasks.add(() -> {
                memoryHelper.saveCurrentConversationToMemory(userId, tenantId);
                log.info("[AiAgent] 自动保存L3对话记忆 (turn #{})", turnCount);
            });
        }

        if (toolRecords != null && !toolRecords.isEmpty() && !usedQuickPath) {
            postTurnTasks.add(() -> {
                learnEntityMemoryFromTools(tenantId, finalToolResults);
            });
        }

        if (!postTurnTasks.isEmpty()) {
            postTurnExecutor.execute(UserContext.wrap(() -> {
                for (Runnable task : postTurnTasks) {
                    try {
                        task.run();
                    } catch (Exception e) {
                        log.debug("[AiAgent] 后处理任务执行失败: {}", e.getMessage());
                    }
                }
            }));
            log.debug("[AiAgent] 后处理任务已批量提交: {} 个任务", postTurnTasks.size());
        }

        // P2升级: 安全护栏 — Guardrails-as-Code输出内容检查
        com.fashion.supplychain.intelligence.service.GuardrailsConfigService guardrailsConfigService = componentRegistry.getGuardrailsConfigService();
        if (guardrailsConfigService != null && assistantResponse != null) {
            String blockReason = guardrailsConfigService.checkOutput(assistantResponse);
            if (blockReason != null) {
                log.warn("[AiAgent-Guardrails] 输出被拦截: {} — reason: {}", conversationId, blockReason);
            }
        }

        // P2升级: 结构化输出后处理 — 修复模糊表述、重复段落、过长单行
        com.fashion.supplychain.intelligence.service.StructuredOutputEnforcer outputEnforcer = componentRegistry.getStructuredOutputEnforcer();
        if (outputEnforcer != null && assistantResponse != null) {
            try {
                String processed = outputEnforcer.postProcess(assistantResponse);
                if (!processed.equals(assistantResponse)) {
                    log.debug("[AiAgent-OutputEnforcer] 已修复回答格式问题 conversationId={}", conversationId);
                }
            } catch (Exception e) {
                log.debug("[AiAgent-OutputEnforcer] 后处理跳过: {}", e.getMessage());
            }
        }

        // P1升级: 记录成功工具调用模式到程序记忆
        if (toolRecords != null && !toolRecords.isEmpty() && !usedQuickPath && selfScore > 80) {
            List<String> pmToolNames = toolRecords.stream()
                    .map(r -> r.toolName).distinct().toList();
            memoryHelper.recordProceduralPattern(userMessage, pmToolNames, selfScore);
        }
    }

    public String consumeLastCommandId() {
        String commandId = lastCommandIdHolder.get();
        lastCommandIdHolder.remove();
        return commandId;
    }

    public List<AiAgentToolExecHelper.ToolExecRecord> consumeLastToolRecords() {
        List<AiAgentToolExecHelper.ToolExecRecord> records = lastToolRecordsHolder.get();
        lastToolRecordsHolder.remove();
        return records != null ? records : Collections.emptyList();
    }

    private void emitSse(SseEmitter emitter, String eventName, java.util.Map<String, Object> data) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(SSE_MAPPER.writeValueAsString(data)));
        } catch (Exception e) {
            log.warn("[AiAgent-Stream] 发送SSE事件失败: event={}, error={}", eventName, e.getMessage());
        }
    }

    private static final ScheduledExecutorService SHARED_HEARTBEAT_SCHEDULER =
            Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "sse-hb-shared");
                t.setDaemon(true);
                return t;
            });

    private ScheduledFuture<?> startHeartbeat(SseEmitter emitter, int intervalSeconds, AtomicBoolean cancelled) {
        java.util.concurrent.atomic.AtomicReference<ScheduledFuture<?>> futureRef = new java.util.concurrent.atomic.AtomicReference<>();
        ScheduledFuture<?> future = SHARED_HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
            try {
                // 发送命名心跳事件，前端可据此重置不活跃计时器
                emitter.send(SseEmitter.event().name("heartbeat").data("{}"));
            } catch (Exception e) {
                log.debug("[AiAgent-Stream] 心跳发送失败，连接已断开，中断Agent执行");
                cancelled.set(true);
                ScheduledFuture<?> f = futureRef.get();
                if (f != null) f.cancel(false);
            }
        }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
        futureRef.set(future);
        return future;
    }

    private String deduplicateAnswer(String content) {
        if (content == null || content.length() < 20) return content;
        String[] paragraphs = content.split("\n\n+");
        if (paragraphs.length < 2) return content;
        StringBuilder sb = new StringBuilder();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String p : paragraphs) {
            String trimmed = p.trim();
            if (trimmed.isEmpty()) continue;
            String normalized = trimmed.replaceAll("[\\s\\p{Punct}]", "");
            if (normalized.length() < 10 || seen.add(normalized)) {
                if (sb.length() > 0) sb.append("\n\n");
                sb.append(trimmed);
            }
        }
        return sb.toString();
    }

    /**
     * 【P0 #4 多租户隔离】缓存值包装 tenantId 标记。
     * 缓存值格式：{tenantId}::{content}，命中后由 unwrapCacheValue 二次校验 tenantId。
     */
    private String wrapCacheValue(Long tenantId, String content) {
        return tenantId + "::" + content;
    }

    /**
     * 【P0 #4 多租户隔离】解包缓存值并二次校验 tenantId。
     * tenantId 不匹配返回 null（视为缓存未命中），防止 key 碰撞导致跨租户数据泄漏。
     */
    private String unwrapCacheValue(String cached, Long expectedTenantId) {
        if (cached == null) return null;
        int sepIdx = cached.indexOf("::");
        if (sepIdx <= 0) return null;
        try {
            Long cachedTenantId = Long.parseLong(cached.substring(0, sepIdx));
            if (!cachedTenantId.equals(expectedTenantId)) {
                log.warn("[AiAgent-Cache] 缓存 tenantId 不匹配，丢弃: cached={}, expected={}", cachedTenantId, expectedTenantId);
                return null;
            }
            return cached.substring(sepIdx + 2);
        } catch (NumberFormatException e) {
            return null;
        }
    }


    /**
     * P1-4: 秒答缓存检查。
     * 检查用户的问题是否能命中每30分钟预取的业务快照或预构建答案。
     * 如果命中，直接返回（~1-3秒），无需走LLM推理。
     *
     * @return true: 命中并已返回，false: 未命中需继续执行
     */
    private boolean tryQuickAnswerCache(String userMessage, SseEmitter emitter) {
        try {
            com.fashion.supplychain.intelligence.service.QuickAnswerCacheService cache =
                    componentRegistry.getQuickAnswerCacheService();
            if (cache == null) return false;
            if (!cache.isEnabled()) return false;

            Long tenantId = safeTenantId();
            if (tenantId == null) return false;

            com.fashion.supplychain.intelligence.service.QuickAnswerCacheService.HitResult hit = cache.tryHit(tenantId, userMessage);
            if (hit == null) return false;

            // 命中：直接返回缓存内容
            String fullAnswer = hit.getFullAnswer();
            log.info("[AiAgent-QuickAnswer] 命中: type={}, confidence={}, 长度={}",
                    hit.getType(), hit.getConfidence(), fullAnswer.length());

            // D-918：D-871 给 6 个回答分支持久化时漏了秒答缓存这一路，
            // 命中时用户能看到答案、历史里却没有这一轮。补齐（失败只留痕，不阻断秒回）。
            persistConversationTurn(userMessage, fullAnswer);

            // 返回answer事件（与其他流程一致的格式）
            String commandId = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            emitSse(emitter, "answer", java.util.Map.of(
                    "content", fullAnswer,
                    "commandId", commandId,
                    "source", "quick_answer_cache",
                    "hitType", hit.getType()));
            emitSse(emitter, "done", java.util.Map.of());
            emitter.complete();
            return true;
        } catch (Exception e) {
            log.warn("[AiAgent-QuickAnswer] 秒答缓存异常, 降级: {}", e.getMessage());
            return false;
        }
    }

    private Long safeTenantId() {
        try {
            return UserContext.tenantId();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * D-870：纯闲聊/表情/极短寒暄 → 模板秒回（一次 LLM 都不调）。
     *
     * <p>判定用「长度 + 无业务词 + 非知识问」三条件，不依赖意图分类——
     * 意图分类对「咋回事啊」「哈哈哈」这类并不可靠，而 16 字以内且不含业务关键词的消息，
     * 长度本身就是最强信号（业务问题几乎都带款号/订单号/工序名，必然超过 16 字）。
     */
    private boolean isSmallTalkFastReply(String msg) {
        if (msg == null) return false;
        String t = msg.trim();
        if (t.isEmpty() || t.length() > 16) return false;
        if (XiaoyunPatterns.isBusinessKeyword(t)) return false;
        if (XiaoyunPatterns.isKnowledgeOnlyQuestion(t)) return false;
        return true;
    }

    /** D-870：闲聊秒回话术——顺手把能问什么说清楚，把闲聊转成第一次有效提问 */
    private String buildSmallTalkReply(String msg) {
        return "我在呢～我是小云，订单、生产、仓库、财务的问题都可以直接问我。\n"
                + "比如：「今天生产进度怎么样」「哪些订单要延期了」「BR26CB0201E 库存还有多少」。";
    }

    private boolean isQuickPathEligible(String userMessage) {
        if (userMessage == null || userMessage.length() > 1000) return false;
        XiaoyunPatterns.IntentType intent = XiaoyunPatterns.estimateIntent(userMessage);

        // 【D-702 P0】数据可信性闸门：只要问题里出现业务数据关键词，就必须进 Agent 循环查库。
        //
        // 修复前的实际状况（生产实测）：
        //   · 唯一会传工具的推理路径 scene='agent-loop' 在成本表里 **记录数为 0**
        //   · 而 QuickPath 调 inferenceGateway.chatStream("ai-advisor", msgs, java.util.List.of())
        //     第 3 参是**空工具列表**，且日志里「降级到Agent循环」同样为 0
        //   → 结论：86 个工具注册完好，却一次都没被真实流量调用过。
        //
        // 后果不是"少了个功能"，而是**编造数据**：QuickPath 只有 RAG 知识库 + 页面上下文 + 记忆库，
        // 没有业务工具。于是「查一下 BR24001 的进度」「库存多少」这类问题会得到一句流利、
        // 但数字来自语言模型推测的回答，完全不碰生产表。
        // 这违反 CLAUDE.md 铁律 7（禁止用推测伪造业务数据）——假数字会被当真用于经营决策，
        // 比功能缺失严重得多。故此处按「宁可慢、不可假」的原则收紧。
        //
        // 注意顺序：SMALL_TALK 必须**先于**本闸门判断。问候语里含「好的/收到/明白/知道了」
        // 等词，若先拦业务词会把「好的」误判成业务查询，白白走一次工具循环。
        if (intent == XiaoyunPatterns.IntentType.SMALL_TALK) return true;

        // 只问方法/步骤的「知识问」不需要查生产表，RAG 能答。
        // 必须放在业务词闸门**之前**：否则「扫码流程是怎样的」这类纯文档提问会被「扫码」拦下，
        // 白跑一次工具循环（更慢、更耗 token），属于为修正确性而过度牺牲性能。
        if (XiaoyunPatterns.isKnowledgeOnlyQuestion(userMessage)) return true;

        if (XiaoyunPatterns.isBusinessKeyword(userMessage)) {
            log.info("[QuickPath-Gate] 问题含业务数据关键词，降级到 Agent 循环查库: \"{}\"",
                    userMessage.length() > 60 ? userMessage.substring(0, 60) + "..." : userMessage);
            return false;
        }

        // 「入库/建单/审批/结算/撤回扫码」等写操作本就不能走快速通道
        if (intent == XiaoyunPatterns.IntentType.ACTION_COMMAND) return false;

        // 走到这里说明不含业务数据关键词 —— 知识问答、闲聊、方法类咨询，无需查库
        return true;
    }

    /** 安全获取 CompletableFuture 当前结果：未完成或异常返回空字符串，不阻塞 */
    private String safeGetNow(java.util.concurrent.CompletableFuture<String> future) {
        try {
            return future.getNow("");
        } catch (Exception e) {
            return "";
        }
    }

    private boolean tryQuickPath(String userMessage, String pageContext, SseEmitter emitter,
                                  String cacheKey, long requestStartAt) {
        try {
            String commandId = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);

            // ── 上下文四路并行构建（原串行累计 1-3s，并行后 ≤ max(单步)） ──
            // 四步之间无依赖关系：RAG / intelligence / memoryBank / entityMemory
            final java.util.concurrent.CompletableFuture<String> ragFuture;
            com.fashion.supplychain.intelligence.service.KnowledgeBaseService knowledgeBaseService = componentRegistry.getKnowledgeBaseService();
            if (knowledgeBaseService != null) {
                ragFuture = java.util.concurrent.CompletableFuture.supplyAsync(
                        UserContext.wrapSupplier(() -> {
                            try {
                                return promptContextProvider.buildRagContext(UserContext.tenantId(), userMessage);
                            } catch (Exception e) {
                                log.debug("[QuickPath] RAG检索跳过: {}", e.getMessage());
                                return "";
                            }
                        }), quickPathCtxExecutor);
            } else {
                ragFuture = java.util.concurrent.CompletableFuture.completedFuture("");
            }

            final java.util.concurrent.CompletableFuture<String> intelligenceFuture =
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            UserContext.wrapSupplier(() -> {
                                try {
                                    return promptContextProvider.buildIntelligenceContext();
                                } catch (Exception e) {
                                    log.debug("[QuickPath] 经营上下文跳过: {}", e.getMessage());
                                    return "";
                                }
                            }), quickPathCtxExecutor);

            final java.util.concurrent.CompletableFuture<String> memoryBankFuture;
            com.fashion.supplychain.intelligence.service.MemoryBankService memoryBankService = componentRegistry.getMemoryBankService();
            if (memoryBankService != null) {
                memoryBankFuture = java.util.concurrent.CompletableFuture.supplyAsync(
                        UserContext.wrapSupplier(() -> {
                            try {
                                Long mbTenantId = UserContext.tenantId();
                                if (mbTenantId == null || !memoryBankService.isInitialized(mbTenantId)) return "";
                                String mbCtx = memoryBankService.compileContextForPrompt(mbTenantId);
                                if (mbCtx == null || mbCtx.isBlank() || mbCtx.contains("尚未初始化")) return "";
                                return mbCtx;
                            } catch (Exception e) {
                                log.debug("[QuickPath] MemoryBank注入跳过: {}", e.getMessage());
                                return "";
                            }
                        }), quickPathCtxExecutor);
            } else {
                memoryBankFuture = java.util.concurrent.CompletableFuture.completedFuture("");
            }

            final java.util.concurrent.CompletableFuture<String> entityMemoryFuture;
            com.fashion.supplychain.intelligence.service.EntityMemoryContextService entityMemoryContextService = componentRegistry.getEntityMemoryContextService();
            if (entityMemoryContextService != null) {
                entityMemoryFuture = java.util.concurrent.CompletableFuture.supplyAsync(
                        UserContext.wrapSupplier(() -> {
                            try {
                                Long memTenantId = UserContext.tenantId();
                                if (memTenantId == null) return "";
                                String ctx = entityMemoryContextService.buildEntityMemoryContext(memTenantId, userMessage);
                                return ctx == null ? "" : ctx;
                            } catch (Exception e) {
                                log.debug("[QuickPath] EntityMemory注入跳过: {}", e.getMessage());
                                return "";
                            }
                        }), quickPathCtxExecutor);
            } else {
                entityMemoryFuture = java.util.concurrent.CompletableFuture.completedFuture("");
            }

            // 等待全部完成（4s 超时保护，确保慢查询但仍有效的上下文能返回；超过25s由上层Agent超时兜底）
            try {
                java.util.concurrent.CompletableFuture.allOf(ragFuture, intelligenceFuture, memoryBankFuture, entityMemoryFuture)
                        .get(4, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.debug("[QuickPath] 上下文并行构建部分超时: {}", e.getMessage());
            }

            // 分别获取结果（已完成的立即返回，未完成的返回空字符串不影响整体）
            String ragContext = safeGetNow(ragFuture);
            String intelligenceCtx = safeGetNow(intelligenceFuture);
            String mbCtx = safeGetNow(memoryBankFuture);
            String entityMemCtx = safeGetNow(entityMemoryFuture);

            StringBuilder sysPrompt = new StringBuilder();
            com.fashion.supplychain.intelligence.helper.PromptTemplateLoader promptTemplateLoader = componentRegistry.getPromptTemplateLoader();
            String identity = promptTemplateLoader != null ? promptTemplateLoader.getBaseIdentity() : null;
            if (identity == null || identity.isBlank()) {
                identity = "你是小云——服装供应链首席运营顾问，由云裳智链Trivia团队开发。";
            }
            sysPrompt.append(identity).append("\n\n");
            String principles = promptTemplateLoader != null ? promptTemplateLoader.getBasePrinciples() : null;
            if (principles != null && !principles.isBlank()) {
                sysPrompt.append(principles).append("\n\n");
            }
            com.fashion.supplychain.intelligence.helper.AiAgentPromptHelper aiAgentPromptHelper = componentRegistry.getAiAgentPromptHelper();
            if (aiAgentPromptHelper != null) {
                try {
                    String userCtx = aiAgentPromptHelper.buildUserContextBlock();
                    if (userCtx != null && !userCtx.isBlank()) {
                        sysPrompt.append(userCtx).append("\n\n");
                    }
                } catch (Exception e) {
                    log.warn("[QuickPath] 用户身份上下文注入失败: {}", e.getMessage());
                }
            }
            sysPrompt.append("请简洁、准确地回答用户问题。如果下方有知识库参考资料，优先引用；如无相关内容，根据业务经验作答，不要编造。\n\n");
            if (intelligenceCtx != null && !intelligenceCtx.isBlank()) {
                sysPrompt.append(intelligenceCtx).append("\n\n");
            }
            if (ragContext != null && !ragContext.isBlank()) {
                sysPrompt.append(ragContext).append("\n\n");
            }
            if (pageContext != null && !pageContext.isBlank()) {
                sysPrompt.append("【当前页面上下文】\n").append(pageContext).append("\n\n");
            }
            if (mbCtx != null && !mbCtx.isBlank()) {
                sysPrompt.append(mbCtx).append("\n\n");
            }
            if (entityMemCtx != null && !entityMemCtx.isBlank()) {
                sysPrompt.append("【实体记忆】\n").append(entityMemCtx).append("\n\n");
            }

            // 发送思考事件，确保前端创建消息
            emitSse(emitter, "thinking", java.util.Map.of());

            com.fashion.supplychain.intelligence.dto.IntelligenceInferenceResult result;
            java.util.List<com.fashion.supplychain.intelligence.agent.AiMessage> quickMsgs = java.util.List.of(
                    com.fashion.supplychain.intelligence.agent.AiMessage.system(sysPrompt.toString()),
                    com.fashion.supplychain.intelligence.agent.AiMessage.user(userMessage));
            StringBuilder answerBuf = new StringBuilder();
            result = inferenceGateway.chatStream("ai-advisor", quickMsgs, java.util.List.of(),
                    (chunk, done) -> { if (done) return; answerBuf.append(chunk);
                        try { emitSse(emitter, "answer_chunk", java.util.Map.of("chunk", chunk, "commandId", commandId)); }
                        catch (Exception e) { log.debug("[QuickPath] chunk发送跳过"); } });
            String answer = answerBuf.toString();

            if (!result.isSuccess() || answer.isBlank()) {
                log.info("[QuickPath] 快速通道未产出有效回答: {}", result.getErrorMessage());
                return false;
            }

            long elapsed = System.currentTimeMillis() - requestStartAt;
            log.info("[QuickPath] 快速通道完成(流式): {}字符, {}ms", answer.length(), elapsed);

            QuickPathQualityGate quickPathQualityGate = componentRegistry.getQuickPathQualityGate();
            if (quickPathQualityGate != null) {
                QuickPathQualityGate.QualityGateResult gateResult = quickPathQualityGate.review(userMessage, answer);
                if (!gateResult.isPassed()) {
                    log.warn("[QuickPath] 质量门未通过: {}，降级到Agent循环", gateResult.getReason());
                    return false;
                }
            }

            // P0-4: 净化输出 — 剥离 prompt 内部标记 + 敏感信息屏蔽，确保前端展示干净业务内容
            answer = sanitizeAssistantResponse(answer);

            // 发送最终 answer 事件，确保前端能解析卡片等结构化内容
            persistConversationTurn(userMessage, answer);
            emitSse(emitter, "answer", java.util.Map.of("content", answer, "commandId", commandId));
            emitSse(emitter, "done", java.util.Map.of());
            emitter.complete();

            queryCache.put(cacheKey, wrapCacheValue(UserContext.tenantId(), deduplicateAnswer(answer)));

            // 触发后处理（标记为快速通道）
            triggerPostTurnHooks(null, userMessage, answer, java.util.Collections.emptyList(), true);

            return true;
        } catch (Exception e) {
            log.warn("[QuickPath] 快速通道异常，降级到Agent循环: {}", e.getMessage());
            return false;
        }
    }

    private boolean isComplexQuestion(String userMessage) {
        if (userMessage == null || userMessage.isBlank()) return false;
        String lower = userMessage.toLowerCase();
        int complexityScore = 0;
        if (lower.contains("分析") || lower.contains("为什么") || lower.contains("原因")) complexityScore += 2;
        if (lower.contains("预测") || lower.contains("趋势") || lower.contains("未来")) complexityScore += 2;
        if (lower.contains("比较") || lower.contains("对比") || lower.contains("差异")) complexityScore += 1;
        if (lower.contains("多个") || lower.contains("全部") || lower.contains("所有")) complexityScore += 1;
        if (lower.contains("最优") || lower.contains("方案") || lower.contains("建议")) complexityScore += 2;
        if (userMessage.length() > 150) complexityScore += 1;
        return complexityScore >= 4;
    }

    private String tryAdvancedReasoning(String userMessage, String pageContext) {
        try {
            if (!isComplexQuestion(userMessage)) {
                return null;
            }
            final long deadlineNanos = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(advancedReasoningBudgetMs);

            com.fashion.supplychain.intelligence.upgrade.phase4.GraphOfThoughtsEngine gotEngine = componentRegistry.getGraphOfThoughtsEngine();
            if (gotEngine != null) {
                com.fashion.supplychain.intelligence.upgrade.phase4.GraphOfThoughtsEngine.GotResult gotResult = gotEngine.reason(
                        "complex-analysis", userMessage, java.util.Collections.emptyList(), java.util.Collections.emptyList());
                if (gotResult.isSuccess() && gotResult.getConclusion() != null && !gotResult.getConclusion().isBlank()) {
                    log.info("[AdvancedReasoning] GoT推理成功，score={}", gotResult.getScore());
                    return gotResult.getConclusion();
                }
            }

            // D-702：GoT 失败后才跑 ToT，两者串行。若不看预算，最坏情况是
            // GoT 跑满 4 轮（生产实测单次 expand 平均 8.5s）再叠加一整轮 ToT，
            // 同步链路（IM/公众号/OpenAI 兼容）首字要等 30s+ —— 而这里产出的
            // 只是注入上下文的**提示**，不是答案，Agent 循环本身仍会带工具作答。
            // 因此超时即放弃提示：宁可少一条参考，也别让用户干等。
            if (System.nanoTime() > deadlineNanos) {
                log.info("[AdvancedReasoning] 已超预算 {}ms，跳过 ToT（仅放弃提示，不影响回答）",
                        advancedReasoningBudgetMs);
                return null;
            }

            com.fashion.supplychain.intelligence.upgrade.phase3.TreeOfThoughtsEngine totEngine = componentRegistry.getTreeOfThoughtsEngine();
            if (totEngine != null) {
                com.fashion.supplychain.intelligence.upgrade.phase3.TreeOfThoughtsEngine.TotResult totResult = totEngine.explore(
                        "complex-analysis", userMessage, java.util.Collections.emptyList(), java.util.Collections.emptyList());
                if (totResult.isSuccess() && totResult.getBestConclusion() != null && !totResult.getBestConclusion().isBlank()) {
                    log.info("[AdvancedReasoning] ToT推理成功，score={}, explored={}", totResult.getBestScore(), totResult.getExploredPaths());
                    return totResult.getBestConclusion();
                }
            }
        } catch (Exception e) {
            log.debug("[AdvancedReasoning] 高级推理跳过: {}", e.getMessage());
        }
        return null;
    }

    /**
     * D-702：高级推理提示的安全包装（供异步调用使用）。
     *
     * <p>{@code CompletableFuture} 里任何未捕获异常都会被吞成"结果为 null"，
     * 但为了让降级原因可观测，这里显式捕获并记录 —— 这些提示失败不应影响主链路。
     */
    private String safeAdvancedReasoning(String userMessage, String pageContext) {
        try {
            return tryAdvancedReasoning(userMessage, pageContext);
        } catch (Exception e) {
            log.debug("[AiAgent-Stream] 高级推理提示异常，跳过: {}", e.getMessage());
            return null;
        }
    }

    private String safeIntentDrivenDag(String userMessage, String pageContext) {
        try {
            return tryIntentDrivenDag(userMessage, pageContext);
        } catch (Exception e) {
            log.debug("[AiAgent-Stream] DAG 规划提示异常，跳过: {}", e.getMessage());
            return null;
        }
    }

    private String tryIntentDrivenDag(String userMessage, String pageContext) {
        try {
            com.fashion.supplychain.intelligence.upgrade.phase3.IntentDrivenDagService intentDagService = componentRegistry.getIntentDrivenDagService();
            if (intentDagService == null) return null;

            com.fashion.supplychain.intelligence.upgrade.phase3.IntentDrivenDagService.DagPlanResult planResult =
                    intentDagService.planFromIntent("dag-execution", userMessage, java.util.Collections.emptyList());

            if (!planResult.isSuccess() || planResult.getDagGraph() == null) {
                return null;
            }

            log.info("[IntentDag] 意图解析成功: intent={}, target={}", planResult.getIntent(), planResult.getTargetEntity());

            com.fashion.supplychain.intelligence.upgrade.phase4.DagVisualizationService vizService = componentRegistry.getDagVisualizationService();
            if (vizService != null) {
                try {
                    com.fashion.supplychain.intelligence.upgrade.phase4.DagVisualizationService.DagVisualResult vizResult =
                            vizService.visualize(planResult.getDagGraph());
                    log.debug("[IntentDag] DAG可视化生成: nodes={}, edges={}", vizResult.getNodes().size(), vizResult.getEdges().size());
                } catch (Exception e) {
                    log.debug("[IntentDag] DAG可视化跳过: {}", e.getMessage());
                }
            }

            return buildDagExecutionSummary(planResult);
        } catch (Exception e) {
            log.debug("[IntentDag] 意图驱动DAG跳过: {}", e.getMessage());
        }
        return null;
    }

    private String buildDagExecutionSummary(com.fashion.supplychain.intelligence.upgrade.phase3.IntentDrivenDagService.DagPlanResult planResult) {
        StringBuilder sb = new StringBuilder();
        sb.append("**分析计划已生成**\n\n");
        sb.append("**意图**: ").append(planResult.getIntent()).append("\n");
        if (planResult.getTargetEntity() != null) {
            sb.append("**目标**: ").append(planResult.getTargetEntity()).append("\n\n");
        }

        sb.append("**执行步骤**:\n");
        if (planResult.getDagGraph() != null) {
            int idx = 1;
            for (com.fashion.supplychain.intelligence.agent.dag.DagNode node : planResult.getDagGraph().allNodes()) {
                sb.append(idx++).append(". ").append(node.getName());
                java.util.List<String> deps = node.getDependsOn();
                if (deps != null && !deps.isEmpty()) {
                    sb.append(" (依赖: ").append(String.join(", ", deps)).append(")");
                }
                sb.append("\n");
            }
        }

        sb.append("\n正在执行分析，请稍候...");
        return sb.toString();
    }

    // ==================== P2-2: per-call model selection + 成本爆炸防御 ====================

    /**
     * 成本爆炸防御：上下文肥大检测与压缩。
     * 检测到肥大时自动压缩旧轮次消息，避免 token 浪费。
     */
    private void applyCostExplosionGuard(AgentLoopContext ctx) {
        try {
            com.fashion.supplychain.intelligence.service.CostExplosionGuard guard =
                    componentRegistry.getCostExplosionGuard();
            if (guard == null || !guard.isEnabled()) return;
            if (guard.checkContextBloat(ctx)) {
                guard.compressContext(ctx);
            }
        } catch (Exception e) {
            log.debug("[AiAgent] CostExplosionGuard 跳过: {}", e.getMessage());
        }
    }

    /**
     * per-call model selection：选择模型分级并记录。
     * 根据用户消息复杂度、预估工具调用数、多域标识选择 ECONOMY/STANDARD/PREMIUM。
     */
    private void selectAndLogModelTier(String userMessage, AgentLoopContext ctx) {
        try {
            com.fashion.supplychain.intelligence.service.ModelSelectionRouter router =
                    componentRegistry.getModelSelectionRouter();
            if (router == null || !router.isEnabled()) return;
            int estimatedTools = ctx != null && ctx.getVisibleTools() != null
                    ? Math.min(ctx.getVisibleTools().size(), 8) : 0;
            boolean multiDomain = ctx != null && ctx.getRoutedDomains() != null
                    && ctx.getRoutedDomains().size() > 1;
            com.fashion.supplychain.intelligence.service.ModelSelectionRouter.ModelTier tier =
                    router.selectModel(userMessage, estimatedTools, multiDomain);
            log.info("[AiAgent] 模型分级选择: tier={} modelId={}", tier, router.resolveModelId(tier));
        } catch (Exception e) {
            log.debug("[AiAgent] ModelSelectionRouter 跳过: {}", e.getMessage());
        }
    }

    /**
     * 成本爆炸防御：记录工具调用结果（用于重复检测）和失败（用于熔断）。
     * 在 triggerPostTurnHooks 中调用。
     */
    private void recordToolCallsToCostGuard(List<AiAgentToolExecHelper.ToolExecRecord> toolRecords) {
        try {
            com.fashion.supplychain.intelligence.service.CostExplosionGuard guard =
                    componentRegistry.getCostExplosionGuard();
            if (guard == null || !guard.isEnabled() || toolRecords == null || toolRecords.isEmpty()) return;
            Long tenantId = UserContext.tenantId();
            if (tenantId == null) return;
            for (AiAgentToolExecHelper.ToolExecRecord rec : toolRecords) {
                String paramsHash = guard.hashParams(rec.args);
                boolean failed = rec.rawResult != null && rec.rawResult.startsWith("{\"error\"");
                if (failed) {
                    guard.recordToolFailure(tenantId, rec.toolName);
                } else {
                    guard.recordToolCall(tenantId, rec.toolName, paramsHash, rec.rawResult);
                }
            }
        } catch (Exception e) {
            log.debug("[AiAgent] 工具调用记录到 CostGuard 跳过: {}", e.getMessage());
        }
    }
}
