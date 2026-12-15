package cn.agentplatform.engine.application;

import cn.agentplatform.common.*;
import cn.agentplatform.common.authority.*;
import cn.agentplatform.common.authority.HttpCurrentAuthorityClient.RetainedAuthorization;
import cn.agentplatform.engine.domain.*;
import cn.agentplatform.engine.infra.*;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.util.*;

@Service
@EnableScheduling
public class RunService {
    private final TraceStore store;
    private final RuntimeClients clients;
    private final FlowDriver flow;
    private final AgentDriver agent;
    private final RunScheduler scheduler;
    /**
     * 受理授权依赖：非 final，因为 iam 生产装配走 setter 注入（{@code RunAuthorityConfiguration}），
     * 而构造器链必须保持既有 public 签名与 10 处 {@code new RunService(...)} 夹具不变。
     * 两者都为 null 时 {@code admissionProof} 显式 403 IAM_ADMISSION_UNAVAILABLE——默认拒绝，不静默放行。
     */
    private RunAuthority runAuthority;
    private RunAuthorityStore admissionStore;
    private final Clock clock;
    /** 快照准备协作对象；构造期必填（没有空依赖旁路），Spring 场景由容器注入同一实例。 */
    private final RunSnapshotService snapshots;
    /** 受理协调：开票/幂等/容量预约/事务内复核；门面只保留编排、持久化与调度。 */
    private final RunAdmissionService admissions;
    /** 恢复协调：租约续期、恢复分发与外部事实接续；执行驱动仍走本类的 drive/driveOwned。 */
    private final RunRecoveryCoordinator recovery;
    /** 恢复回调面：协调器按落库快照选择路径，驱动仍由门面执行。 */
    private final RunRecoveryCoordinator.Handler recoveryHandler =
            new RunRecoveryCoordinator.Handler() {
                @Override
                public void driveOwned(long id) {
                    RunService.this.driveOwned(id);
                }

                @Override
                public void driveLegacy(long id, Actor actor) {
                    RunService.this.drive(id, actor);
                }

                @Override
                public void guardRejected(long id) {
                    stopForBudget(id, "GUARD_SNAPSHOT_INVALID");
                }
            };
    /**
     * 可选装配：三级 token 配额闸门（PLAT-19 T19.1，agent.engine.quota-enabled 默认 false）。
     * 夹具未装配（null）即旁路，保持既有构造器不变。
     */
    private RunQuota runQuota;
    /**
     * INT-06：引擎侧的受控集成环境。只由服务端配置决定，客户端请求体不能覆盖；
     * 解析激活配置版本时按该作用域向 app 取投影。
     */
    @Value("${agent.integration.environment:production}")
    private String integrationEnvironment = "production";

    private static final java.util.regex.Pattern CONFIG_DIGEST_PATTERN =
            java.util.regex.Pattern.compile("[0-9a-f]{64}");

    /** 服务端解析并核验过的配置版本引用；只用于写入运行事实，不进入 versionRefs。 */
    public record ConfigReference(
            String releaseId, String digest, String environment, JsonNode environmentBindingRevs, JsonNode bindingRefs, JsonNode experience) {
        public ConfigReference(String releaseId,String digest,String environment,JsonNode revs,JsonNode bindings) {
            this(releaseId,digest,environment,revs,bindings,null);
        }
        public ConfigReference(String releaseId, String digest, String environment, JsonNode environmentBindingRevs) {
            this(releaseId, digest, environment, environmentBindingRevs,
                    Json.tree(java.util.stream.StreamSupport.stream(environmentBindingRevs.spliterator(), false)
                            .filter(ref -> "connection-profile".equals(ref.path("kind").asText()))
                            .map(ref -> { var fixed = ((com.fasterxml.jackson.databind.node.ObjectNode) ref).deepCopy(); fixed.remove("kind"); return fixed; })
                            .toList()));
        }
    }

    private final ModelInputMaterials initialMaterials;
    private final boolean publishedInitialEnabled;
    private final ChunkBus initialChunks;
    /**
     * SEM-08：终态后的目标读回核验。字段级可选注入，保持既有构造签名与直接 new 的测试可用；
     * 未装配时运行终态行为不变，只是不产出目标处置记录。
     */
    private GoalVerificationService goalVerification;

    @Autowired(required = false)
    public void setGoalVerification(GoalVerificationService goalVerification) {
        this.goalVerification = goalVerification;
    }
    private final String owner = UUID.randomUUID().toString();
    private final Set<Long> activeNodes = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.regex.Pattern UUID_PATTERN =
            java.util.regex.Pattern.compile(
                    "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    /** 模板摘要形状：只有校验通过的摘要才允许进入不可变运行的引用记录。 */
    private static final java.util.regex.Pattern PROMPT_SHA_PATTERN =
            java.util.regex.Pattern.compile("[0-9a-f]{64}");

    public RunService(TraceStore s, RuntimeClients c, FlowDriver f, AgentDriver a) {
        this(s, c, f, a, new RunScheduler(s));
    }

    public RunService(
            TraceStore s, RuntimeClients c, FlowDriver f, AgentDriver a, RunScheduler scheduler) {
        this(s, c, f, a, scheduler, null, null, Clock.systemUTC());
    }

    /**
     * 生产装配：快照协作对象由容器注入（RunSnapshotService 是 @Service），保证门面与快照准备
     * 共用同一实例和同一组配置；显式必填，构造期缺依赖即失败。
     */
    public RunService(
            TraceStore s,
            RuntimeClients c,
            FlowDriver f,
            AgentDriver a,
            RunScheduler scheduler,
            RunSnapshotService snapshots,
            RunAdmissionService admissions,
            RunRecoveryCoordinator recovery) {
        this(s, c, f, a, scheduler, null, null, Clock.systemUTC(), null, null, snapshots, admissions,
                recovery, false);
    }

    @Autowired
    public RunService(TraceStore store, RuntimeClients clients, FlowDriver flow, AgentDriver agent,
            RunScheduler scheduler, RunSnapshotService snapshots, RunAdmissionService admissions,
            RunRecoveryCoordinator recovery, org.springframework.beans.factory.ObjectProvider<RunAuthority> authority,
            org.springframework.beans.factory.ObjectProvider<RunAuthorityStore> admissionStore,
            ModelInputMaterials materials, ChunkBus chunks,
            @org.springframework.beans.factory.annotation.Value("${agent.run.published-initial.enabled:false}")
            boolean enablePublishedChat) {
        this(store, clients, flow, agent, scheduler, authority.getIfAvailable(), admissionStore.getIfAvailable(),
                Clock.systemUTC(), clients.iamEnabled() ? materials : null,
                clients.iamEnabled() ? chunks : null, snapshots, admissions, recovery, clients.iamEnabled() && enablePublishedChat);
    }

    /**
     * 兼容夹具：显式传入快照协作对象但没有受理协作对象时，构造私有实例并在构造期回填
     * authority/store（不新增可空依赖旁路，生产仍只认容器 bean）。
     */
    public RunService(
            TraceStore s,
            RuntimeClients c,
            FlowDriver f,
            AgentDriver a,
            RunScheduler scheduler,
            RunSnapshotService snapshots) {
        this(s, c, f, a, scheduler, null, null, Clock.systemUTC(), null, null, snapshots,
                new RunAdmissionService(s, scheduler), null, false);
    }

    /** Explicit owned-worker assembly; legacy admission remains explicit in RuntimeClients. */
    public RunService(
            TraceStore s,
            RuntimeClients c,
            FlowDriver f,
            AgentDriver a,
            RunScheduler scheduler,
            RunAuthority authority) {
        this(s, c, f, a, scheduler, authority, null, Clock.systemUTC());
    }

    /**
     * Fixed trusted clock/store for the isolated IAM assembly; never selected from request data.
     */
    public RunService(
            TraceStore s,
            RuntimeClients c,
            FlowDriver f,
            AgentDriver a,
            RunScheduler scheduler,
            RunAuthority authority,
            RunAuthorityStore admissionStore,
            Clock clock) {
        this(s, c, f, a, scheduler, authority, admissionStore, clock, null, null);
    }

    /** Trusted finite component assembly, independent of public CHAT admission and observation. */
    public RunService(TraceStore s, RuntimeClients c, FlowDriver f, AgentDriver a,
            RunScheduler scheduler, RunAuthority authority, RunAuthorityStore admissionStore,
            Clock clock, ModelInputMaterials initialMaterials, ChunkBus initialChunks) {
        this(s, c, f, a, scheduler, authority, admissionStore, clock, initialMaterials, initialChunks,
                new RunSnapshotService(c, clock), new RunAdmissionService(s, scheduler), null, initialMaterials != null);
    }

    private RunService(TraceStore s, RuntimeClients c, FlowDriver f, AgentDriver a,
            RunScheduler scheduler, RunAuthority authority, RunAuthorityStore admissionStore,
            Clock clock, ModelInputMaterials initialMaterials, ChunkBus initialChunks,
            RunSnapshotService snapshots, RunAdmissionService admissions,
            RunRecoveryCoordinator recovery, boolean publishedInitialEnabled) {
        if (initialMaterials != null && (authority == null || initialChunks == null))
            throw new IllegalArgumentException("INITIAL_COMPONENT_DEPENDENCIES_REQUIRED");
        this.initialMaterials = initialMaterials;
        this.publishedInitialEnabled = publishedInitialEnabled;
        this.initialChunks = initialChunks;
        this.admissionStore = admissionStore;
        this.clock = Objects.requireNonNull(clock);
        store = s;
        clients = c;
        flow = f;
        agent = a;
        this.scheduler = scheduler;
        this.runAuthority = authority;
        this.snapshots = Objects.requireNonNull(snapshots, "RUN_SNAPSHOT_SERVICE_REQUIRED");
        this.admissions = Objects.requireNonNull(admissions, "RUN_ADMISSION_SERVICE_REQUIRED");
        this.recovery =
                recovery != null ? recovery : new RunRecoveryCoordinator(s, scheduler);
        this.admissions.runAuthority(authority);
        this.admissions.admissionStore(admissionStore);
        scheduler.bind(this::driveRecovered, this::renewLeases, this::resumeExternalFacts);
    }

    @PostConstruct
    public void startScheduler() {
        scheduler.start();
    }

    public RunScheduler.Admission reserveSessionTurn() {
        return scheduler.reserveInteractive();
    }

    public Map<String, Object> createReservedSessionTurn(
            String code,
            JsonNode request,
            JsonNode snapshot,
            Actor actor,
            RunScheduler.Admission ticket) {
        return createReservedSessionTurn(code, request, snapshot, actor, ticket, null);
    }

    /**
     * 会话轮次沿创建时固定的配置版本继续执行；引用由服务端从会话行读出，
     * 不采信轮次请求体里可以伪造的摘要或环境。
     */
    public Map<String, Object> createReservedSessionTurn(
            String code,
            JsonNode request,
            JsonNode snapshot,
            Actor actor,
            RunScheduler.Admission ticket,
            ConfigReference config) {
        return createInternal(
                code, request, "TASK", actor, snapshot, null, false, ticket, true, config);
    }

    /** 只供本地已核归属的评测会话调用；保留 EVALUATION 的运行及模型用量分类。 */
    Map<String,Object> createEvaluationSessionTurn(String code,JsonNode request,JsonNode trustedSnapshot,Actor actor) {
        if (!iamEnabled() && !actor.roles().contains("SERVICE"))
            throw new PlatformException(403,"IAM_ADMISSION_ROUTE_DENIED","当前候选会话受理未获授权");
        return createInternal(code,request,"EVALUATION",actor,trustedSnapshot,null);
    }

    RetainedAuthorization requireEvaluationSessionTurn(String code, JsonNode request, Actor actor) {
        return admissions.evaluationOpening(code, request, actor, true);
    }

    public Map<String, Object> create(String code, JsonNode req, String trigger, Actor actor) {
        // 解析只发生在受理事务之前，网络调用不会进入长事务；未声明引用时保持旧行为。
        return createInternal(
                code, req, trigger, actor, null, null, false, null, false, resolveConfig(code, req, actor));
    }

    private record TaskEntry(java.util.function.LongConsumer attach, Set<String> allowedTools, String applicationType, String skillTarget) {
        TaskEntry(java.util.function.LongConsumer attach, Set<String> allowedTools, String applicationType) {
            this(attach, allowedTools, applicationType, null);
        }
    }

    void createForPlanSkill(String code, JsonNode inputs, Actor actor, String target, java.util.function.LongConsumer attach) {
        if (!iamEnabled()) throw new PlatformException(403, "PLAN_SKILL_AUTHORITY_REQUIRED", "独立技能需要当前委托授权");
        createInternal(code, Json.tree(Map.of("inputs", inputs)), "TASK", actor, null, null,
                false, null, false, null, new TaskEntry(attach, null, "FLOW", target));
    }

    void createForTask(String code, JsonNode inputs, Set<String> allowedTools, Actor actor,
            java.util.function.LongConsumer attach) {
        createInternal(code, Json.tree(Map.of("inputs", inputs)), "TASK", actor, null, null,
                false, null, false, null, new TaskEntry(attach, allowedTools, "CHAT"));
    }

    void createForPlan(String code, JsonNode inputs, Set<String> allowedTools, Actor actor, boolean flow,
            java.util.function.LongConsumer attach) {
        createInternal(code, Json.tree(Map.of("inputs", inputs)), "TASK", actor, null, null,
                false, null, false, null, new TaskEntry(attach, allowedTools, flow ? "FLOW" : "CHAT"));
    }

    /**
     * 服务端解析配置版本：客户端只能提议 releaseId，摘要、环境与绑定修订全部取自 app 的
     * 激活配置投影。未声明 configReleaseId 返回 null（旧客户端原行为）。
     */
    public ConfigReference resolveConfig(String code, JsonNode req, Actor actor) {
        String requested = req == null ? "" : req.path("configReleaseId").asText("").trim();
        if (requested.isEmpty()) return null;
        if (clients == null)
            throw new PlatformException(503, "RUN_CONFIG_UNAVAILABLE", "配置版本解析暂不可用");
        JsonNode projection =
                clients.get(
                        "app",
                        "/v1/apps/" + code + "/experience?environment=" + integrationEnvironment,
                        actor);
        JsonNode ref = projection.path("configReleaseRef");
        String releaseId = ref.path("configReleaseId").asText("").trim();
        String digest = ref.path("digest").asText("").trim();
        if (releaseId.isEmpty() || !CONFIG_DIGEST_PATTERN.matcher(digest).matches())
            throw new PlatformException(
                    409, "CONFIG_RELEASE_NOT_ACTIVE", "当前应用没有可核验的激活配置版本");
        if (!requested.equals(releaseId))
            throw new PlatformException(
                    409, "CONFIG_RELEASE_NOT_ACTIVE", "请求的配置版本与当前激活版本不一致");
        if (!code.equals(projection.path("appCode").asText("")))
            throw new PlatformException(409, "CONFIG_RELEASE_NOT_ACTIVE", "激活配置版本不属于该应用");
        JsonNode profile = projection.path("integrationProfileRef");
        String profileId = profile.path("profileId").asText("").trim();
        JsonNode profileRev = profile.path("profileRev");
        String environment = profile.path("environment").asText("").trim();
        if (profileId.isEmpty() || !profileRev.isIntegralNumber() || profileRev.asLong() < 1)
            throw new PlatformException(409, "CONFIG_RELEASE_NOT_ACTIVE", "激活配置版本缺少接入档案修订");
        if (environment.isEmpty()) environment = integrationEnvironment;
        if (!environment.equals(integrationEnvironment))
            throw new PlatformException(
                    409, "CONFIG_RELEASE_NOT_ACTIVE", "激活配置版本的环境与引擎环境不一致");
        JsonNode revs =
                Json.tree(
                        List.of(
                                Map.of(
                                        "kind", "integration-profile",
                                        "profileId", profileId,
                                        "profileRev", profileRev.asLong(),
                                        "environment", environment)));
        var fixedRefs = Json.mapper().createArrayNode();
        if (projection.has("bindingRefs") && !projection.path("bindingRefs").isArray()
                || projection.path("bindingRefs").size() > 8)
            throw new PlatformException(409, "CONNECTION_BINDING_UNAVAILABLE", "激活配置执行绑定形状或预算无效");
        for (JsonNode binding : projection.path("bindingRefs")) {
            if (!binding.path("profileId").asText().matches("[a-z][a-z0-9-]{2,47}")
                    || !binding.path("profileRev").isIntegralNumber() || binding.path("profileRev").asInt() < 1
                    || !binding.path("bindingId").asText().matches("[a-z][a-z0-9-]{2,47}")
                    || !binding.path("bindingRev").isIntegralNumber() || binding.path("bindingRev").asInt() < 1
                    || !binding.path("operation").asText().matches("[a-zA-Z][a-zA-Z0-9_.\\-/:]{0,127}")
                    || !environment.equals(binding.path("environment").asText()))
                throw new PlatformException(409, "CONNECTION_BINDING_UNAVAILABLE", "激活配置缺少本环境精确执行绑定");
            fixedRefs.add(binding.deepCopy());
            var persisted = ((com.fasterxml.jackson.databind.node.ObjectNode) binding).deepCopy();
            persisted.put("kind", "connection-profile");
            ((com.fasterxml.jackson.databind.node.ArrayNode) revs).add(persisted);
        }
        // Only public, presentational fields accompany the immutable session. Execution bindings stay private.
        var display = Json.mapper().createObjectNode();
        for (String key : List.of("schemaVersion","appCode","appVersion","appName","experienceRev","configReleaseRef","title","welcomeText","capabilities","prompts"))
            if (projection.has(key)) display.set(key,projection.get(key).deepCopy());
        if (projection.path("resultPresentation").has("assistantBrand"))
            display.putObject("resultPresentation").set("assistantBrand",projection.path("resultPresentation").get("assistantBrand").deepCopy());
        return new ConfigReference(releaseId, digest, environment, revs, fixedRefs, display);
    }

    /** 只把已核验引用写入运行事实；versionRefs 保持既有版本引用不动。 */
    private void bindConfig(long runId, ConfigReference config) {
        if (config == null) return;
        store.db()
                .update(
                        "update engine.run set config_release_id=?,config_digest=?,"
                                + "environment_binding_revs=?::jsonb,config_environment=? where id=?",
                        config.releaseId(),
                        config.digest(),
                        Json.write(config.environmentBindingRevs()),
                        config.environment(),
                        runId);
    }

    public boolean iamEnabled() {
        return clients != null && clients.iamEnabled();
    }

    /**
     * Setter 注入保持既有构造器夹具不变（测试大量直接 new RunService(...)）。
     * required=false：未配置本体地址时不阻断启动，但声明 ontology 的运行会得到 503。
     */
    @Autowired(required = false)
    public void contextPacks(OntologyContextPacks packs) {
        snapshots.contextPacks(packs);
    }

    /** Setter 注入保持既有构造器夹具不变（测试大量直接 new RunService(...)）。 */
    @Autowired(required = false)
    public void runQuota(RunQuota quota) {
        this.runQuota = quota;
    }

    /**
     * EX-26：受理授权只在 {@code agent.security.mode=iam} 下由 RunAuthorityConfiguration 装配。
     * 仍走 setter 而不是构造器：非 iam 部署没有 authority-service，构造器保持既有 10 处直连夹具的形状；
     * 任一依赖缺失时 admissionProof 仍按默认拒绝回 403 IAM_ADMISSION_UNAVAILABLE。
     */
    @Autowired(required = false)
    public void runAuthority(RunAuthority authority) {
        this.runAuthority = authority;
        admissions.runAuthority(authority);
    }

    void cancelSkippedPlanRun(long task, long run) {
        if (runAuthority == null) throw RunAuthorityStore.denied();
        store.cancelSkippedPlanRun(task, run, runAuthority.currentRetained(run));
    }

    /** 与 {@link #runAuthority(RunAuthority)} 成对装配：续期结果要写回 PG 里的运行授权登记。 */
    @Autowired(required = false)
    public void admissionStore(RunAuthorityStore store) {
        this.admissionStore = store;
        admissions.admissionStore(store);
    }

    /**
     * 摘要兜底开关由部署属性注入；字段初始 true，使大量直接 new RunService(...) 的夹具保持严格语义。
     * 仅升级过渡期允许显式关闭引擎侧校验，关闭时也不把未通过校验的摘要写进运行留痕。
     */
    @Autowired
    public void promptDigestCheck(@Value("${agent.prompt.digest-check:true}") boolean enabled) {
        snapshots.promptDigestCheck(enabled);
    }

    /** 受控测试装配入口：返回快照协作对象，便于按子步做直接对照，不新增生产旁路。 */
    RunSnapshotService snapshots() {
        return snapshots;
    }

    /** 受控测试装配入口：返回受理协作对象，证明容器装配没有另 new 一份。 */
    RunAdmissionService admissions() {
        return admissions;
    }

    /** 受控测试装配入口：返回恢复协作对象，证明容器装配没有另 new 一份。 */
    RunRecoveryCoordinator recovery() {
        return recovery;
    }

    /** 绑定解析开关：字段初始 true，使直接 new RunService(...) 的夹具默认走绑定解析。 */
    @Autowired
    public void pinResolutionEnabled(
            @Value("${agent.pin.resolution-enabled:true}") boolean enabled) {
        snapshots.pinResolutionEnabled(enabled);
    }

    /** 查询哪份发布绑定；空值回落到 production，避免空属性把查询打成 environment=。 */
    @Autowired
    public void pinEnvironment(@Value("${agent.pin.environment:production}") String environment) {
        snapshots.pinEnvironment(environment);
    }

    /**
     * PLAT-20 T20.1：运行环境标注开关，取值与 /health/data（DataHealthService）同源——
     * AGENT_DEMO_MODE=true 即 DEMO，否则 REAL；只做标注，不做任何行为分支。
     * 字段初始 false，使大量直接 new RunService(...) 的夹具保持 REAL 语义。
     */
    private boolean demoMode = false;

    @Autowired
    public void demoMode(@Value("${AGENT_DEMO_MODE:false}") String demoMode) {
        this.demoMode = Boolean.parseBoolean(demoMode == null ? "" : demoMode.trim());
    }

    /**
     * PLAT-20 T20.1：运行创建即冻结的标注——写入快照顶层 runtime 对象（与 T13 的 contextPack
     * 同层级，不另造并行结构），随 run 记录不可变。environment 缺省语义定死为 REAL：无演示
     * 标记（AGENT_DEMO_MODE 缺失/false）的环境一律标 REAL，与 /health/data 取值同源；旧运行
     * 记录不回填。dataset 引用只在入参携带非空 datasetVersion 时透传，缺失不落键、不伪造。
     */
    static void annotateRuntime(
            com.fasterxml.jackson.databind.node.ObjectNode snapshot,
            boolean demoMode,
            JsonNode req) {
        var runtime = snapshot.putObject("runtime");
        runtime.put("environment", demoMode ? "DEMO" : "REAL");
        runtime.put("demoMode", demoMode);
        runtime.put("sourceProtocol", 2);
        String datasetVersion = req == null ? null : req.path("datasetVersion").asText("").trim();
        if (!datasetVersion.isBlank()) runtime.put("datasetVersion", datasetVersion);
    }

    /**
     * PLAT-20 T20.1：把冻结快照里的运行环境标注铺到运行详情顶层，演示运行借此区分。
     * 旧运行快照没有 runtime 对象时一个键都不铺——详情形状与历史版本逐键兼容，不补 null。
     */
    public static void surfaceRuntimeAnnotation(
            Map<String, Object> status, JsonNode snapshotJson) {
        var runtime = snapshotJson.path("runtime");
        if (!runtime.isObject()) return;
        if (runtime.hasNonNull("environment"))
            status.put("environment", runtime.path("environment").asText());
        if (runtime.hasNonNull("demoMode"))
            status.put("demoMode", runtime.path("demoMode").asBoolean());
        if (runtime.hasNonNull("datasetVersion"))
            status.put("datasetVersion", runtime.path("datasetVersion").asText());
    }

    /**
     * PLAT-14 T14.1：工具是否属于所选档案。选择只读两条声明数据——工具引用上的 profiles 数组
     * 与应用配置的 toolProfile 字符串；profile 名是自由约定的标签（任意字符串都合法），不存在
     * 按路线或软件名分支的代码路径（开发计划 §6.1 禁止路线特判）。profile 未声明（空白）→
     * 任何工具都可见，等价既有行为；未声明 profiles 的工具不属于任何档案。
     */
    static boolean toolInProfile(JsonNode ref, String profile) {
        if (profile == null || profile.isBlank()) return true;
        for (JsonNode name : ref.path("profiles"))
            if (profile.equals(name.asText())) return true;
        return false;
    }

    /**
     * PLAT-14 T14.1：档案选择留痕——写快照顶层 toolSelection（与 T13 contextPack、T20 runtime
     * 同层级，不另造并行结构），随 run 记录不可变，运行详情经 surfaceToolSelection 透出。
     * 语义定死：声明了 profile 但没有任何工具命中时放行空工具集继续运行（不拒绝启动），
     * warning 显式留痕。存量应用未使用任何档案键（toolProfile/profiles/enabled）时不落键，
     * 冻结快照与历史版本逐键一致。
     */
    static void annotateToolSelection(
            com.fasterxml.jackson.databind.node.ObjectNode snapshot,
            String profile,
            List<String> selected,
            List<Map<String, String>> excluded,
            boolean declared) {
        if (!declared) return;
        var trace = snapshot.putObject("toolSelection");
        if (profile != null && !profile.isBlank()) trace.put("profile", profile);
        var picked = trace.putArray("selected");
        selected.forEach(picked::add);
        if (!excluded.isEmpty()) {
            var skipped = trace.putArray("excluded");
            for (Map<String, String> item : excluded) skipped.add(Json.tree(item));
        }
        if (profile != null && !profile.isBlank() && selected.isEmpty())
            trace.put(
                    "warning",
                    "已声明工具档案 " + profile + " 但没有任何工具命中，本次运行以空工具集执行");
    }

    /**
     * PLAT-14 T14.1：把冻结快照里的工具档案留痕铺到运行详情顶层。旧运行快照没有
     * toolSelection 对象时一个键都不铺——详情形状与历史版本逐键兼容，不补 null。
     */
    public static void surfaceToolSelection(Map<String, Object> status, JsonNode snapshotJson) {
        var selection = snapshotJson.path("toolSelection");
        if (selection.isObject()) status.put("toolSelection", selection.deepCopy());
    }

    private static boolean dependency(JsonNode value) {
        return !value.isMissingNode()
                && !value.isNull()
                && (!value.isContainerNode() || !value.isEmpty());
    }

    private void requirePublishedFlow(JsonNode snapshot) { GraphRules.requirePublishedFlow(snapshot); }

    private void requireFirstChat(JsonNode snapshot, JsonNode inputs, boolean admittedTask) {
        // Direct AGENT tasks already hold a portal admission pinned to this published app version.
        if ((!publishedInitialEnabled && !admittedTask) || initialMaterials == null || initialChunks == null)
            throw RunAuthorityStore.denied();
        if (!snapshot.path("dependencyVersions").path("modelRefs").isArray()
                || snapshot.path("dependencyVersions").path("modelRefs").isEmpty())
            throw new PlatformException(409, "BINDING_NOT_FROZEN", "应用版本尚未冻结模型引用");
        InitialChatRules.requireSources(snapshot, inputs);
        ModelInputMaterials.initialOutputPolicy(snapshot.path("config").path("output"));
        FrozenModels.reference(snapshot, InitialChatRules.entryId(snapshot));
    }

    private Map<String, Object> replayPublished(
            Map<String, Object> metadata,
            String code,
            JsonNode request,
            String trigger,
            Actor actor) {
        // The three requestId branches return metadata only while locked. One protected RR view
        // supplies both original replay validation and the complete response after the lock ends.
        String id = metadata.get("public_id").toString();
        boolean evaluation = "EVALUATION".equals(trigger) && "EVALUATION".equals(metadata.get("trigger_type"));
        if (!(evaluation || "TASK".equals(metadata.get("trigger_type"))
                || "CHAT".equals(metadata.get("trigger_type")) && (publishedInitialEnabled
                        || PortalRuntimeRoutes.isSessionTurn(AuthorityContext.current())))
                || !"FULL".equals(metadata.get("mode"))
                || !code.equals(metadata.get("app_code"))
                || !actor.tenantId().equals(metadata.get("tenant_id"))
                || !actor.principalId().equals(metadata.get("principal_id")))
            throw RunAuthorityStore.denied();
        var view = store.statusPublished(id, actor);
        if (!metadata.get("trigger_type").equals(view.run().get("trigger_type"))
                || !"FULL".equals(view.run().get("mode"))) throw RunAuthorityStore.denied();
        admissions.verifyReplay(view.run(), code, request, trigger);
        if (evaluation && !TraceStore.json(view.run().get("snapshot")).path("runtime").path("datasetVersion")
                .equals(request.path("datasetVersion"))) {
            throw new PlatformException(409, "REQUEST_CONFLICT", "请求号已绑定其他数据集版本");
        }
        if (evaluation && admissionStore.renewEvaluation(((Number) metadata.get("id")).longValue(),
                view.proof())) {
            scheduler.created(((Number) metadata.get("id")).longValue(), null);
        }
        return composeStatus(id, actor, view);
    }

    public Map<String, Object> reproduceFrozen(String id, JsonNode req, Actor actor) {
        var original = store.run(id, actor);
        ControlledReplay.preflight(store, original, actor);
        if (original.get("controlled_draft_skill_version_id") != null)
            throw new PlatformException(
                    409, "CONTROLLED_DRAFT_RECREATE_REQUIRED", "草稿验收不能从旧合同直接复现");
        var source =
                (com.fasterxml.jackson.databind.node.ObjectNode)
                        TraceStore.json(original.get("snapshot")).deepCopy();
        source.set(
                "controlledReplay",
                Json.tree(
                        Map.of(
                                "sourceRunId",
                                id,
                                "sourceDigest",
                                req.path("sourceDigest").asText(),
                                "mode",
                                "CONTROLLED",
                                "externalCalls",
                                0)));
        var input = Json.object();
        input.put("requestId", "controlled:" + id + ":" + req.path("requestId").asText());
        input.set("inputs", TraceStore.json(original.get("inputs")));
        input.put("mode", "FULL");
        return createInternal(
                original.get("app_code").toString(), input, "DEBUG", actor, source, null, true);
    }

    public Map<String, Object> reexecuteFrozen(String id, JsonNode req, Actor actor) {
        var original = store.run(id, actor);
        if (original.get("controlled_draft_skill_version_id") != null)
            throw new PlatformException(
                    409, "CONTROLLED_DRAFT_RECREATE_REQUIRED", "草稿验收必须从当前精确合同重新创建");
        JsonNode published =
                clients.get(
                        "app", "/internal/apps/" + original.get("app_code") + "/published", actor);
        var source =
                (com.fasterxml.jackson.databind.node.ObjectNode)
                        TraceStore.json(original.get("snapshot")).deepCopy();
        source.remove("controlledReplay");
        source.set(
                "reexecution",
                Json.tree(
                        Map.of(
                                "sourceRunId",
                                id,
                                "sourceDigest",
                                req.path("sourceDigest").asText(),
                                "mode",
                                "REEXECUTE",
                                "currentServices",
                                true)));
        var input = Json.object();
        input.put("requestId", "reexecute:" + id + ":" + req.path("requestId").asText());
        input.set("inputs", TraceStore.json(original.get("inputs")));
        input.put("mode", "FULL");
        return createInternal(
                original.get("app_code").toString(), input, "DEBUG", actor, source, null);
    }

    public Map<String, Object> createSessionTurn(
            String code, JsonNode request, JsonNode trustedSnapshot, Actor actor) {
        return createInternal(code, request, "TASK", actor, trustedSnapshot, null);
    }

    private Map<String, Object> createInternal(
            String code,
            JsonNode req,
            String trigger,
            Actor actor,
            JsonNode trustedSnapshot,
            Long controlledDraftId) {
        return createInternal(code, req, trigger, actor, trustedSnapshot, controlledDraftId, false);
    }

    private Map<String, Object> createInternal(
            String code,
            JsonNode req,
            String trigger,
            Actor actor,
            JsonNode trustedSnapshot,
            Long controlledDraftId,
            boolean recordedReplay) {
        return createInternal(
                code,
                req,
                trigger,
                actor,
                trustedSnapshot,
                controlledDraftId,
                recordedReplay,
                null,
                false);
    }

    private Map<String, Object> createInternal(
            String code,
            JsonNode req,
            String trigger,
            Actor actor,
            JsonNode trustedSnapshot,
            Long controlledDraftId,
            boolean recordedReplay,
            RunScheduler.Admission suppliedTicket,
            boolean acceptedReservation) {
        return createInternal(
                code,
                req,
                trigger,
                actor,
                trustedSnapshot,
                controlledDraftId,
                recordedReplay,
                suppliedTicket,
                acceptedReservation,
                null);
    }

    private Map<String, Object> createInternal(
            String code,
            JsonNode req,
            String trigger,
            Actor actor,
            JsonNode trustedSnapshot,
            Long controlledDraftId,
            boolean recordedReplay,
            RunScheduler.Admission suppliedTicket,
            boolean acceptedReservation,
            ConfigReference config) {
        return createInternal(code, req, trigger, actor, trustedSnapshot, controlledDraftId,
                recordedReplay, suppliedTicket, acceptedReservation, config, null);
    }

    private Map<String, Object> createInternal(
            String code, JsonNode req, String trigger, Actor actor, JsonNode trustedSnapshot,
            Long controlledDraftId, boolean recordedReplay, RunScheduler.Admission suppliedTicket,
            boolean acceptedReservation, ConfigReference config, TaskEntry taskEntry) {
        // REQUIRED can join an ambient transaction. Reject it before any refresh/app I/O so
        // this admission owns the real outer commit boundary (Spring 6.2.7 TransactionTemplate).
        final boolean protectedAdmission = iamEnabled();
        final boolean candidateAdmission = protectedAdmission && "EVALUATION".equals(trigger);
        final boolean evaluationTurn = candidateAdmission && trustedSnapshot != null;
        final boolean portalTurn = protectedAdmission && acceptedReservation && trustedSnapshot != null
                && PortalRuntimeRoutes.isSessionTurn(AuthorityContext.current());
        admissions.requireNoAmbientTransaction(protectedAdmission);
        if (protectedAdmission && !candidateAdmission)
            RunAdmissionService.requirePublishedRequest(
                    req,
                    trigger,
                    portalTurn ? null : trustedSnapshot,
                    controlledDraftId,
                    recordedReplay,
                    portalTurn ? null : suppliedTicket,
                    acceptedReservation && !portalTurn);
        if (code == null || code.isBlank() || code.length() > 64 || !req.path("inputs").isObject())
            throw new PlatformException(400, "RUN_INPUT_INVALID", "请提供应用编码和对象类型inputs");
        if (req.has("versionNo") && req.path("versionNo").asInt() < 1)
            throw new PlatformException(400, "VERSION_INVALID", "版本号必须大于零");
        final RetainedAuthorization opening =
                candidateAdmission ? admissions.evaluationOpening(code, req, actor, evaluationTurn)
                        : portalTurn ? admissions.portalSessionOpening(code, trustedSnapshot, actor)
                        : admissions.opening(code, actor, protectedAdmission, taskEntry != null);
        if (trigger.equals("DEBUG")) actor.requireRole("EDITOR");
        if (candidateAdmission) {
            if (!evaluationTurn) verifyCandidate(req.path("frozenCandidate"), req, code);
            var identity = new ArrayList<>(List.of(req.path("evalReportId"), req.path("caseId")));
            if (evaluationTurn) identity.add(req.path("turnNo"));
            ((com.fasterxml.jackson.databind.node.ObjectNode) req).put("requestId",
                    "evaluation-" + Digest.sha256(Json.canonical(identity)));
        } else if (trigger.equals("EVALUATION") && trustedSnapshot != null && trustedSnapshot.has("evaluationConversation"))
            ((com.fasterxml.jackson.databind.node.ObjectNode) req).put("requestId","evt_"+Digest.sha256(Json.canonical(Map.of(
                    "tenant",actor.tenantId(),"principal",actor.principalId(),"binding",trustedSnapshot.path("evaluationConversation"),
                    "turn",trustedSnapshot.path("chatSession").path("turnNo")))).substring(0,44));
        else if (trigger.equals("EVALUATION") && req.has("evalReportId") && req.has("caseId"))
            ((com.fasterxml.jackson.databind.node.ObjectNode) req)
                    .put(
                            "requestId",
                            "evaluation:"
                                    + req.path("evalReportId").asText()
                                    + ":"
                                    + req.path("caseId").asText());
        var prior = admissions.existing(actor, req, protectedAdmission);
        if (prior != null) {
            if (protectedAdmission) return replayPublished(prior, code, req, trigger, actor);
            admissions.verifyReplay(prior, code, req, trigger);
            return status(prior.get("public_id").toString(), actor);
        }
        var reservation =
                admissions.reserve(
                        actor,
                        req,
                        code,
                        trigger,
                        protectedAdmission,
                        opening,
                        suppliedTicket,
                        acceptedReservation);
        RunScheduler.Admission admission = reservation.slot();
        if (reservation.replay() != null)
            return protectedAdmission
                    ? replayPublished(reservation.replay(), code, req, trigger, actor)
                    : status(reservation.replay().get("public_id").toString(), actor);
        try {
            String path =
                    trigger.equals("DEBUG")
                            ? "/internal/apps/" + code + "/snapshot?draft=true"
                            : trigger.equals("EVALUATION") && req.has("candidateSha256")
                                    ? "/internal/apps/"
                                            + code
                                            + "/candidate?draftRev="
                                            + req.path("draftRev").asLong()
                                            + "&candidateSha256="
                                            + req.path("candidateSha256").asText()
                                    : req.has("versionNo")
                                            ? "/internal/apps/"
                                                    + code
                                                    + "/versions/"
                                                    + req.path("versionNo").asInt()
                                            : "/internal/apps/" + code + "/published";
            JsonNode published =
                    trustedSnapshot != null
                            ? trustedSnapshot
                            : req.has("frozenCandidate") && trigger.equals("EVALUATION")
                                    ? verifyCandidate(req.path("frozenCandidate"), req, code)
                                    : protectedAdmission
                                            ? clients.published(code, opening)
                                            : clients.get("app", path, actor);
            if (published.has("planSkillTarget")) throw RunAuthorityStore.denied();
            if (protectedAdmission && !candidateAdmission && !portalTurn) {
                RuntimeReleaseSkills.requireAdmission(clients, opening, code, published);
            }
            JsonNode source = taskEntry != null && taskEntry.skillTarget() != null
                    ? PlanSkill.project(published, taskEntry.skillTarget()) : published;
            if (taskEntry != null && !taskEntry.applicationType().equals(source.path("type").asText()))
                throw new PlatformException(409, taskEntry.applicationType().equals("FLOW") ? "PLAN_FLOW_MISMATCH" : "CHAT_REQUIRED",
                        "步骤所需的应用类型与固定发布版本不符");
            final boolean firstChat = protectedAdmission && "CHAT".equals(source.path("type").asText());
            if (firstChat && candidateAdmission) {
                if (initialMaterials == null) throw RunAuthorityStore.denied();
                if (!evaluationTurn && (source.has("chatSession") || source.has("evaluationConversation")
                        || source.has("evaluationHistory"))) throw RunAuthorityStore.denied();
                InitialChatRules.requireEvaluationSources(source, req.path("inputs"));
                FrozenModels.reference(source, InitialChatRules.entryId(source));
                ModelInputMaterials.initialOutputPolicy(source.path("config").path("output"));
            } else if (portalTurn) {
                InitialChatRules.requirePortalSources(source, req.path("inputs"));
                if (initialMaterials == null || initialChunks == null) throw RunAuthorityStore.denied();
                FrozenModels.reference(source, InitialChatRules.entryId(source));
                ModelInputMaterials.initialOutputPolicy(source.path("config").path("output"));
            } else if (firstChat) requireFirstChat(source, req.path("inputs"), taskEntry != null);
            else if (protectedAdmission) requirePublishedFlow(source);
            final String actualTrigger =
                    trigger.equals("TASK") && source.path("type").asText().equals("CHAT")
                            ? "CHAT"
                            : trigger;
            JsonNode snapshot =
                    recordedReplay || firstChat
                            ? source.deepCopy()
                            : prepareSnapshot(source, actor, controlledDraftId);
            if (recordedReplay) {
                ControlledReplay.guard(
                        snapshot.path("config").path("guard").isObject()
                                ? snapshot.path("config").path("guard")
                                : Json.object(),
                        actor);
                long modelId = snapshot.path("config").path("modelEntryId").asLong();
                if (modelId > 0) FrozenModels.reference(snapshot, modelId);
            }
            // All new run entry points share the frozen declaration gate. An invalid request
            // must fail before model binding, run/attempt creation or any paid dispatch.
            // Previously accepted requestIds above keep their original idempotent read semantics.
            validateCapabilitySnapshot(snapshot);
            if (trigger.equals("DEBUG") && trustedSnapshot == null)
                DraftTrial.freeze(snapshot, req, actor);
            if (taskEntry != null && taskEntry.allowedTools() != null)
                restrictTaskTools(snapshot, taskEntry.allowedTools(), firstChat);
            // A chat session contains skill references. Only this authorised, resolved
            // run snapshot contains the actual tool contracts. Never trust a client-provided list.
            final JsonNode admittedInputs=acceptedReservation && trustedSnapshot!=null && snapshot.path("chatSession").hasNonNull("sessionId")
                    ? ManagedTurnIntent.freeze(snapshot,req,code,snapshot.path("chatSession").path("sessionId").asText(),actor.tenantId(),actor.principalId()).path("inputs")
                    : req.path("inputs");
            InputDeclarations.validate(snapshot, admittedInputs);
            // 新运行必须冻结对象与精确参数；旧run仍按原快照核验，缺绑定只会是UNKNOWN。
            cn.agentplatform.common.goal.GoalContract.requireBindings(snapshot.path("config"));
            if (!recordedReplay && !firstChat) freezeModelRefs(snapshot, trigger, actor);
            if (trigger.equals("DEBUG"))
                ((com.fasterxml.jackson.databind.node.ObjectNode) snapshot)
                        .set(
                                "debugControls",
                                Json.tree(
                                        Map.of(
                                                "breakpoints",
                                                req.path("breakpoints"),
                                                "mocks",
                                                req.path("mocks"))));
            // PLAT-20 T20.1：环境标注必须在冻结前写入。放在这里（而非 prepareSnapshot）是为了
            // 覆盖全部创建路径——录制重放与首发 CHAT 不走 prepareSnapshot；重放产生的是新 run
            // 记录，按当前进程环境标注。引擎对 runtime 键有所有权，应用快照同名键被有意覆盖。
            if (snapshot instanceof com.fasterxml.jackson.databind.node.ObjectNode annotated)
                annotateRuntime(annotated, demoMode, req);
            if (!recordedReplay && config != null && !config.bindingRefs().isEmpty()) {
                // 来源是app已核验激活配置；冻结后首次、重试与恢复均只读同一修订。
                var frozenConfig = ((com.fasterxml.jackson.databind.node.ObjectNode) snapshot).withObject("config");
                frozenConfig.set("bindingRefs", config.bindingRefs().deepCopy());
            }
            final JsonNode frozen = snapshot, graph = snapshot.path("definition");
            if (trigger.equals("EVALUATION")
                    && req.has("candidateSha256")
                    && !req.path("candidateSha256")
                            .asText()
                            .equals(snapshot.path("candidateSha256").asText()))
                throw new PlatformException(409, "CANDIDATE_MISMATCH", "候选摘要不一致");
            if (graph.path("nodes").isArray()) {
                Map<String, List<String>> out = new HashMap<>();
                List<String> ids = new ArrayList<>();
                for (JsonNode n : graph.path("nodes")) {
                    String id = n.path("id").asText();
                    if (ids.contains(id))
                        throw new PlatformException(400, "DUPLICATE_NODE", "节点编码重复");
                    ids.add(id);
                    out.put(id, new ArrayList<>());
                }
                for (JsonNode e : graph.path("edges")) {
                    if (!out.containsKey(e.path("from").asText()))
                        throw new PlatformException(400, "UNKNOWN_EDGE", "连线起点不存在");
                    out.get(e.path("from").asText()).add(e.path("to").asText());
                }
                GraphRules.validateDag(ids, out);
            }
            // PLAT-19 T19.1：三级 token 配额在 engine.run 插入前、受理事务外判定（只读窗口求和），
            // 超限以 QUOTA 完整信封拒绝；protected/legacy 两个插入路径都经过此处，被拒运行不落库，
            // admission 槽位由外层 finally 释放。开关关闭（默认）或夹具未装配时旁路。
            if (runQuota != null) runQuota.requireRunAdmission(actor, code, frozen);
            final RetainedAuthorization admissionProof =
                    candidateAdmission ? admissions.evaluationOpening(code, req, actor, evaluationTurn)
                            : portalTurn ? admissions.portalSessionOpening(code, trustedSnapshot, actor)
                            : admissions.bind(code, actor, protectedAdmission, taskEntry != null);
            if (protectedAdmission) admissions.requireInitialCoverage(admissionProof);
            final var created = new java.util.concurrent.atomic.AtomicBoolean(!protectedAdmission);
            String id =
                    protectedAdmission
                            ? null
                            : "r_" + UUID.randomUUID().toString().replace("-", "");
            java.util.function.Supplier<Long> persist =
                    () ->
                            store.atomic(
                                    () -> {
                                        admissions.begin(admissionProof);
                                        Long reused =
                                                admissions.lockAndReuse(
                                                        actor,
                                                        req,
                                                        code,
                                                        trigger,
                                                        protectedAdmission,
                                                        admissionProof);
                                        if (reused != null) return reused;
                                        Map<String, Object> guard =
                                                Map.of(
                                                        "tenantId",
                                                        actor.tenantId(),
                                                        "principalId",
                                                        actor.principalId(),
                                                        "roles",
                                                        actor.roles(),
                                                        "attributes",
                                                        actor.attributes(),
                                                        "snapshotAt",
                                                        java.time.Instant.now().toString());
                                        Object version =
                                                trigger.equals("DEBUG")
                                                                || req.has("candidateSha256")
                                                        ? null
                                                        : frozen.path("appVersionId").isNumber()
                                                                ? frozen.path("appVersionId")
                                                                        .asLong()
                                                                : frozen.path("versionId")
                                                                                .isNumber()
                                                                        ? frozen.path("versionId")
                                                                                .asLong()
                                                                        : null;
                                        if (!trigger.equals("DEBUG")
                                                && !req.has("candidateSha256")
                                                && version == null)
                                            throw new PlatformException(
                                                    409, "PUBLISHED_VERSION_REQUIRED", "请先发布应用");
                                        long rid =
                                                candidateAdmission
                                                        ? admissionStore.createEvaluation(admissionProof, frozen, req,
                                                                Json.tree(versionRefs(source, frozen, req)),
                                                                Json.tree(initialBudget(frozen.path("config"))))
                                                        : protectedAdmission
                                                        ? firstChat ? admissionStore.createPublishedFirstChat(
                                                                admissionProof,
                                                                frozen,
                                                                admittedInputs,
                                                                Json.tree(
                                                                        versionRefs(
                                                                                source, frozen,
                                                                                req)),
                                                                Json.tree(
                                                                        initialBudget(
                                                                                frozen.path(
                                                                                        "config"))),
                                                                "FULL",
                                                                req.hasNonNull("requestId")
                                                                        ? req.path("requestId")
                                                                                .asText()
                                                                        : null,
                                                                portalTurn ? InitialChatRules.portalLabels(frozen) : Set.of())
                                                        : admissionStore.createPublished(
                                                                admissionProof,
                                                                frozen,
                                                                admittedInputs,
                                                                Json.tree(
                                                                        versionRefs(
                                                                                source, frozen,
                                                                                req)),
                                                                Json.tree(
                                                                        initialBudget(
                                                                                frozen.path(
                                                                                        "config"))),
                                                                "FULL",
                                                                req.hasNonNull("requestId")
                                                                        ? req.path("requestId")
                                                                                .asText()
                                                                        : null,
                                                                Set.of())
                                                        : store.db()
                                                                .queryForObject(
                                                                        "insert into"
                                                                            + " engine.run(public_id,app_code,app_version_id,debug_snapshot,eval_candidate,trigger_type,status,principal_id,tenant_id,input_ref,version_refs,guard_ctx,budget,snapshot,inputs,mode,request_id)"
                                                                            + " values(?,?,?,?::jsonb,?::jsonb,?,'PENDING',?,?,?,?::jsonb,?::jsonb,?::jsonb,?::jsonb,?::jsonb,?,?)"
                                                                            + " returning id",
                                                                        Long.class,
                                                                        id,
                                                                        code,
                                                                        version,
                                                                        trigger.equals("DEBUG")
                                                                                ? Json.write(frozen)
                                                                                : null,
                                                                        trigger.equals("EVALUATION")
                                                                                        && req.has(
                                                                                                "candidateSha256")
                                                                                ? Json.write(req)
                                                                                : null,
                                                                        actualTrigger,
                                                                        actor.principalId(),
                                                                        actor.tenantId(),
                                                                        "pg:run/" + id + "/input",
                                                                        Json.write(
                                                                                versionRefs(
                                                                                        source,
                                                                                        frozen,
                                                                                        req)),
                                                                        Json.write(guard),
                                                                        Json.write(
                                                                                initialBudget(
                                                                                        frozen.path(
                                                                                                "config"))),
                                                                        Json.write(frozen),
                                                                        Json.write(
                                                                                admittedInputs),
                                                                        req.path("mode")
                                                                                .asText("FULL"),
                                                                        req.hasNonNull("requestId")
                                                                                ? req.path(
                                                                                                "requestId")
                                                                                        .asText()
                                                                                : null);
                                        bindConfig(rid, config);
                                        if (protectedAdmission) {
                                            created.set(true);
                                            AuthorityContext.requireBound(admissionProof);
                                        }
                                        int seq = 0;
                                        if (controlledDraftId != null) {
                                            String skillState =
                                                    source.path("controlledSkillVersion")
                                                            .path("status")
                                                            .asText();
                                            store.db()
                                                    .update(
                                                            "update engine.run set"
                                                                + " controlled_skill_test_version_id=?,controlled_skill_test_digest=?,controlled_skill_test_status=?"
                                                                + " where id=?",
                                                            controlledDraftId,
                                                            source.path("controlledSkillDigest")
                                                                    .asText(),
                                                            skillState,
                                                            rid);
                                            if (skillState.equals("DRAFT"))
                                                store.db()
                                                        .update(
                                                                "update engine.run set"
                                                                    + " controlled_draft_skill_version_id=?,controlled_draft_skill_digest=?"
                                                                    + " where id=?",
                                                                controlledDraftId,
                                                                source.path("controlledSkillDigest")
                                                                        .asText(),
                                                                rid);
                                        }
                                        if (graph.path("nodes").isArray()
                                                && !graph.path("nodes").isEmpty()) {
                                            for (JsonNode n : graph.path("nodes"))
                                                if (protectedAdmission) {
                                                    store.createNode(
                                                            rid,
                                                            n.path("id").asText(),
                                                            ++seq,
                                                            n.path("type").asText(),
                                                            n,
                                                            admissionProof);
                                                    AuthorityContext.requireBound(admissionProof);
                                                } else
                                                    store.db()
                                                            .update(
                                                                    "insert into"
                                                                        + " engine.node_instance(run_id,node_def_id,step_seq,node_type,status,definition)"
                                                                        + " values(?,?,?,?,'READY',?::jsonb)",
                                                                    rid,
                                                                    n.path("id").asText(),
                                                                    ++seq,
                                                                    n.path("type").asText(),
                                                                    Json.write(n));
                                        } else if (firstChat) {
                                            // The real AGENT and every node scope commit with admission.
                                            store.createNode(rid, null, 1, "AGENT", Json.tree(Map.of("type", "AGENT")), admissionProof);
                                        } else
                                            store.db()
                                                    .update(
                                                            "insert into"
                                                                + " engine.node_instance(run_id,step_seq,node_type,status,definition)"
                                                                + " values(?,1,'AGENT','READY','{\"type\":\"AGENT\"}'::jsonb)",
                                                            rid);
                                        if (evaluationTurn || portalTurn) store.attachSessionTurn(rid, frozen, admissionProof);
                                        if (taskEntry != null) taskEntry.attach().accept(rid);
                                        if (protectedAdmission) {
                                            AuthorityContext.requireBound(admissionProof);
                                            admissions.requireInitialCoverage(admissionProof);
                                        }
                                        return rid;
                                    });
            long run =
                    admission != null
                            ? acceptedReservation
                                    ? admission.completeReservation(persist)
                                    : admission.persist(persist)
                            : acceptedReservation ? persist.get() : scheduler.persistNew(persist);
            // This is after the outer TransactionTemplate has committed and cleaned up. Failure
            // now preserves PENDING in PG, releases Admission in finally, and sends no stale nudge.
            if (protectedAdmission) AuthorityContext.requireBound(admissionProof);
            var responseMetadata =
                    store.db()
                            .queryForMap(
                                    "select"
                                        + " id,public_id,app_code,trigger_type,mode,tenant_id,principal_id"
                                        + " from engine.run where id=?",
                                    run);
            String publicId = responseMetadata.get("public_id").toString();
            if (protectedAdmission && !created.get())
                return replayPublished(responseMetadata, code, req, trigger, actor);
            // The committed metadata SELECT can wait beyond the proof even though commit passed.
            // Fence the actual notification after that query; durable PENDING remains recoverable.
            if (protectedAdmission) AuthorityContext.requireBound(admissionProof);
            scheduler.created(run, admission);
            if (protectedAdmission) AuthorityContext.requireBound(admissionProof);
            if (taskEntry != null) return Map.of("runId", publicId);
            return protectedAdmission
                    ? composeStatus(publicId, actor, store.statusPublished(publicId, actor))
                    : status(publicId, actor);
        } finally {
            if (admission != null) admission.close();
        }
    }

    private JsonNode verifyCandidate(JsonNode snapshot, JsonNode req, String code) {
        return snapshots.verifyCandidate(snapshot, req, code);
    }

    /**
     * Server-built acceptance snapshot, never an application/body flag allowing arbitrary drafts.
     */
    public Map<String, Object> createDraftTest(JsonNode request, Actor actor) {
        actor.requireRole("EDITOR");
        actor.requireRole("SERVICE");
        long id = request.path("skillVersionId").asLong();
        if (id < 1 || !request.path("inputs").isObject())
            throw new PlatformException(400, "DRAFT_TEST_INVALID", "请提供精确技能版本与对象inputs");
        JsonNode version = clients.get("skill", "/internal/skill-versions/" + id, actor);
        if (version.path("skillStatus").asText().equals("DISABLED"))
            throw new PlatformException(409, "SKILL_UNAVAILABLE", "技能已停用，不能创建受控连接测试");
        if (!Set.of("DRAFT", "PUBLISHED", "ARCHIVED").contains(version.path("status").asText())
                || version.path("skillVersionId").asLong() != id)
            throw new PlatformException(
                    409, "EXACT_SKILL_VERSION_REQUIRED", "受控连接测试必须绑定精确草稿、已发布或归档版本");
        JsonNode contract = version.path("definition");
        String digest = version.path("digest").asText(version.path("sha256").asText());
        if (!contract.isObject() || !Digest.sha256(Json.canonical(contract)).equals(digest))
            throw new PlatformException(409, "DRAFT_CONTRACT_MISMATCH", "技能草稿合同摘要不一致");
        String code = version.path("code").asText();
        int number = version.path("versionNo").asInt();
        if (code.isBlank() || number < 1)
            throw new PlatformException(409, "DRAFT_METADATA_INVALID", "技能草稿缺少精确版本元数据");
        var graph = Json.object();
        graph.put("definitionVersion", "1.0");
        graph.put("trigger", "TASK");
        graph.put("entry", "start");
        graph.set("inputs", Json.tree(List.of()));
        graph.set(
                "outputs",
                Json.tree(List.of(Map.of("name", "result", "from", "${draft_skill.output}"))));
        graph.set(
                "nodes",
                Json.tree(
                        List.of(
                                Map.of("id", "start", "type", "START"),
                                Map.of(
                                        "id",
                                        "draft_skill",
                                        "type",
                                        "SKILL",
                                        "skillRef",
                                        Map.of(
                                                "code",
                                                code,
                                                "version",
                                                number,
                                                "skillVersionId",
                                                id),
                                        "args",
                                        request.path("inputs")),
                                Map.of("id", "end", "type", "END"))));
        graph.set(
                "edges",
                Json.tree(
                        List.of(
                                Map.of("from", "start", "to", "draft_skill"),
                                Map.of("from", "draft_skill", "to", "end"))));
        graph.set("joins", Json.tree(List.of()));
        graph.set(
                "executionRules",
                Json.tree(Map.of("parallel", false, "maxParallel", 1, "cyclesForbidden", true)));
        var snapshot = Json.object();
        snapshot.put("appCode", "skill_test_" + id);
        snapshot.put("type", "FLOW");
        snapshot.put("draftRev", number);
        snapshot.set(
                "config",
                Json.tree(
                        Map.of(
                                "guard",
                                version.path("guard"),
                                "skillRefs",
                                List.of(Map.of("code", code, "version", number)))));
        // 接入导入绑定只读skill内部精确版本返回的不可变回执，绝不采信测试请求自报目的地。
        if(request.has("executionBindingRefs")||request.has("bindingRefs"))
            throw new PlatformException(400,"DRAFT_TEST_BINDING_FORBIDDEN","受控测试连接必须来自服务端导入回执");
        JsonNode receipt=version.path("onboardingReceiptRef"),refs=version.path("executionBindingRefs");
        if(!receipt.isMissingNode()||!refs.isMissingNode()) {
            if(!receipt.isObject()||!refs.isArray()||refs.size()!=1
                    ||receipt.path("skillVersionId").asLong()!=id||!digest.equals(receipt.path("sha256").asText())
                    ||!Digest.sha256(Json.canonical(refs)).equals(receipt.path("bindingRefsDigest").asText())
                    ||!receipt.path("sessionId").asText().matches("os_[a-f0-9]{32}")
                    ||!receipt.path("planSha256").asText().matches("[a-f0-9]{64}"))
                throw new PlatformException(409,"ONBOARDING_IMPORT_BINDING_MISMATCH","技能导入回执与受控测试精确合同不一致");
            if(request.has("onboardingReceiptRef")&&!Json.canonical(request.path("onboardingReceiptRef")).equals(Json.canonical(receipt)))
                throw new PlatformException(409,"ONBOARDING_IMPORT_BINDING_MISMATCH","受控测试来源指纹已变化");
            ((com.fasterxml.jackson.databind.node.ObjectNode)snapshot.path("config")).set("bindingRefs",refs.deepCopy());
            snapshot.set("onboardingReceiptRef",receipt.deepCopy());
        } else if(request.has("onboardingReceiptRef"))
            throw new PlatformException(409,"ONBOARDING_IMPORT_BINDING_MISMATCH","技能当前精确版本没有匹配导入回执");
        snapshot.set("definition", graph);
        snapshot.set("controlledSkillVersion", version);
        snapshot.set("controlledSkillContract", contract);
        snapshot.put("controlledSkillDigest", digest);
        var input = (com.fasterxml.jackson.databind.node.ObjectNode) request.deepCopy();
        input.put("mode", "FULL");
        input.put("controlledContractDigest", digest);
        return createInternal("skill_test_" + id, input, "DEBUG", actor, snapshot, id);
    }

    private Object versionRefs(JsonNode source, JsonNode frozen, JsonNode req) {
        return snapshots.versionRefs(source, frozen, req);
    }

    private Object initialBudget(JsonNode config) {
        var limits = Json.object();
        limits.put("maxSteps", 25);
        limits.put("modelCalls", 40);
        limits.put("totalTokens", 200000);
        limits.put("totalDurationMs", 600000);
        limits.put("maxDepth", 2);
        for (String name :
                List.of("maxSteps", "modelCalls", "totalTokens", "totalDurationMs", "maxDepth"))
            if (config.path("budgets").has(name)) {
                long value = config.path("budgets").path(name).asLong();
                if (value < 1) throw new PlatformException(400, "BUDGET_INVALID", "预算必须大于零");
                limits.put(name, value);
            }
        return Map.of(
                "limits",
                limits,
                "consumed",
                Map.of("steps", 0, "modelCalls", 0, "tokens", 0, "depth", 0),
                "deadline",
                clock.instant().plusMillis(limits.path("totalDurationMs").asLong()).toString());
    }

    private void freezeModelRefs(JsonNode snapshot, String trigger, Actor actor) {
        snapshots.freezeModelRefs(snapshot, trigger, actor);
    }

    private JsonNode prepareSnapshot(JsonNode original, Actor actor) {
        return snapshots.prepareSnapshot(original, actor);
    }

    private static void restrictTaskTools(JsonNode snapshot, Set<String> requested, boolean firstChat) {
        var config = (com.fasterxml.jackson.databind.node.ObjectNode) snapshot.path("config");
        var allowed = Json.mapper().createArrayNode();
        var matched = new HashSet<String>();
        for (var tool : config.path("tools")) {
            String code = tool.path("code").asText();
            for (var ref : config.path("skillRefs")) {
                if (!code.equals(ref.path("code").asText()) || ref.path("version").asInt() < 1) continue;
                String versioned = code + "@" + ref.path("version").asInt();
                if (requested.contains(versioned)) {
                    matched.add(versioned);
                    allowed.add(tool);
                    break;
                }
            }
        }
        if (!matched.containsAll(requested))
            throw new PlatformException(403, "SYS-AUTH-403", "任务工具不在已授权的发布范围内");
        if (!firstChat) config.set("tools", allowed);
    }

    private JsonNode prepareSnapshot(JsonNode original, Actor actor, Long controlledDraftId) {
        return snapshots.prepareSnapshot(original, actor, controlledDraftId);
    }

    private void validateCapabilitySnapshot(JsonNode snapshot) {
        snapshots.validateCapabilitySnapshot(snapshot);
    }

    public void drive(long rid, Actor actor) {
        if (!scheduler.owns(rid)) {
            scheduler.runNow(rid, () -> drive(rid, actor));
            return;
        }
        if (store.protectedRun(rid)) {
            driveOwned(rid);
            return;
        }
        var run = store.db().queryForMap("select * from engine.run where id=?", rid);
        try (var trace = TraceContextFilter.bind(TraceStore.json(run.get("version_refs")).path("traceId").asText(null))) {
            driveLegacy(rid, actor, run);
        }
    }

    private void driveLegacy(long rid, Actor actor, Map<String, Object> run) {
        if (!run.get("status").equals("RUNNING")) return;
        for (var pending : store.nodes(rid)) {
            if (!scheduler.mayAdvance(rid)) break;
            if (pending.get("status").equals("READY") && !flow.prepare(run, pending)) continue;
            if (!Set.of("READY", "RUNNING").contains(pending.get("status"))) continue;
            if (pending.get("status").equals("READY")
                    && run.get("trigger_type").equals("DEBUG")
                    && shouldPause(run, pending)
                    && !Boolean.TRUE.equals(pending.get("released"))) {
                pause(run, pending);
                continue;
            }
            Map<String, Object> node;
            try {
                node = store.claim(TraceStore.number(pending, "id"), owner);
            } catch (PlatformException failure) {
                if (failure.code().startsWith("BUDGET_")) {
                    stopForBudget(rid, failure.code());
                    return;
                }
                throw failure;
            }
            if (node == null) continue;
            JsonNode def = TraceStore.json(node.get("definition"));
            if (def.path("type").asText().equals("CONFIRM")
                    && !approvalGranted(rid, TraceStore.number(node, "id"))) {
                store.freeze(
                        TraceStore.number(node, "attemptId"),
                        Map.of(
                                "args",
                                Values.resolve(def.path("args"), flow.scope(run)),
                                "variables",
                                flow.scope(run),
                                "confirmRoles",
                                def.path("confirmRoles")));
                store.atomic(
                        () -> {
                            store.lockRun(rid);
                            int changed =
                                    store.db()
                                            .update(
                                                    "update engine.node_instance set"
                                                        + " status='WAITING_APPROVAL',lease_owner=null,lease_until=null"
                                                        + " where id=? and lease_owner=?",
                                                    node.get("id"),
                                                    node.get("lease_owner"));
                            if (changed > 0)
                                store.event(
                                        rid,
                                        "WAITING_APPROVAL",
                                        Map.of(
                                                "nodeInstanceId",
                                                node.get("id"),
                                                "confirmRoles",
                                                def.path("confirmRoles")));
                            return null;
                        });
                continue;
            }
            activeNodes.add(TraceStore.number(node, "id"));
            try {
                JsonNode output =
                        node.get("node_def_id") == null
                                ? agent.drive(
                                        run,
                                        node,
                                        TraceStore.json(run.get("snapshot")).path("config"),
                                        TraceStore.json(run.get("inputs")),
                                        actor,
                                        false)
                                : flow.execute(run, node, actor);
                store.commit(
                        rid,
                        TraceStore.number(node, "id"),
                        TraceStore.number(node, "attemptId"),
                        node.get("lease_owner").toString(),
                        output);
            } catch (Exception failure) {
                if (failure instanceof PlatformException platform
                        && platform.code().startsWith("BUDGET_")) {
                    stopForBudget(rid, platform.code());
                    return;
                }
                if (Objects.toString(failure.getMessage(), "").startsWith("BUDGET_")
                        || Objects.toString(failure.getMessage(), "").equals("NO_PROGRESS")) {
                    stopForBudget(rid, failure.getMessage());
                    return;
                }
                Map<String, Object> error =
                        failure instanceof RuntimeFault fault
                                ? fault.error()
                                : Map.of(
                                        "semantic",
                                        Set.of(
                                                                "RETRYABLE_FAILURE",
                                                                "NON_RETRYABLE_FAILURE",
                                                                "PARAM_ERROR",
                                                                "GUARD_DENIED",
                                                                "RUNTIME_ERROR")
                                                        .contains(
                                                                Objects.toString(
                                                                        failure.getMessage(), ""))
                                                ? failure.getMessage()
                                                : "RUNTIME_ERROR",
                                        "message",
                                        Objects.toString(
                                                failure.getMessage(),
                                                failure.getClass().getSimpleName()));
                if (error.get("semantic").equals("WAITING_APPROVAL")) {
                    // ToolCalls persisted the exact call/args/roles and WAITING_APPROVAL
                    // atomically.
                } else if (error.get("semantic").equals("RESULT_UNKNOWN")) {
                    markWaitingExternal(rid, node, error);
                } else if (def.path("errorPolicy")
                        .path("onFail")
                        .asText()
                        .equals("DEFAULT_VALUE")) {
                    store.db()
                            .update(
                                    "update engine.node_instance set error=?::jsonb where id=?",
                                    Json.write(error),
                                    node.get("id"));
                    store.commit(
                            rid,
                            TraceStore.number(node, "id"),
                            TraceStore.number(node, "attemptId"),
                            node.get("lease_owner").toString(),
                            def.path("errorPolicy").path("defaultValue"));
                } else {
                    store.fail(
                            rid,
                            TraceStore.number(node, "id"),
                            TraceStore.number(node, "attemptId"),
                            node.get("lease_owner").toString(),
                            error);
                    int attemptNo =
                            store.db()
                                    .queryForObject(
                                            "select attempt_no from engine.attempt where id=?",
                                            Integer.class,
                                            node.get("attemptId"));
                    // §30.3.4: one engine retry layer, contract-gated read-only failures only.
                    // Structural faults and uncertain writes never take this retry path.
                    // PLAT-05（契约 §11.1）：显式 retryable=false 的错误不得被自动重试；
                    // 缺省键（旧形态）仍按 semantic 既有判据走。
                    if (error.get("semantic").equals("RETRYABLE_FAILURE")
                            && !explicitNonRetryable(error)
                            && def.path("skillRef").path("execution").path("readonly").asBoolean()
                            && store.db()
                                            .queryForObject(
                                                    "select coalesce(max(readonly_retry_count),0)"
                                                            + " from engine.tool_call where"
                                                            + " node_instance_id=?",
                                                    Integer.class,
                                                    node.get("id"))
                                    < def.path("errorPolicy").path("retries").asInt()) {
                        store.atomic(
                                () -> {
                                    int changed =
                                            store.db()
                                                    .update(
                                                            "update engine.node_instance set"
                                                                + " status='READY',lease_owner=null,lease_until=null"
                                                                + " where id=? and status='FAILED'"
                                                                + " and lease_owner=?",
                                                            node.get("id"),
                                                            node.get("lease_owner"));
                                    if (changed > 0) {
                                        store.db()
                                                .update(
                                                        "update engine.tool_call set"
                                                            + " status='REGISTERED',claimed_by=null,claimed_lease=null,readonly_retry_count=readonly_retry_count+1"
                                                            + " where node_instance_id=? and"
                                                            + " status='FAILED' and"
                                                            + " error_semantic='RETRYABLE_FAILURE'",
                                                        node.get("id"));
                                        store.event(
                                                rid,
                                                "NODE_RETRY_SCHEDULED",
                                                Map.of(
                                                        "nodeInstanceId",
                                                        node.get("id"),
                                                        "attemptNo",
                                                        attemptNo + 1));
                                    }
                                    return null;
                                });
                    }
                }
            } finally {
                activeNodes.remove(TraceStore.number(node, "id"));
            }
        }
        aggregate(rid);
    }

    private boolean shouldPause(Map<String, Object> run, Map<String, Object> node) {
        if (run.get("mode").equals("STEP")) return true;
        if (run.get("mode").equals("RUN_TO_END")) return false;
        for (JsonNode breakpoint :
                TraceStore.json(run.get("snapshot")).path("debugControls").path("breakpoints"))
            if (breakpoint.asText().equals(Objects.toString(node.get("node_def_id"), "")))
                return true;
        return false;
    }

    private void stopForBudget(long rid, String reason) {
        store.atomic(
                () -> {
                    var run = store.lockRun(rid);
                    if (Set.of("SUCCEEDED", "FAILED", "CANCELLED").contains(run.get("status")))
                        return null;
                    store.db()
                            .update(
                                    "update engine.run set"
                                        + " status='FAILED',stop_reason=?,error=?::jsonb,ended_at=now()"
                                        + " where id=?",
                                    reason,
                                    Json.write(Map.of("semantic", reason, "message", "运行预算已耗尽")),
                                    rid);
                    store.db()
                            .update(
                                    "update engine.node_instance set"
                                        + " status='CANCELLED',ended_at=now() where run_id=? and"
                                        + " status not in"
                                        + " ('SUCCEEDED','FAILED','SKIPPED','ABANDONED','CANCELLED')",
                                    rid);
                    store.event(
                            rid, "RUN_FINISHED", Map.of("status", "FAILED", "stopReason", reason));
                    return null;
                });
    }

    private boolean approvalGranted(long run, long node) {
        return Boolean.TRUE.equals(
                store.db()
                        .queryForObject(
                                "select exists(select 1 from engine.run_event where run_id=? and"
                                    + " type='APPROVAL_DONE' and payload->>'nodeInstanceId'=? and"
                                    + " payload->>'approved'='true')",
                                Boolean.class,
                                run,
                                Long.toString(node)));
    }

    private void pause(Map<String, Object> run, Map<String, Object> pending) {
        long rid = TraceStore.number(run, "id");
        var node = store.claim(TraceStore.number(pending, "id"), owner);
        if (node == null) return;
        try {
            JsonNode definition = TraceStore.json(node.get("definition"));
            Object material = Map.of("variables", flow.scope(run), "definition", definition);
            if (Set.of("LLM", "AGENT").contains(definition.path("type").asText())) {
                JsonNode inputs =
                        node.get("node_def_id") == null
                                ? TraceStore.json(run.get("inputs"))
                                : Values.resolve(definition.path("args"), flow.scope(run));
                material =
                        agent.preview(TraceStore.json(run.get("snapshot")).path("config"), inputs);
            }
            store.freeze(TraceStore.number(node, "attemptId"), material);
            store.atomic(
                    () -> {
                        store.lockRun(rid);
                        int n =
                                store.db()
                                        .update(
                                                "update engine.node_instance set"
                                                    + " status='WAITING_STEP',lease_owner=null,lease_until=null"
                                                    + " where id=? and status='RUNNING' and"
                                                    + " lease_owner=?",
                                                node.get("id"),
                                                node.get("lease_owner"));
                        if (n > 0) {
                            int seq =
                                    store.event(
                                            rid,
                                            "WAITING_STEP",
                                            Map.of(
                                                    "nodeInstanceId",
                                                    node.get("id"),
                                                    "nodeDefId",
                                                    Objects.toString(node.get("node_def_id"), ""),
                                                    "promptRef",
                                                    "pg:attempt/" + node.get("attemptId")));
                            store.db()
                                    .update(
                                            "update engine.node_instance set pause_seq=? where"
                                                    + " id=?",
                                            seq,
                                            node.get("id"));
                        }
                        return null;
                    });
        } catch (Exception failure) {
            store.fail(
                    rid,
                    TraceStore.number(node, "id"),
                    TraceStore.number(node, "attemptId"),
                    node.get("lease_owner").toString(),
                    Map.of(
                            "semantic",
                            "PARAM_ERROR",
                            "message",
                            Objects.toString(failure.getMessage(), "预览失败")));
        }
    }

    public void aggregate(long rid) {
        if (store.protectedRun(rid)) throw RunAuthorityStore.denied();
        var finished = new java.util.concurrent.atomic.AtomicReference<String>();
        store.atomic(
                () -> {
                    var run =
                            store.db()
                                    .queryForMap(
                                            "select * from engine.run where id=? for update", rid);
                    if (Set.of("SUCCEEDED", "FAILED", "CANCELLED").contains(run.get("status")))
                        return null;
                    // A READY row can still be blocked on a waiting predecessor. Counting such rows
                    // as executable would hide WAITING_APPROVAL/STEP and spin synchronous
                    // evaluations.
                    boolean runnable = false;
                    for (var pending : store.nodes(rid)) {
                        if (pending.get("status").equals("RUNNING")) runnable = true;
                        if (pending.get("status").equals("READY") && flow.prepare(run, pending))
                            runnable = true;
                    }
                    var nodes = store.nodes(rid);
                    boolean terminal =
                            nodes.stream()
                                    .allMatch(
                                            n ->
                                                    GraphRules.TERMINAL.contains(
                                                            n.get("status").toString()));
                    String state;
                    if (terminal)
                        state =
                                nodes.stream()
                                                .anyMatch(
                                                        n ->
                                                                n.get("status").equals("FAILED")
                                                                        && !TraceStore.json(
                                                                                        n.get(
                                                                                                "definition"))
                                                                                .path("errorPolicy")
                                                                                .path("onFail")
                                                                                .asText()
                                                                                .equals(
                                                                                        "ERROR_EDGE"))
                                        ? "FAILED"
                                        : "SUCCEEDED";
                    else if (runnable) state = "RUNNING";
                    else
                        state =
                                nodes.stream().anyMatch(n -> n.get("status").equals("WAITING_STEP"))
                                        ? "WAITING_STEP"
                                        : nodes.stream()
                                                        .anyMatch(
                                                                n ->
                                                                        n.get("status")
                                                                                .equals(
                                                                                        "WAITING_EXTERNAL"))
                                                ? "WAITING_EXTERNAL"
                                                : "WAITING_APPROVAL";
                    Object output =
                            nodes.stream()
                                    .filter(
                                            n ->
                                                    n.get("node_type").equals("END")
                                                            && n.get("output") != null)
                                    .map(n -> n.get("output"))
                                    .findFirst()
                                    .orElse(nodes.getLast().get("output"));
                    store.db()
                            .update(
                                    "update engine.run set"
                                        + " status=?,output=?::jsonb,output_ref=?,ended_at=case"
                                        + " when ? then now() else null end,stop_reason=case when ?"
                                        + " then ? else stop_reason end where id=?",
                                    state,
                                    output == null ? null : output.toString(),
                                    output == null ? null : "pg:run/" + rid + "/output",
                                    terminal,
                                    terminal,
                                    state.equals("FAILED") ? "NODE_FAILED" : "FINAL_ANSWER",
                                    rid);
                    if (terminal) {
                        var receipt = new LinkedHashMap<String,Object>();
                        receipt.put("status",state);
                        if ("SUCCEEDED".equals(state) && "CHAT".equals(run.get("trigger_type"))
                                && TraceStore.json(run.get("snapshot")).has("chatSession")) {
                            String at = PreviousQuery.singleReadReceipt(store.db(), rid);
                            if (at != null) receipt.put("serverReadQueryAt",at);
                        }
                        store.event(rid, "RUN_FINISHED", receipt);
                        store.appendChatTurnResult(run, output, state);
                        finished.set(state);
                    }
                    return null;
                });
        // 读回核验必须在事务提交之后：它只读运行与调用事实，失败也不能回滚终态。
        if (finished.get() != null) verifyGoals(rid);
    }

    /**
     * 目标读回是终态后的补充事实，不参与运行终态判定；核验异常不回写 run、不改变调用结果。
     * 未装配核验服务时不产生处置记录，旧行为保持。
     */
    private void verifyGoals(long rid) {
        if (goalVerification == null) return;
        try {
            goalVerification.verifyIfTerminal(rid);
        } catch (RuntimeException ignored) {
            // 目标核验失败不能把已终态的运行改回失败；缺失的处置记录可在恢复窗口重算。
        }
    }

    public Map<String, Object> status(String id, Actor actor) {
        var published = store.protectedRun(id, actor) ? store.statusPublished(id, actor) : null;
        return composeStatus(id, actor, published);
    }

    record ReplayRead(JsonNode inputs, JsonNode tool) {}

    /** Only return the original user inputs and one currently authorised, exact read-only contract. */
    ReplayRead readOnlyReplay(String code,String session,String publicId,Actor actor) {
        var denied = new PlatformException(403,"READ_ONLY_REPLAY_UNAVAILABLE","当前无法确认这次查询的只读工具与授权");
        if (iamEnabled() || !publicId.matches("r_[a-f0-9]{32}")) throw denied;
        var rows = store.db().queryForList("""
                select r.id,t.inputs,s.snapshot,s.config_release_id,s.config_environment,
                       c.skill_code as code,c.skill_version_id as version,trim(c.skill_contract_sha256) as digest
                from engine.chat_session s join engine.chat_turn t on t.session_id=s.public_id
                join engine.run r on r.public_id=t.run_public_id and r.snapshot->'chatSession'->>'sessionId'=s.public_id
                    and r.snapshot->'chatSession'->>'turnNo'=t.turn_no::text
                    and (r.tenant_id,r.principal_id,r.app_code)=(s.tenant_id,s.principal_id,s.app_code)
                join engine.tool_call c on c.run_id=r.id
                where s.public_id=? and r.public_id=? and s.app_code=? and s.tenant_id=? and s.principal_id=?
                  and r.status='SUCCEEDED' and r.trigger_type='CHAT'
                  and not exists(select 1 from engine.run_authority a where a.run_id=r.id)
                """,session,publicId,code,actor.tenantId(),actor.principalId());
        if (rows.size()!=1) throw denied;
        var row=rows.getFirst();
        if (PreviousQuery.singleReadReceipt(store.db(),TraceStore.number(row,"id"))==null) throw denied;
        var inputs=TraceStore.json(row.get("inputs"));
        if (!inputs.path("message").isTextual() || inputs.path("message").asText().isBlank()) throw denied;
        ChatSessions.requireReadableEnvironment(row,actor);
        ChatHistory.checkScope(store,session,code,actor);
        var current=clients.publishedForRuntime(code,actor);
        RunSnapshotService.requireAppAccess(current.path("config"),actor);
        var pinned=TraceStore.json(row.get("snapshot"));
        if (!"CHAT".equals(pinned.path("type").asText())) throw denied;
        var config=prepareSnapshot(pinned,actor).path("config");
        var tool=Json.tree(Map.of("code",row.get("code"),"skillVersionId",row.get("version"),"contractDigest",row.get("digest")));
        if (FreshRead.restrictReplay(config,tool).size()!=1) throw denied;
        return new ReplayRead(inputs,tool);
    }

    /** 嵌入端只在本人普通运行详情读用量。受保护运行继续使用原有授权投影。 */
    public Map<String, Object> clientStatus(String id, Actor actor) {
        if (store.protectedRun(id, actor)) return status(id, actor);
        var run = store.run(id, actor);
        long rid = TraceStore.number(run, "id");
        var result = composeStatusBody(id, run, store.nodes(rid), store.events(rid, 0), false);
        if (result.containsKey("toolReceipts") && "SUCCEEDED".equals(run.get("status"))) {
            String session=TraceStore.json(run.get("snapshot")).at("/chatSession/sessionId").asText("");
            if (!session.isBlank()) {
                try {
                    readOnlyReplay(run.get("app_code").toString(),session,id,actor);
                    result.put("readOnlyReplay",Map.of("sessionId",session,"runId",id));
                } catch (RuntimeException unavailable) {
                    // Optional affordance: a missing receipt, grant or current dependency hides the action.
                }
            }
        }
        // 仅汇总已授权运行的回执。按实际调用匹配冻结窗口，避免模型配置变动改写历史。
        var usage = store.db().queryForMap("""
                select coalesce(sum(case when jsonb_typeof(response #> '{usage,promptTokens}')='number'
                                  then (response #>> '{usage,promptTokens}')::numeric end),0) as "inputTokens",
                       coalesce(sum(case when jsonb_typeof(response #> '{usage,completionTokens}')='number'
                                  then (response #>> '{usage,completionTokens}')::numeric end),0) as "outputTokens",
                       count(*) as "invocations",
                       case when count(distinct response #>> '{actualModel,modelEntryId}')=1
                            then min(response #>> '{actualModel,modelEntryId}') end as "modelId"
                  from engine.model_invocation where run_id=?
                """, rid);
        Object modelId = usage.remove("modelId");
        usage.put("contextWindow", null);
        for (var ref : TraceStore.json(run.get("snapshot")).at("/dependencyVersions/modelRefs")) {
            var window = ref.at("/entry/contextWindow");
            if (ref.path("modelEntryId").asText().equals(modelId) && window.asLong() > 0)
                usage.put("contextWindow", window.asLong());
        }
        result.put("usage", usage);
        if (run.get("started_at") instanceof java.sql.Timestamp start)
            result.put("createdAt", start.toInstant().toString());
        if (run.get("ended_at") instanceof java.sql.Timestamp end)
            result.put("updatedAt", end.toInstant().toString());
        return result;
    }

    public static final class ObservedStatus {
        private final Map<String,Object> value;
        private final TraceStore.ObservedView view;
        private ObservedStatus(Map<String,Object> value,TraceStore.ObservedView view){this.value=value;this.view=view;}
        public Map<String,Object> value(){return value;}
        public void requireCurrent(){view.requireCurrent();}
    }
    public ObservedStatus observeStatus(String id,Actor actor){
        var view=store.statusObserved(id,actor);
        var value=composeStatusBody(id,view.run(),view.nodes(),view.events(),true);
        view.requireCurrent();return new ObservedStatus(value,view);
    }
    private Map<String, Object> composeStatus(
            String id, Actor actor, TraceStore.PublishedView published) {
        var run=published==null?store.run(id,actor):published.run();
        long rid=TraceStore.number(run,"id");
        var value=composeStatusBody(id,run,published==null?store.nodes(rid):published.nodes(),published==null?store.events(rid,0):published.events(),published!=null);
        if(published!=null)published.requireCurrent();return value;
    }
    private Map<String,Object> composeStatusBody(String id,Map<String,Object> run,List<Map<String,Object>> nodes,List<Map<String,Object>> events,boolean protectedView){
        long rid=TraceStore.number(run,"id");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("runId", id);
        result.put("appCode", run.get("app_code"));
        if (run.get("controlled_draft_skill_version_id") != null
                || run.get("controlled_skill_test_version_id") != null) {
            result.put(
                    "controlledSkillVersionId",
                    run.get("controlled_skill_test_version_id") != null
                            ? run.get("controlled_skill_test_version_id")
                            : run.get("controlled_draft_skill_version_id"));
            result.put(
                    "controlledSkillStatus",
                    run.get("controlled_skill_test_status") != null
                            ? run.get("controlled_skill_test_status")
                            : "DRAFT");
            result.put(
                    "controlledDraftSkillVersionId", run.get("controlled_draft_skill_version_id"));
            var calls =
                    store.db()
                            .queryForList(
                                    "select id from engine.tool_call where run_id=? order by id"
                                            + " desc limit 1",
                                    rid);
            result.put("controlledCallId", calls.isEmpty() ? null : calls.getFirst().get("id"));
            result.put("callId", calls.isEmpty() ? null : calls.getFirst().get("id"));
        }
        result.put("status", run.get("status"));
        result.put("eventsWatermark", run.get("event_seq"));
        if (protectedView && run.get("previousQueryAt") instanceof String at) result.put("previousQueryAt",at);
        if (!protectedView) {
            var receipts=store.db().queryForList("""
                    select c.status,receipt.at as "observedAt",
                        case when c.is_mock or c.result->'isMock'='true'::jsonb or receipt.mock then true
                             when c.result->'isMock'='false'::jsonb or receipt.real then false end as "isMock"
                    from engine.tool_call c join engine.run r on r.id=c.run_id
                    left join lateral (
                        select case when count(*)=1 and bool_and(e.data->'meta'->>'status'=c.status
                               and coalesce(e.data->>'synthetic','false')='false' and coalesce(e.data->>'semantic','')<>'UNKNOWN')
                               then max(e.occurred_at) end as at,
                             bool_or(e.data->'meta'->'isMock'='true'::jsonb) as mock,
                             count(*)=1 and bool_and(e.data->'meta'->'isMock'='false'::jsonb
                               and coalesce(e.data->>'synthetic','false')='false' and coalesce(e.data->>'semantic','')<>'UNKNOWN') as real
                        from engine.session_event e where e.session_id=r.snapshot->'chatSession'->>'sessionId'
                          and e.type='tool/result' and e.data->>'callId'=c.id::text
                    ) receipt on true where c.run_id=? order by c.id desc limit 16
                    """,rid);
            if (!receipts.isEmpty()) result.put("toolReceipts",receipts);
            else if ("SUCCEEDED".equals(run.get("status"))) {
                var previousQueryAt = PreviousQuery.observedAt(store.db(), run);
                if (previousQueryAt != null) result.put("previousQueryAt", previousQueryAt);
            }
        }
        result.put("inputs", TraceStore.json(run.get("inputs")));
        var visibleOutput = TraceStore.json(run.get("output"));
        if (!protectedView && visibleOutput.isObject() && !FixedAccountCounts.MODE.equals(visibleOutput.path("confirmationAccountScope").asText())) {
            String scoped=FixedAccountCounts.forStored(store.db(),run);
            if (scoped!=null) {
                var publicCopy=(com.fasterxml.jackson.databind.node.ObjectNode)visibleOutput.deepCopy();
                visibleOutput=publicCopy.put("text",scoped).put("confirmationAccountScope",FixedAccountCounts.MODE);
            }
        }
        result.put("output", visibleOutput);
        // SEM-08：业务目标处置与运行终态、工具回执分开呈现；未产生处置时不改变旧响应形状。
        if (goalVerification != null) {
            var goals = goalVerification.list(rid);
            if (!goals.isEmpty()) result.put("goals", goals);
        }
        result.put("fileRefs", protectedView ? List.of() : artifactRefs(rid, id));
        var error = effectiveError(run, nodes, events);
        result.put("error", error);
        result.put("errorRaw", TraceStore.json(run.get("error")));
        // 发布快照只暴露冻结状态；工具入参/出参属于运行内证词，不能越过发布边界。
        if (!protectedView) result.put("diagnostics", diagnostics(rid, run, nodes, events, error));
        result.put("versionRefs", TraceStore.json(run.get("version_refs")));
        // UIF-A5：执行详情只读画布复用需要本次运行钉定的图定义——来自运行快照
        // （创建即冻结），与节点状态表同源，不存在"画布与记录不一致"的第二事实源。
        var snapshotJson = TraceStore.json(run.get("snapshot"));
        if (!protectedView) result.put("observation", observationView(TraceStore.json(run.get("version_refs")), snapshotJson.path("contextPack")));
        if (snapshotJson.has("definition"))
            result.put("graph", snapshotJson.path("definition"));
        // PLAT-20 T20.1：environment/dataset 标注随冻结快照铺到详情顶层；旧运行无标注时不落键。
        surfaceRuntimeAnnotation(result, snapshotJson);
        if ("EVALUATION".equals(run.get("trigger_type")))
            result.put("sourceEvidence", participantSource(run));
        // PLAT-14 T14.1：工具档案选择留痕（生效清单/所选档案/排除原因）同规则透出。
        surfaceToolSelection(result, snapshotJson);
        result.put("nodes", nodes.stream().map(this::nodeView).toList());
        result.put("events", events);
        result.put(
                "paused",
                nodes.stream()
                        .filter(n -> n.get("status").equals("WAITING_STEP"))
                        .findFirst()
                        .map(
                                n ->
                                        Map.of(
                                                "nodeInstanceId",
                                                n.get("id"),
                                                "nodeDefId",
                                                Objects.toString(n.get("node_def_id"), ""),
                                                "pauseSeq",
                                                n.get("pause_seq"),
                                                "allowedActions",
                                                List.of("NEXT_NODE", "RUN_TO_END", "CANCEL")))
                        .orElse(null));
        return result;
    }

    /** 只消费本仓已采纳的 invocation/tool PG 事实；不读取 text/structured 内的环境自报。 */
    private Map<String, Object> participantSource(Map<String, Object> run) {
        var runtime = TraceStore.json(run.get("snapshot")).path("runtime");
        var result = new LinkedHashMap<String, Object>();
        result.put("schemaVersion", 2); result.put("scope", "PLATFORM_PARTICIPANT_MODES");
        result.put("runId", run.get("public_id")); result.put("tenantId", run.get("tenant_id"));
        result.put("principalId", run.get("principal_id"));
        result.put("engineEnvironment", runtime.path("environment").asText("UNKNOWN"));
        result.put("externalTruth", "NOT_ASSESSED");
        var participants = new ArrayList<Map<String, Object>>();
        boolean protocol = runtime.path("sourceProtocol").asInt() == 2
                && (runtime.path("environment").asText().equals("REAL") && runtime.path("demoMode").isBoolean() && !runtime.path("demoMode").asBoolean()
                    || runtime.path("environment").asText().equals("DEMO") && runtime.path("demoMode").asBoolean());
        boolean demo = protocol && "DEMO".equals(runtime.path("environment").asText());
        boolean unknown = !protocol || !"SUCCEEDED".equals(run.get("status"));
        long rid = TraceStore.number(run, "id");
        for (var invocation : store.db().queryForList("select id,status,is_mock,final_request,response from engine.model_invocation where run_id=? order by id", rid)) {
            var source = TraceStore.json(invocation.get("response")).path("sourceEvidence");
            boolean valid = producerBound(source, run, "model")
                    && source.path("factId").isIntegralNumber() && source.path("factId").asLong() > 0
                    && source.path("invocationRef").asText().equals(TraceStore.json(invocation.get("final_request")).path("invocationRef").asText())
                    && !source.path("invocationRef").asText().isBlank()
                    && "MODEL_HTTP".equals(source.path("executionPath").asText());
            String mode = Boolean.TRUE.equals(invocation.get("is_mock")) ? "DEMO" : valid ? source.path("producerEnvironment").asText() : "UNKNOWN";
            if (!"DEMO".equals(mode) && (!"SUCCEEDED".equals(invocation.get("status")) || !"REAL".equals(mode))) mode = "UNKNOWN";
            demo |= "DEMO".equals(mode); unknown |= "UNKNOWN".equals(mode);
            participants.add(Map.of("kind", "MODEL", "invocationId", invocation.get("id"), "environment", mode,
                    "sourceSha256", Digest.sha256(Json.canonical(source))));
        }
        for (var call : store.db().queryForList("select id,status,attempt_id,skill_version_id,is_mock,result from engine.tool_call where run_id=? order by id", rid)) {
            var source = TraceStore.json(call.get("result")).path("sourceEvidence");
            boolean valid = producerBound(source, run, "skill")
                    && source.path("callId").isIntegralNumber() && source.path("callId").asLong() == ((Number) call.get("id")).longValue()
                    && source.path("attemptId").asLong() == ((Number) call.get("attempt_id")).longValue()
                    && source.path("skillVersionId").asLong() == ((Number) call.get("skill_version_id")).longValue()
                    && Set.of("HTTP", "MCP", "ALGORITHM", "PROCESS", "READ_ONLY_CACHE", "MOCK").contains(source.path("executionPath").asText());
            String mode = Boolean.TRUE.equals(call.get("is_mock")) ? "DEMO" : valid ? source.path("producerEnvironment").asText() : "UNKNOWN";
            if (!"DEMO".equals(mode) && (!"SUCCEEDED".equals(call.get("status")) || !"REAL".equals(mode)
                    || "MOCK".equals(source.path("executionPath").asText()))) mode = "UNKNOWN";
            demo |= "DEMO".equals(mode); unknown |= "UNKNOWN".equals(mode);
            participants.add(Map.of("kind", "SKILL", "callId", call.get("id"), "environment", mode,
                    "sourceSha256", Digest.sha256(Json.canonical(source))));
        }
        var nodes = store.db().queryForList("select n.id,n.node_type,n.status,"
                + "exists(select 1 from engine.model_invocation m where m.node_instance_id=n.id) as has_model,"
                + "exists(select 1 from engine.tool_call t where t.node_instance_id=n.id) as has_tool from engine.node_instance n where n.run_id=?", rid);
        boolean requiresProducer = false;
        if (nodes.isEmpty()) unknown = true;
        for (var node : nodes) {
            if (Set.of("SKIPPED", "ABANDONED").contains(Objects.toString(node.get("status"), ""))) continue;
            String type = Objects.toString(node.get("node_type"), "");
            if (Set.of("LLM", "AGENT").contains(type)) {
                requiresProducer = true; unknown |= !Boolean.TRUE.equals(node.get("has_model"));
            } else if (Set.of("SKILL", "RETRIEVE").contains(type)) {
                requiresProducer = true; unknown |= !Boolean.TRUE.equals(node.get("has_tool"));
            } else if (!Set.of("START", "END", "CODE", "CONDITION", "CONFIRM", "JOIN").contains(type)) unknown = true;
        }
        result.put("participants", participants);
        // 旧运行没有“本协议在创建时生效”的事实，不能事后用当前服务配置补成 REAL。
        result.put("environment", !protocol ? "UNKNOWN" : demo ? "DEMO" : unknown ? "UNKNOWN" : "REAL");
        result.put("executionScope", participants.isEmpty() && !requiresProducer ? "ENGINE_LOCAL_ONLY" : "PLATFORM_PRODUCERS");
        result.put("evidenceSha256", Digest.sha256(Json.canonical(result)));
        return result;
    }

    private static boolean producerBound(JsonNode source, Map<String, Object> run, String producer) {
        return source.path("schemaVersion").isIntegralNumber() && source.path("schemaVersion").asInt() == 1
                && producer.equals(source.path("producer").asText())
                && Objects.equals(run.get("tenant_id"), source.path("tenantId").asText())
                && Objects.equals(run.get("principal_id"), source.path("principalId").asText())
                && Objects.equals(run.get("public_id"), source.path("runId").asText())
                && Set.of("REAL", "DEMO").contains(source.path("producerEnvironment").asText());
    }

    private List<Map<String, Object>> artifactRefs(long run, String publicRunId) {
        Map<String, Map<String, Object>> files = new LinkedHashMap<>();
        for (var call :
                store.db()
                        .queryForList(
                                "select result from engine.tool_call where run_id=? and"
                                        + " status='SUCCEEDED' order by id",
                                run))
            for (JsonNode ref : TraceStore.json(call.get("result")).path("fileRefs")) {
                String id = ref.path("artifactId").asText(), url = ref.path("downloadUrl").asText();
                if (!id.matches("[A-Za-z0-9_-]{1,128}")
                        || !url.matches("/admin/artifacts/[A-Za-z0-9_-]{1,128}/download")) continue;
                Map<String, Object> safe = new LinkedHashMap<>();
                for (String field :
                        List.of(
                                "artifactId",
                                "downloadUrl",
                                "name",
                                "fileName",
                                "mimeType",
                                "contentType",
                                "size",
                                "sizeBytes",
                                "sha256",
                                "bytes",
                                "summary"))
                    if (ref.hasNonNull(field)) safe.put(field, ref.path(field));
                String external = ref.path("externalDownloadUrl").asText();
                if (external.equals("/v1/runs/" + publicRunId + "/artifacts/" + id + "/download"))
                    safe.put("externalDownloadUrl", external);
                files.putIfAbsent(id, safe);
            }
        return List.copyOf(files.values());
    }

    // 纯函数：无数据库/时钟依赖，便于直接验证“失败运行必须有根因”的契约。
    // PLAT-05：公开给跨包测试（infra 的运行链路验收）直接断言三处错误表面同构。
    public static JsonNode effectiveError(
            Map<String, Object> run, List<Map<String, Object>> nodes, List<Map<String, Object>> events) {
        var runError = TraceStore.json(run.get("error"));
        if (!runError.isEmpty()) return runError;
        for (var node : nodes) {
            var nodeError = TraceStore.json(node.get("error"));
            if (!nodeError.isEmpty()) return nodeError;
        }
        for (var event : events) {
            String type = String.valueOf(event.get("type"));
            if (!type.equals("MODEL_DISPATCH_FAILED") && !type.equals("NODE_FAILED")) continue;
            var payload = TraceStore.json(event.get("payload"));
            var nested = payload.path("error");
            if (nested.isObject() && !nested.isEmpty()) return nested;
            if (!payload.isEmpty()) return payload;
        }
        if ("FAILED".equals(run.get("status")))
            return Json.tree(
                    Map.of(
                            "semantic",
                            "RUN_FAILED_WITHOUT_ERROR",
                            "message",
                            "运行失败，但引擎没有记录可诊断的错误详情",
                            "reason",
                            "请管理员检查节点事件与工具调用记录"));
        return Json.tree(Map.of());
    }

    private Map<String, Object> diagnostics(
            long rid,
            Map<String, Object> run,
            List<Map<String, Object>> nodes,
            List<Map<String, Object>> events,
            JsonNode error) {
        var attempts = attempts(rid);
        var calls = toolCalls(rid);
        var result = new LinkedHashMap<String, Object>();
        result.put("error", normalizedError(run, nodes, calls, error));
        result.put("attempts", attempts);
        result.put("toolCalls", calls);
        result.put("timeline", events.stream().map(this::eventRow).toList());
        int failedCalls = (int) calls.stream().filter(c -> "FAILED".equals(c.get("status"))).count();
        int retries = calls.stream()
                .mapToInt(c -> ((Number) c.getOrDefault("retryCount", 0)).intValue())
                .sum();
        int failedAttempts =
                (int) attempts.stream().filter(a -> "FAILED".equals(a.get("status"))).count();
        result.put(
                "counts",
                Map.of(
                        "attempts", attempts.size(),
                        "failedAttempts", failedAttempts,
                        "toolCalls", calls.size(),
                        "failedToolCalls", failedCalls,
                        "toolRetries", retries,
                        "events", events.size()));
        return result;
    }

    public static Map<String, Object> normalizedError(
            Map<String, Object> run,
            List<Map<String, Object>> nodes,
            List<Map<String, Object>> calls,
            JsonNode error) {
        // 成功运行也带 diagnostics，不能把空错误渲染成 RUN_FAILED。
        if (error.isEmpty() && !"FAILED".equals(run.get("status"))) return null;
        String semantic = error.path("semantic").asText(error.path("code").asText(""));
        String stage = errorStage(semantic);
        String message =
                error.path("message").asText(
                        error.path("reason").asText(
                                error.path("userMessage").asText(
                                        "运行失败，但没有可读的错误说明")));
        var failedCall = calls.stream()
                .filter(c -> "FAILED".equals(c.get("status")))
                .findFirst();
        if (failedCall.isPresent()) {
            var callResult = TraceStore.json(failedCall.get().get("result"));
            String reason = callResult.path("error").path("reason").asText("");
            if (reason.isBlank()) reason = callResult.path("modelSummary").asText("");
            // 引擎常把工具失败收敛成 RETRYABLE_FAILURE；工具结果里的原因才是可读根因。
            if (!reason.isBlank() && (message.isBlank() || message.equals(semantic)))
                message = reason;
            if ("执行".equals(stage)) stage = "工具调用";
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("code", semantic.isBlank() ? "RUN_FAILED" : semantic);
        result.put("semantic", semantic);
        result.put("stage", stage);
        result.put("message", message);
        // PLAT-05（契约 §11.1）：错误对象自带显式 retryable 时按声明呈现，不得由 semantic
        // 推断覆盖；旧形态无该键仍走语义推断。
        result.put(
                "retryable",
                error.path("retryable").isBoolean()
                        ? error.path("retryable").asBoolean()
                        : errorRetryable(semantic));
        result.put("hint", errorHint(semantic, stage));
        // 统一错误对象的新字段原样透传（转成普通 Java 值，与 map 其余键同型）；
        // 旧形态没有这些键时保持既有渲染，不发明字段值。
        for (String field : List.of("userMessage", "traceId", "category", "detail"))
            if (error.hasNonNull(field))
                result.put(field, Json.mapper().convertValue(error.path(field), Object.class));
        if (error.hasNonNull("code")) result.put("errorCode", error.path("code").asText());
        Object nodeId = error.path("nodeInstanceId").isNumber()
                ? error.path("nodeInstanceId").asLong()
                : nodes.stream()
                        .filter(n -> "FAILED".equals(n.get("status")))
                        .map(n -> n.get("id"))
                        .findFirst()
                        .orElse(null);
        if (nodeId != null) result.put("nodeInstanceId", nodeId);
        Object callId = error.path("callId").isNumber() ? error.path("callId").asLong()
                : calls.stream()
                        .filter(c -> "FAILED".equals(c.get("status")))
                        .map(c -> c.get("id"))
                        .findFirst()
                        .orElse(null);
        if (callId != null) result.put("toolCallId", callId);
        result.put("at", run.get("ended_at") == null ? null : run.get("ended_at"));
        result.put("path", error.path("path").asText(""));
        result.put("raw", error);
        return result;
    }

    private List<Map<String, Object>> attempts(long rid) {
        return store.db()
                .queryForList(
                        "select a.id,a.node_instance_id,a.attempt_no,a.status,a.error,"
                                + "a.started_at,a.ended_at,a.routed_model,"
                                + "greatest(0,extract(epoch from (a.ended_at-a.started_at))*1000)::bigint as duration_ms"
                                + " from engine.attempt a join engine.node_instance n"
                                + " on n.id=a.node_instance_id where n.run_id=? order by a.id",
                        rid)
                .stream()
                .map(
                        row -> {
                            Map<String, Object> value = new LinkedHashMap<>();
                            value.put("id", row.get("id"));
                            value.put("nodeInstanceId", row.get("node_instance_id"));
                            value.put("attemptNo", row.get("attempt_no"));
                            value.put("status", row.get("status"));
                            value.put("error", TraceStore.json(row.get("error")));
                            value.put("routedModel", TraceStore.json(row.get("routed_model")));
                            value.put("startedAt", row.get("started_at"));
                            value.put("endedAt", row.get("ended_at"));
                            value.put("durationMs", row.get("duration_ms"));
                            return value;
                        })
                .toList();
    }

    private List<Map<String, Object>> toolCalls(long rid) {
        return store.db()
                .queryForList(
                        "select t.id,t.node_instance_id,t.attempt_id,t.call_seq,t.skill_code,"
                                + "t.status,t.args,t.result,t.error_semantic,t.duration_ms,t.is_mock,"
                                + "t.readonly_retry_count,t.recovery_error,t.created_at"
                                + " from engine.tool_call t where t.run_id=? order by t.id",
                        rid)
                .stream()
                .map(
                        row -> {
                            Map<String, Object> value = new LinkedHashMap<>();
                            value.put("id", row.get("id"));
                            value.put("nodeInstanceId", row.get("node_instance_id"));
                            value.put("attemptId", row.get("attempt_id"));
                            value.put("callSeq", row.get("call_seq"));
                            value.put("skillCode", row.get("skill_code"));
                            value.put("status", row.get("status"));
                            value.put("args", TraceStore.json(row.get("args")));
                            value.put("result", TraceStore.json(row.get("result")));
                            value.put("errorSemantic", row.get("error_semantic"));
                            value.put("durationMs", row.get("duration_ms"));
                            value.put("isMock", row.get("is_mock"));
                            value.put("retryCount", row.get("readonly_retry_count"));
                            value.put("recoveryError", row.get("recovery_error"));
                            value.put("createdAt", row.get("created_at"));
                            return value;
                        })
                .toList();
    }

    private Map<String, Object> eventRow(Map<String, Object> event) {
        String type = String.valueOf(event.get("type"));
        var row = new LinkedHashMap<String, Object>();
        row.put("seq", event.get("seq"));
        row.put("type", type);
        row.put("label", eventLabel(type));
        row.put("at", event.get("created_at"));
        row.put("severity", type.contains("FAILED") || type.equals("RUN_FINISHED")
                && "FAILED".equals(TraceStore.json(event.get("payload")).path("status").asText())
                ? "error" : type.contains("RETRY") ? "warning" : "info");
        row.put("payload", TraceStore.json(event.get("payload")));
        return row;
    }

    private static String eventLabel(String type) {
        return switch (type) {
            case "RUN_STARTED" -> "运行开始";
            case "NODE_STARTED" -> "节点开始";
            case "MODEL_RETURN_RECORDED" -> "模型返回";
            case "MODEL_DISPATCH_FAILED" -> "模型调用失败";
            case "LOGIC_RESULT_COMMITTED" -> "节点结果提交";
            case "NODE_FINISHED" -> "节点完成";
            case "NODE_FAILED" -> "节点失败";
            case "TOOL_CALL_REGISTERED" -> "工具调用登记";
            case "TOOL_CALL_STARTED" -> "工具执行开始";
            case "TOOL_CALL_FINISHED" -> "工具执行完成";
            case "TOOL_CALL_FAILED" -> "工具执行失败";
            case "RUN_FINISHED" -> "运行结束";
            default -> type.replace('_', ' ');
        };
    }

    private static String errorStage(String semantic) {
        if (semantic.startsWith("MODEL")) return "模型调用";
        if (semantic.startsWith("TOOL")) return "工具调用";
        if (semantic.startsWith("PARAM") || semantic.startsWith("INPUT")) return "输入校验";
        if (semantic.startsWith("APPROVAL")) return "人工确认";
        if (semantic.startsWith("AUTH")) return "鉴权";
        return "执行";
    }

    private static boolean errorRetryable(String semantic) {
        if (semantic.startsWith("PARAM")
                || semantic.startsWith("INPUT")
                || semantic.startsWith("AUTH")
                || semantic.startsWith("APPROVAL")) return false;
        // 供应商返回的 4xx 是请求/凭据本身不合法，自动重试只会重复失败。
        return !(semantic.contains("_400")
                || semantic.contains("_401")
                || semantic.contains("_403")
                || semantic.contains("_422"));
    }

    /**
     * PLAT-05（契约 §11.1）：错误对象显式携带 retryable=false 时，任何自动重试判据都必须
     * 尊重声明（{@code RESULT_UNKNOWN} 恒不可重试、远端声明的确定性失败不重试）。键缺省
     * （旧形态）返回 false，保持既有"按 semantic 推断"的行为不变。
     */
    static boolean explicitNonRetryable(Map<String, Object> error) {
        Object value = error.get("retryable");
        if (value instanceof Boolean retryable) return !retryable;
        return "false".equalsIgnoreCase(Objects.toString(value, ""));
    }

    private static String errorHint(String semantic, String stage) {
        if ("工具调用".equals(stage))
            return "查看工具调用的输入、输出与错误语义；确认外部服务可用后再重试。";
        if (semantic.startsWith("MODEL"))
            return "检查模型供应商地址、凭据、模型名称与工具能力；模型错误不应重试业务写操作。";
        if (semantic.startsWith("PARAM") || semantic.startsWith("INPUT"))
            return "修正输入后重新发起；参数错误重试不会成功。";
        if (semantic.startsWith("APPROVAL"))
            return "人工确认已超时或被拒绝；请重新发起并完成确认。";
        if (semantic.startsWith("AUTH"))
            return "检查登录身份、权限和凭据；鉴权失败不应自动重试。";
        return "查看节点事件与工具调用记录，按错误阶段定位；不要盲目重试写操作。";
    }

    private Map<String, Object> nodeView(Map<String, Object> n) {
        Map<String, Object> v = new LinkedHashMap<>();
        for (String k :
                List.of(
                        "id",
                        "node_def_id",
                        "node_type",
                        "status",
                        "pause_seq",
                        "error",
                        "output",
                        "started_at",
                        "ended_at")) v.put(k, n.get(k));
        v.put("error", TraceStore.json(n.get("error")));
        v.put("output", TraceStore.json(n.get("output")));
        v.put("nodeInstanceId", n.get("id"));
        v.put("nodeDefId", n.get("node_def_id"));
        if (n.get("started_at") instanceof java.sql.Timestamp start
                && n.get("ended_at") instanceof java.sql.Timestamp end)
            v.put("durationMs", Math.max(0, end.getTime() - start.getTime()));
        return v;
    }

    public Map<String, Object> resume(String id, JsonNode req, Actor actor) {
        var run = store.run(id, actor);
        long rid = TraceStore.number(run, "id");
        String action = req.path("action").asText();
        if (!Set.of("NEXT_NODE", "RUN_TO_END", "RUN_TO_BREAKPOINT").contains(action)
                || req.path("requestId").asText().isBlank())
            throw new PlatformException(400, "INVALID_RESUME", "请提供合法动作与requestId");
        return store.atomic(
                () -> {
                    store.db().queryForMap("select id from engine.run where id=? for update", rid);
                    if (!store.db()
                            .queryForList(
                                    "select id from engine.run_event where run_id=? and"
                                            + " type='RESUMED' and payload->>'requestId'=?",
                                    rid,
                                    req.path("requestId").asText())
                            .isEmpty()) return Map.of("deduped", true);
                    int n =
                            store.db()
                                    .update(
                                            "update engine.node_instance set"
                                                    + " status='READY',released=true where id=? and"
                                                    + " run_id=? and status='WAITING_STEP' and"
                                                    + " pause_seq=?",
                                            req.path("nodeInstanceId").asLong(),
                                            rid,
                                            req.path("pauseSeq").asInt());
                    if (n == 0) return Map.of("stale", true);
                    store.event(
                            rid,
                            "RESUMED",
                            Map.of(
                                    "requestId",
                                    req.path("requestId").asText(),
                                    "nodeInstanceId",
                                    req.path("nodeInstanceId").asLong(),
                                    "pauseSeq",
                                    req.path("pauseSeq").asInt(),
                                    "action",
                                    action));
                    store.db()
                            .update(
                                    "update engine.run set"
                                        + " status='RUNNING',dispatch_next_at=now(),mode=case when"
                                        + " ?='NEXT_NODE' then 'STEP' else ? end where id=?",
                                    action,
                                    action.equals("RUN_TO_END") ? "RUN_TO_END" : "FULL",
                                    rid);
                    return Map.of("status", "RUNNING");
                });
    }

    public Map<String, Object> cancel(String id, Actor actor) {
        var run = store.run(id, actor);
        long rid = TraceStore.number(run, "id");
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var targets = store.atomic(() -> {
            int n = store.db().update("update engine.run set status='CANCELLED',stop_reason='USER_CANCEL',ended_at=now()"
                    + " where id=? and status not in ('SUCCEEDED','FAILED','CANCELLED')", rid);
            var result = new ArrayList<Map<String, Object>>();
            if (n > 0) {
                // run 行锁已排除并发 claim/submitted；在改 node 状态前冻结当前代、同 owner 的活跃调用。
                var active = store.db().queryForList("select t.id,t.attempt_id,t.skill_version_id,t.skill_code,t.skill_contract_sha256"
                        + " from engine.tool_call t join engine.node_instance node on node.id=t.node_instance_id and node.run_id=t.run_id"
                        + " join engine.attempt a on a.id=t.attempt_id and a.node_instance_id=node.id"
                        + " where t.run_id=? and t.status in ('EXECUTING','SUBMITTED') and t.is_mock=false"
                        + " and node.status in ('RUNNING','WAITING_EXTERNAL') and a.status='RUNNING'"
                        + " and t.claimed_by=node.lease_owner and node.lease_until>now() and t.claimed_lease>now()"
                        + " and a.attempt_no=(select max(latest.attempt_no) from engine.attempt latest where latest.node_instance_id=node.id) order by t.id", rid);
                for (var call : active) {
                    for (JsonNode tool : TraceStore.json(run.get("snapshot")).path("config").path("tools")) {
                        JsonNode contract = tool.path("contract");
                        if (tool.path("skillVersionId").asLong() == TraceStore.number(call, "skill_version_id")
                                && tool.path("code").asText().equals(call.get("skill_code"))
                                && "PROCESS".equals(contract.path("type").asText())
                                && contract.path("execution").path("cancellable").asBoolean(false)
                                && tool.path("contractDigest").asText().equals(call.get("skill_contract_sha256"))
                                && Digest.sha256(Json.canonical(contract)).equals(tool.path("contractDigest").asText())) {
                            result.add(Map.of("callId", call.get("id"), "attemptId", call.get("attempt_id"), "skillVersionId", call.get("skill_version_id")));
                            break;
                        }
                    }
                }
                store.db().update("update engine.node_instance set status='CANCELLED',ended_at=now() where run_id=?"
                        + " and status not in ('SUCCEEDED','FAILED','SKIPPED','ABANDONED','CANCELLED')", rid);
                store.db().update("update engine.tool_call set status='ABANDONED' where run_id=? and status in ('REGISTERED','EXECUTING')", rid);
                int inFlight = store.db().queryForObject("select count(*) from engine.tool_call where run_id=? and status='SUBMITTED'", Integer.class, rid);
                if (inFlight > 0) store.event(rid, "CANCEL_IN_FLIGHT", Map.of("submittedCalls", inFlight, "externalEffectReverted", false));
                store.event(rid, "RUN_FINISHED", Map.of("status", "CANCELLED"));
                cancelled.set(true);
            }
            return List.copyOf(result);
        });
        if (cancelled.get()) verifyGoals(rid);
        var receipts = new ArrayList<Map<String, Object>>();
        long deadline = System.nanoTime() + 5_000_000_000L;
        for (var target : targets) {
            var receipt = new LinkedHashMap<String, Object>(target);
            receipt.put("receiptReceived", false);
            receipt.put("remoteTerminationConfirmed", false);
            // REQUIRED 可能加入调用者事务；此时不把 lambda 返回冒充提交，不持外层锁发送 HTTP。
            if (TransactionSynchronizationManager.isActualTransactionActive()) receipt.put("reason", "OUTER_TRANSACTION_PENDING");
            else if (System.nanoTime() >= deadline) receipt.put("reason", "DEADLINE_EXCEEDED");
            else {
                try {
                    var response = clients.cancelSkillCall(((Number) target.get("callId")).longValue(),
                            Map.of("runId", id, "attemptId", target.get("attemptId"), "skillVersionId", target.get("skillVersionId")), actor, deadline);
                    receipt.put("receiptReceived", true);
                    receipt.put("localCallMatched", response.path("localCallMatched").asBoolean());
                    receipt.put("cancelRequested", response.path("cancelRequested").asBoolean());
                    receipt.put("reason", response.path("reason").asText());
                } catch (RuntimeException unconfirmed) { receipt.put("reason", "REQUEST_FAILED"); }
            }
            // 收据只是通知结果，不改 run/node/tool 状态；HTTP 失败也不撤销已经提交的取消。
            store.atomic(() -> { store.event(rid, "PROCESS_CANCEL_RECEIPT", receipt); return null; });
            receipts.add(receipt);
        }
        var response = new LinkedHashMap<String, Object>(status(id, actor));
        if (!receipts.isEmpty()) response.put("processCancellation", receipts);
        return response;
    }

    public List<Map<String, Object>> list(Actor actor) {
        return store.db()
                .queryForList(
                        "select public_id as \"runId\",app_code as \"appCode\",trigger_type as"
                            + " \"triggerType\",status,started_at as \"startedAt\",ended_at as"
                            + " \"endedAt\",stop_reason as \"stopReason\" from engine.run where"
                            + " tenant_id=? and principal_id=? and trigger_type in ('CHAT','TASK')"
                            + " order by id desc limit 200",
                        actor.tenantId(),
                        actor.principalId());
    }

    /** 运行监控：服务端检索 + 分页，避免管理台只能看到最近 200 条后在前端盲目过滤。 */
    public Map<String, Object> page(Actor actor, Map<String, String> filters) {
        if (!Collections.disjoint(filters.keySet(), Set.of("tenant", "tenantId", "principal", "principalId")))
            throw new PlatformException(400, "INVALID_INPUT", "运行查询范围仅来自当前身份");
        int page = Math.max(1, parsePositive(filters.get("page"), 1));
        int size = Math.min(100, Math.max(1, parsePositive(filters.get("size"), 20)));
        var where = new StringBuilder(
                " from engine.run r where r.tenant_id=? and r.principal_id=?"
                        + " and r.trigger_type in ('CHAT','TASK')");
        var args = new ArrayList<Object>();
        args.add(actor.tenantId());
        args.add(actor.principalId());
        String q = filters.getOrDefault("q", "").trim();
        if (q.length() > 128) throw new PlatformException(400, "INVALID_INPUT", "检索条件过长");
        if (!q.isEmpty()) {
            where.append(" and (position(lower(?) in lower(r.public_id))>0"
                    + " or position(lower(?) in lower(r.app_code))>0)");
            args.add(q);
            args.add(q);
        }
        String status = filters.getOrDefault("status", "").trim();
        if (!status.isEmpty()) {
            if (!Set.of("QUEUED", "RUNNING", "WAITING_APPROVAL", "WAITING_EXTERNAL",
                    "SUCCEEDED", "FAILED", "CANCELLED").contains(status))
                throw new PlatformException(400, "INVALID_INPUT", "运行状态无效");
            where.append(" and r.status=?");
            args.add(status);
        }
        String appCode = filters.getOrDefault("appCode", "").trim();
        if (!appCode.isEmpty()) {
            if (appCode.length() > 128) throw new PlatformException(400, "INVALID_INPUT", "应用编码过长");
            where.append(" and r.app_code=?");
            args.add(appCode);
        }
        appendObservationFilters(where, args, filters);
        String from = filters.getOrDefault("from", "").trim();
        String to = filters.getOrDefault("to", "").trim();
        if (!from.isEmpty()) {
            if (!from.matches("\\d{4}-\\d{2}-\\d{2}([T ].*)?"))
                throw new PlatformException(400, "INVALID_INPUT", "开始时间格式无效");
            where.append(" and r.started_at >= ?::timestamptz");
            args.add(from);
        }
        if (!to.isEmpty()) {
            if (!to.matches("\\d{4}-\\d{2}-\\d{2}([T ].*)?"))
                throw new PlatformException(400, "INVALID_INPUT", "结束时间格式无效");
            where.append(" and r.started_at < (?::date + interval '1 day')");
            args.add(to);
        }
        Long total = store.db().queryForObject("select count(*)" + where, Long.class, args.toArray());
        var pageArgs = new ArrayList<Object>(args);
        pageArgs.add(size);
        pageArgs.add((page - 1) * size);
        List<Map<String, Object>> items = store.db().queryForList(
                "select r.public_id as \"runId\",r.app_code as \"appCode\",r.trigger_type as"
                    + " \"triggerType\",r.status,r.started_at as \"startedAt\",r.ended_at as"
                    + " \"endedAt\",r.stop_reason as \"stopReason\",r.version_refs as \"_observationRefs\","
                    + "r.snapshot->'contextPack' as \"_observationContext\""
                    + where
                    + " order by r.id desc limit ? offset ?",
                pageArgs.toArray());
        for (var item : items) {
            item.put("statusLabel", runStatusLabel(String.valueOf(item.get("status"))));
            item.put("observation", observationView(TraceStore.json(item.remove("_observationRefs")), TraceStore.json(item.remove("_observationContext"))));
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("items", items);
        result.put("total", total == null ? 0 : total);
        result.put("page", page);
        result.put("size", size);
        return result;
    }

    /** 六维查询只消费本次运行持久事实；包/路线/工具必须在同一个冻结来源元素内对应。 */
    private static void appendObservationFilters(StringBuilder where, List<Object> args, Map<String, String> filters) {
        var selected = new LinkedHashMap<String, String>();
        for (String key : List.of("packageId", "routeProfileId", "toolId", "releaseId", "traceId")) {
            String value = filters.getOrDefault(key, "").trim();
            if (value.length() > 128) throw new PlatformException(400, "INVALID_INPUT", "运行观测条件过长");
            selected.put(key, value);
        }
        if (!selected.get("releaseId").isEmpty()) {
            where.append(" and r.snapshot#>>'{contextPack,releaseId}'=?"); args.add(selected.get("releaseId"));
        }
        if (!selected.get("traceId").isEmpty()) {
            where.append(" and r.version_refs->>'traceId'=?"); args.add(selected.get("traceId"));
        }
        if (selected.get("packageId").isEmpty() && selected.get("routeProfileId").isEmpty() && selected.get("toolId").isEmpty()) return;
        where.append(" and exists(select 1 from jsonb_array_elements(case when jsonb_typeof(r.version_refs->'capabilityPackages')='array'"
                + " then r.version_refs->'capabilityPackages' else '[]'::jsonb end) as pkg(value) where true");
        for (String key : List.of("packageId", "routeProfileId")) if (!selected.get(key).isEmpty()) {
            where.append(" and pkg.value->>'" + key + "'=?"); args.add(selected.get(key));
        }
        if (!selected.get("toolId").isEmpty()) {
            // toolId 不能从技能编码猜测，也不能仅因声明里出现而声称已发生调用；必须有同精确技能的实际 PG 调用。
            where.append(" and exists(select 1 from jsonb_array_elements(case when jsonb_typeof(pkg.value->'bindings')='array'"
                    + " then pkg.value->'bindings' else '[]'::jsonb end) as binding(value) join engine.tool_call observed_call"
                    + " on observed_call.run_id=r.id and observed_call.skill_code=binding.value->>'skillCode'"
                    + " and observed_call.skill_version_id::text=binding.value->>'skillVersionId'"
                    + " where binding.value->>'toolId'=? and binding.value->>'routeProfileId'=pkg.value->>'routeProfileId')");
            args.add(selected.get("toolId"));
        }
        where.append(")");
    }

    /** null 表示历史未记录；冻结来源包含选择结果，不把全部绑定误称为实际调用清单。 */
    private static Map<String, Object> observationView(JsonNode refs, JsonNode contextPack) {
        var result = new LinkedHashMap<String, Object>();
        result.put("traceId", refs.path("traceId").isTextual() ? refs.path("traceId").asText() : null);
        result.put("releaseId", contextPack.path("releaseId").isTextual() ? contextPack.path("releaseId").asText() : null);
        result.put("spaceId", contextPack.path("space").isTextual() ? contextPack.path("space").asText() : null);
        result.put("capabilityPackages", refs.path("capabilityPackages").isArray() ? refs.path("capabilityPackages").deepCopy() : null);
        return result;
    }

    private static int parsePositive(String value, int fallback) {
        if (value == null || value.isBlank()) return fallback;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException failure) {
            throw new PlatformException(400, "INVALID_INPUT", "分页参数无效");
        }
    }

    private static String runStatusLabel(String status) {
        return switch (status) {
            case "QUEUED" -> "排队中";
            case "RUNNING" -> "运行中";
            case "WAITING_APPROVAL" -> "等待确认";
            case "WAITING_EXTERNAL" -> "等待外部";
            case "SUCCEEDED" -> "成功";
            case "FAILED" -> "失败";
            case "CANCELLED" -> "已取消";
            default -> status;
        };
    }

    public void recover() {
        scheduler.poll();
    }

    private void driveRecovered(long id) {
        recovery.recovered(id, recoveryHandler);
    }

    private void driveOwned(long id) {
        if (runAuthority == null) throw RunAuthorityStore.denied();
        var dispatch = scheduler.ownedDispatch(id);
        var proof = runAuthority.currentRetained(id);
        String type = store.ownedApplicationType(dispatch, proof);
        // 先完成现有 owner/current/material 校验；关联值不是授权，不替代后续每次执行的 proof。
        String frozenTrace = store.db().queryForObject("select version_refs->>'traceId' from engine.run where id=?", String.class, id);
        proof.requireVerified();
        try (var trace = TraceContextFilter.bind(frozenTrace)) {
            if (type.equals("FLOW")) driveOwnedFlow(id);
            else {
                if (initialMaterials == null) throw RunAuthorityStore.denied();
                driveOwnedInitial(id);
            }
        }
    }

    private void driveOwnedInitial(long id) {
        var dispatch = scheduler.ownedDispatch(id);
        try {
            if (!store.hasInitialPreparation(dispatch, runAuthority.currentRetained(id))) {
                String lifecycle = store.ownedInitialTrigger(dispatch, runAuthority.currentRetained(id));
                if (lifecycle.equals("CHAT") || lifecycle.equals("EVALUATION")) initialMaterials.prepareFirstChat(id);
                else initialMaterials.prepareInitial(id);
            }
            var proof = runAuthority.currentRetained(id);
            var manifest = initialMaterials.preparedInitial(id, proof);
            byte[] bytes = initialMaterials.initialRequestUtf8(id, manifest, proof);
            var claim = store.dispatchInitial(dispatch, owner, manifest, bytes, proof);
            if (Boolean.TRUE.equals(claim.get("unacknowledged"))) {
                store.commitInitial(dispatch, claim, runAuthority.currentRetained(id));
                return;
            }
            try {
                new ModelExchange(store, clients).exchangeInitial(dispatch, claim, manifest, bytes,
                        initialMaterials, runAuthority, text -> initialChunks.publish(id, text));
            } catch (RuntimeClients.ConfirmedModelUnavailable confirmed) {
                store.failInitial(dispatch, claim, runAuthority.currentRetained(id), confirmed);
                return;
            }
            store.commitInitial(dispatch, claim, runAuthority.currentRetained(id));
        } catch (RuntimeException failure) {
            // Durable marker without response remains unknown, including lost commit acknowledgement.
            scheduler.deferOwned(id, java.time.Duration.ofSeconds(3));
            throw failure;
        }
    }

    private record PlannedSkillResult(JsonNode receipt, Map<String, Object> call, JsonNode approvalOffer) {}

    private PlannedSkillResult executePlannedSkill(RunDispatch dispatch, long node, long attempt, String leaseOwner,
            Map<String, Object> runRow) {
        long run = dispatch.runId();
        var call = store.registerPlanSkill(dispatch, node, attempt, leaseOwner, runAuthority.currentRetained(run));
        long callId = TraceStore.number(call, "callId");
        String code = call.get("skillCode").toString();
        try {
            if ("REGISTERED".equals(call.get("status"))) {
                var proof = runAuthority.currentRetained(run);
                RuntimeReleaseSkills.requireTool(clients, proof, runRow.get("app_code").toString(),
                        TraceStore.json(runRow.get("snapshot")), code, TraceStore.number(call, "skillVersionId"));
                try {
                    var response = clients.planSkill(proof, code, callId, call);
                    if ("WAITING_APPROVAL".equals(response.path("status").asText())) {
                        if (!cn.agentplatform.common.authority.DocumentToolkitInvocation.DOCX_WRITE.equals(code))
                            throw new RuntimeFault("PLAN_SKILL_APPROVAL_UNSUPPORTED", "plan", "此计划技能无法办理独立写入确认");
                        return new PlannedSkillResult(null, call, response.path("confirmation"));
                    }
                } catch (PlatformException failure) {
                    // An interrupted response can follow a committed external action.
                    // Only read its registered fact. Never replay the external request here.
                    if (failure.status() < 500) throw failure;
                }
            }
            var receipt = clients.planSkill(runAuthority.currentRetained(run), code, callId, null);
            requirePlanSkillFact(call, callId, node, receipt);
            if (cn.agentplatform.common.authority.DocumentToolkitInvocation.DOCX_WRITE.equals(code)
                    && "UNKNOWN".equals(receipt.path("status").asText())) {
                clients.reconcileDocumentSkill(runAuthority.currentRetained(run), callId);
                receipt = clients.planSkill(runAuthority.currentRetained(run), code, callId, null);
                requirePlanSkillFact(call, callId, node, receipt);
                if ("UNKNOWN".equals(receipt.path("status").asText()))
                    throw new RuntimeFault("WRITE_OUTCOME_UNKNOWN", "plan", "原文档写入结果仍待核对");
            }
            if (!"SUCCEEDED".equals(receipt.path("status").asText()))
                throw new RuntimeFault("SKILL_EXECUTION_FAILED", "plan", "技能事实未报告成功");
            return new PlannedSkillResult(receipt, call, null);
        } catch (PlatformException error) {
            throw new RuntimeFault(error.status()==403 ? "AUTHORITY_DENIED" : "SKILL_FACT_UNAVAILABLE",
                    "plan", "技能执行或回读失败：" + error.code());
        }
    }

    private static void requirePlanSkillFact(Map<String, Object> call, long callId, long node, JsonNode receipt) {
        if (!receipt.isObject()) throw new RuntimeFault("SKILL_FACT_MISMATCH", "plan", "执行事实不是有效对象");
        var canonical = (com.fasterxml.jackson.databind.node.ObjectNode) receipt.deepCopy();
        var sha = canonical.remove("factSha256");
        if (sha == null || !Digest.sha256(Json.canonical(canonical)).equals(sha.textValue())
                || callId != receipt.path("callId").asLong() || node != receipt.path("nodeInstanceId").asLong()
                || TraceStore.number(call, "attemptId") != receipt.path("attemptId").asLong()
                || TraceStore.number(call, "skillVersionId") != receipt.path("skillVersionId").asLong()
                || !call.get("runId").equals(receipt.path("runId").textValue())
                || !call.get("skillContractSha256").equals(receipt.path("skillContractSha256").textValue())
                || !call.get("argsDigest").equals(receipt.path("argsDigest").textValue())
                || receipt.path("isMock").asBoolean(true) || !"FORMAL".equals(receipt.path("callKind").asText()))
            throw new RuntimeFault("SKILL_FACT_MISMATCH", "plan", "执行事实与计划登记不符");
    }

    private void driveOwnedFlow(long id) {
        var dispatch = scheduler.ownedDispatch(id);
        try {
            if (runAuthority == null) throw RunAuthorityStore.denied();
            var start = runAuthority.currentRetained(id);
            var nodes = store.startOwnedFlow(dispatch, start);
            for (long pending : nodes) {
                if (!scheduler.mayAdvance(id)) return;
                var proof = runAuthority.currentRetained(id);
                var work = store.prepareAndClaimFlow(pending, owner, dispatch, proof);
                if (work == null) continue;
                if (work.budgetExhausted() != null) {
                    store.stopFlowForBudget(dispatch, proof, work.budgetExhausted());
                    return;
                }
                var node = work.node();
                long attempt = TraceStore.number(node, "attemptId");
                String leaseOwner = node.get("lease_owner").toString();
                JsonNode output = null;
                PlannedSkillResult planned = null;
                Map<String, Object> error = null;
                activeNodes.add(pending);
                try {
                    if (!scheduler.mayAdvance(id)) return;
                    // Only execution faults enter business error policy. All transaction commits,
                    // proof/dispatch checks and infrastructure failures remain outside this catch.
                    try {
                        if ("SKILL".equals(node.get("node_type"))) {
                            planned = executePlannedSkill(dispatch, pending, attempt, leaseOwner, work.run());
                            output = planned.receipt();
                        } else {
                            output = flow.executeFlow(work, dispatch, proof);
                        }
                    } catch (RuntimeFault fault) {
                        error = fault.error();
                    } catch (IllegalArgumentException failure) {
                        error =
                                Map.of(
                                        "semantic",
                                        "RUNTIME_ERROR",
                                        "message",
                                        Objects.toString(failure.getMessage(), "执行失败"));
                    }
                    // Skill callbacks obtain newer current decisions for this same run.
                    // Commit with the last durable observation after the network boundary.
                    if ("SKILL".equals(node.get("node_type"))) proof = runAuthority.currentRetained(id);
                    proof.requireVerified();
                    if (planned != null && planned.approvalOffer() != null) {
                        store.waitForDocumentWrite(dispatch, pending, attempt, leaseOwner,
                                planned.call(), planned.approvalOffer(), proof);
                        continue;
                    }
                    if (error == null)
                        store.commitFlow(pending, attempt, leaseOwner, output, dispatch, proof);
                    else {
                        var policy = TraceStore.json(node.get("definition")).path("errorPolicy");
                        if (policy.path("onFail").asText().equals("DEFAULT_VALUE"))
                            store.commitDefaultFlow(
                                    pending,
                                    attempt,
                                    leaseOwner,
                                    policy.path("defaultValue"),
                                    error,
                                    dispatch,
                                    proof);
                        else store.failFlow(pending, attempt, leaseOwner, error, dispatch, proof);
                    }
                } finally {
                    activeNodes.remove(pending);
                }
            }
            // Aggregate is a new action, with its own current obtained outside the owned RR.
            store.aggregateFlow(dispatch, runAuthority.currentRetained(id));
        } catch (RuntimeException failure) {
            scheduler.deferOwned(id, java.time.Duration.ofSeconds(3));
            throw failure;
        }
    }

    /**
     * PLAT-04：把一次 RESULT_UNKNOWN 故障落成可观测的等待态。
     *
     * <p>除了节点与执行代次，还把最近确认过的外部任务快照写进 run.error，使界面在
     * "结果未知"之外能看到远端任务 id、状态与最后轮询时刻；没有快照时保持旧结构。
     *
     * <p>恢复窗口：run.error 只在等待期间承载该快照，采纳终态（ExecutionRecovery.adopt）
     * 或回调唤醒（resumeExternalFacts）在同一 CAS 里清空。公开为恢复通道与验收测试的稳定
     * 入口，语义与故障分支完全一致。
     */
    public void markWaitingExternal(long rid, Map<String, Object> node, Map<String, Object> error) {
        store.atomic(
                () -> {
                    store.lockRun(rid);
                    // PLAT-04：等待外部任务时不再只写裸的 RESULT_UNKNOWN。
                    // 快照来自 /fact 与对账回执，缺失时保持旧结构，绝不因此改变等待或终结判定。
                    Map<String, Object> waiting = externalWaitingError(node, error);
                    int changed =
                            store.db()
                                    .update(
                                            "update engine.node_instance set"
                                                + " status='WAITING_EXTERNAL',error=?::jsonb"
                                                + " where id=? and status='RUNNING' and"
                                                + " lease_owner=? and"
                                                + " lease_until>clock_timestamp()",
                                            Json.write(waiting),
                                            node.get("id"),
                                            node.get("lease_owner"));
                    if (changed > 0) {
                        store.db()
                                .update(
                                        "update engine.attempt set"
                                            + " status='UNKNOWN',error=?::jsonb where"
                                            + " id=?",
                                        Json.write(waiting),
                                        node.get("attemptId"));
                        // 故障发生时 run 仍是 RUNNING，WAITING_EXTERNAL 由调度器随后推导，
                        // 因此这里两种状态都允许承载快照；终态运行绝不回写。
                        store.db()
                                .update(
                                        "update engine.run set error=?::jsonb where"
                                            + " id=? and status in"
                                            + " ('RUNNING','WAITING_EXTERNAL')",
                                        Json.write(waiting),
                                        rid);
                        store.event(
                                rid,
                                "WAITING_EXTERNAL",
                                Map.of(
                                        "nodeInstanceId",
                                        node.get("id"),
                                        "error",
                                        waiting));
                    }
                    return null;
                });
    }

    /**
     * PLAT-04：把最近的外部任务快照并入 RESULT_UNKNOWN 错误结构。
     *
     * <p>恢复窗口：快照由技能事实投递与对账回执写入，本方法只读最近一条；读到之前仍返回
     * 旧结构，等待窗口的判定与超时完全不受影响。
     */
    private Map<String, Object> externalWaitingError(
            Map<String, Object> node, Map<String, Object> error) {
        var rows =
                store.db()
                        .queryForList(
                                "select external_job from engine.tool_call where"
                                    + " node_instance_id=? and external_job is not null"
                                    + " order by id desc limit 1",
                                node.get("id"));
        if (rows.isEmpty()) return error;
        Object job = rows.getFirst().get("external_job");
        if (job == null) return error;
        var enriched = new java.util.LinkedHashMap<String, Object>(error);
        enriched.put("externalJob", Json.read(job.toString(), Map.class));
        enriched.put("message", "外部任务未终结，等待远端终态");
        return enriched;
    }

    public void resumeExternalFacts() {
        recovery.resumeExternalFacts();
    }

    public void renewLeases() {
        recovery.renewLeases(owner, activeNodes);
    }

    @Scheduled(fixedDelay = 60000)
    public void expireDebugRuns() {
        for (var candidate :
                store.db()
                        .queryForList(
                                "select distinct r.id from engine.run r join engine.node_instance n"
                                    + " on n.run_id=r.id join engine.run_event e on e.run_id=r.id"
                                    + " and e.seq=n.pause_seq where r.trigger_type='DEBUG' and"
                                    + " r.status in ('RUNNING','WAITING_STEP') and"
                                    + " n.status='WAITING_STEP' and e.created_at<now()-interval '30"
                                    + " minutes'"))
            store.atomic(
                    () -> {
                        long id = TraceStore.number(candidate, "id");
                        int n =
                                store.db()
                                        .update(
                                                "update engine.run set"
                                                    + " status='CANCELLED',stop_reason='DEBUG_TIMEOUT',ended_at=now()"
                                                    + " where id=? and status in"
                                                    + " ('RUNNING','WAITING_STEP')",
                                                id);
                        if (n > 0) {
                            store.db()
                                    .update(
                                            "update engine.node_instance set"
                                                + " status='CANCELLED',ended_at=now() where"
                                                + " run_id=? and status not in"
                                                + " ('SUCCEEDED','FAILED','SKIPPED','ABANDONED','CANCELLED')",
                                            id);
                            store.event(
                                    id,
                                    "RUN_FINISHED",
                                    Map.of("status", "CANCELLED", "stopReason", "DEBUG_TIMEOUT"));
                        }
                        return null;
                    });
    }
}
