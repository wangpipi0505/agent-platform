package cn.agentplatform.skill.application;

import cn.agentplatform.common.*;
import cn.agentplatform.skill.infra.ApprovedConnectionExecution;
import cn.agentplatform.skill.infra.McpAdapter;
import cn.agentplatform.skill.infra.McpTransport;
import cn.agentplatform.skill.infra.McpTransport.Categories;
import cn.agentplatform.skill.infra.McpTransport.McpEndpointSpec;
import cn.agentplatform.skill.infra.McpTransport.McpHandshake;
import cn.agentplatform.skill.infra.McpTransport.McpToolDescriptor;
import cn.agentplatform.skill.infra.McpTransport.McpTransportFailure;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.*;

/**
 * A3-6 MCP 连接档案服务（接口稿 §5.6 MCP 表；库稿 §4.9 两表；主方案 §6.3；台账 §7.4 A3-6）。
 *
 * <p><b>修订绑定</b>：探针（{@link #test}）与发现（{@link #discover}）绑定连接修订号
 * {@code mcp_connection.revision}；配置变更（{@link #updateConfig}）使 revision+1，替换或
 * 停用连接后旧修订的探针/发现结果在写回/发布端拦截丢弃，不得覆盖当前目录。
 *
 * <p><b>批次串行发布（评审 12 复审）</b>：目录版本 = 成功发布的完整快照。发现受理时签发
 * {@code issued_batch_no+1} 并绑定当前修订；只有完整走完分页链的批次（{@code nextCursor}
 * 为空）才在单事务内发布目录——写快照行、把上一代目录中缺席的工具标记 REMOVED、推进
 * {@code batch_no}，发布守卫 {@code revision=绑定修订 AND batch_no<本批次 AND 非 DISABLED}。
 * 分页不完整/中途失败整批作废，上一代目录原样保留（目录可用性优先）；旧批次与旧修订的
 * 迟到发布一律 409 拦截。批次号跨修订单调（库层单调触发器兜底）。
 *
 * <p><b>首期按次建连</b>：test/discover 每次经 {@link McpTransport} SPI 新建会话、用完即弃；
 * 差异审核通过后经既有技能登记入口（{@link SkillCatalog#create}）生成技能草稿，编码沿用
 * {@code mcp__<连接>__<工具>} 前缀约定进工具目录，调用沿用现有 MCP 执行链路。
 */
@Service
public class McpConnectionRegistry {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final McpTransport transport;
    private final SkillCatalog catalog;
    private final ApprovedConnectionResolver approvedConnections;

    private static final int MAX_SCHEMA_BYTES = 262144;

    McpConnectionRegistry(JdbcTemplate db, PlatformTransactionManager manager, McpTransport transport, SkillCatalog catalog) {
        this(db, manager, transport, catalog, null);
    }

    @Autowired
    public McpConnectionRegistry(
            JdbcTemplate db,
            PlatformTransactionManager manager,
            McpTransport transport,
            SkillCatalog catalog, ApprovedConnectionResolver approvedConnections) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.transport = transport;
        this.catalog = catalog;
        this.approvedConnections = approvedConnections;
    }

    private static PlatformException error(int status, String code, String message) {
        return new PlatformException(status, code, message);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object raw) {
        if (!(raw instanceof Map)) throw error(400, "INVALID_MCP_CONNECTION", "字段必须为JSON对象");
        return (Map<String, Object>) raw;
    }

    private static String text(Map<String, Object> b, String key) {
        String value = Objects.toString(b.get(key), "");
        if (value.isBlank() || value.length() > 4096)
            throw error(400, "INVALID_MCP_CONNECTION", "缺少或无效字段: " + key);
        return value;
    }

    private String tenant() {
        return Actor.current().tenantId();
    }

    private static String toString(Object value) {
        return value == null ? null : value.toString();
    }

    private void admin() {
        Actor.current().requireRole("ADMIN");
    }

    private static int revision(Map<String, Object> row) {
        return ((Number) row.get("revision")).intValue();
    }

    private static long batch(Map<String, Object> row) {
        return ((Number) row.get("batch_no")).longValue();
    }

    public static String requestId(Map<String, Object> input) {
        String id = text(input, "requestId");
        if (id.length() > 128) throw error(400, "INVALID_MCP_CONNECTION", "requestId 最多 128 字符");
        return id;
    }

    private static void requireExpected(Map<String, Object> input, String field, long actual, String code) {
        Object expected = input.get(field);
        if (!(expected instanceof Number n) || n.longValue() <= 0 || n.doubleValue() != n.longValue())
            throw error(400, "INVALID_MCP_CONNECTION", field + " 必须为正整数");
        if (n.longValue() != actual) throw error(409, code, "MCP 连接修订或目录批次已变化");
    }

    private void storeRevision(String code) {
        db.update("insert into skill.mcp_connection_revision (tenant_id,connection_code,revision,transport,"
                + "endpoint_profile_ref,base_endpoint,secret_ref,timeout_ms) select tenant_id,code,revision,transport,"
                + "endpoint_profile_ref,base_endpoint,secret_ref,timeout_ms from skill.mcp_connection where tenant_id=? and code=?",
                tenant(), code);
    }

    private static boolean uniqueViolation(Throwable failure) {
        int depth = 0;
        for (Throwable cause = failure; cause != null && depth < 8; cause = cause.getCause(), depth++)
            if (cause instanceof SQLException sql && "23505".equals(sql.getSQLState())) return true;
        return false;
    }

    // ------------------------------------------------------------------ 登记

    /** 连接登记（接口稿 §5.6 POST /admin/mcp-connections）：revision=1，status=DRAFT。 */
    public Map<String, Object> register(Map<String, Object> body) {
        admin();
        var input = object(body);
        String code = text(input, "code");
        if (!code.matches("[A-Za-z][A-Za-z0-9_-]{0,63}"))
            throw error(400, "INVALID_MCP_CONNECTION", "编码无效");
        String name = text(input, "name");
        if (name.length() > 128) throw error(400, "INVALID_MCP_CONNECTION", "名称过长");
        String transportType = text(input, "transport");
        if (!Set.of("STREAMABLE_HTTP", "SSE_LEGACY").contains(transportType))
            throw error(400, "INVALID_MCP_CONNECTION", "transport 只允许 STREAMABLE_HTTP 或 SSE_LEGACY");
        var endpoint = endpointPair(input, null, null);
        String secretRef = secretRef(input.get("secretRef"));
        int timeoutMs = timeoutMs(input.get("timeoutMs"));
        try {
            tx.executeWithoutResult(
                    status -> {
                            db.update(
                                    "insert into skill.mcp_connection(tenant_id,code,name,transport,"
                                        + "endpoint_profile_ref,base_endpoint,secret_ref,timeout_ms,created_by)"
                                        + " values(?,?,?,?,?,?,?,?,?)",
                                    tenant(),
                                    code,
                                    name,
                                    transportType,
                                    endpoint.profileRef(),
                                    endpoint.baseEndpoint(),
                                    secretRef,
                                    timeoutMs,
                                    Actor.current().principalId());
                            storeRevision(code);
                    });
        } catch (DataIntegrityViolationException race) {
            if (uniqueViolation(race))
                throw error(409, "MCP_CONNECTION_CONFLICT", "同租户已存在同编码 MCP 连接");
            throw race;
        }
        return connection(code);
    }

    /** 端点二选一（库稿 §4.9）：引用 app.connection_profile 或直配 base_endpoint，恰好其一。 */
    private record EndpointPair(String profileRef, String baseEndpoint) {}

    private EndpointPair endpointPair(Map<String, Object> input, String oldProfile, String oldBase) {
        Object profile = input.get("endpointProfileRef");
        Object base = input.get("baseEndpoint");
        if (profile == null && base == null) {
            if (oldProfile == null && oldBase == null)
                throw error(
                        400,
                        "INVALID_MCP_CONNECTION",
                        "endpointProfileRef 与 baseEndpoint 必须二选一（库稿 §4.9 成对互斥）");
            return new EndpointPair(oldProfile, oldBase);
        }
        if (profile != null && base != null)
            throw error(
                    400,
                    "INVALID_MCP_CONNECTION",
                    "endpointProfileRef 与 baseEndpoint 只能二选一，不能同时提供");
        if (profile != null) {
            String ref = Objects.toString(profile, "").trim();
            if (ref.isBlank() || ref.length() > 160)
                throw error(400, "INVALID_MCP_CONNECTION", "endpointProfileRef 无效（<=160 字符）");
            return new EndpointPair(ref, null);
        }
        String endpoint = Objects.toString(base, "").trim();
        if (!endpoint.matches("^https?://.*") || endpoint.length() > 2048)
            throw error(400, "INVALID_MCP_CONNECTION", "baseEndpoint 必须为 http(s) URL（<=2048 字符）");
        return new EndpointPair(null, endpoint);
    }

    /**
     * 凭据仅引用不存值（平台纪律）。连接档案的 secret_ref 与技能契约 authRef 同一形状
     * （vault:/env:AGENT_SECRET_*），差异审核生成技能草稿时原样冻结，避免审核时才发现形状不符。
     */
    private String secretRef(Object raw) {
        String ref = raw == null ? "" : Objects.toString(raw, "").trim();
        if (ref.isEmpty()) return null;
        if (ref.length() > 512
                || !(ref.startsWith("vault:") || ref.matches("env:AGENT_SECRET_[A-Z0-9_]+")))
            throw error(400, "INVALID_SECRET_REF", "secret_ref 只能是 vault:/env:AGENT_SECRET_* 引用");
        return ref;
    }

    /**
     * 超时（库稿 §4.9 CHECK >0；服务层收紧到技能契约同界 100..600000，保证差异审核生成的
     * 技能草稿可直接通过既有登记校验，闭环不留暗坑）。
     */
    private int timeoutMs(Object raw) {
        if (!(raw instanceof Number number))
            throw error(400, "INVALID_MCP_CONNECTION", "timeoutMs 必须为正整数");
        long value = number.longValue();
        if (value < 100 || value > 600000)
            throw error(400, "INVALID_MCP_CONNECTION", "timeoutMs 必须为 100 至 600000");
        return (int) value;
    }

    // ------------------------------------------------------------------ 配置变更

    /**
     * 端点、凭据、传输、超时及档案状态的变更递增修订号，冻结新修订并清除旧探针投影。
     */
    public Map<String, Object> updateConfig(String code, Map<String, Object> body) {
        admin();
        var input = object(body);
        return tx.execute(
                status -> {
                    var row = connectionRow(code, true);
                    String oldProfile = (String) row.get("endpoint_profile_ref");
                    String oldBase = (String) row.get("base_endpoint");
                    var endpoint = endpointPair(input, oldProfile, oldBase);
                    String transportType =
                            input.containsKey("transport")
                                    ? text(input, "transport")
                                    : row.get("transport").toString();
                    if (!Set.of("STREAMABLE_HTTP", "SSE_LEGACY").contains(transportType))
                        throw error(
                                400, "INVALID_MCP_CONNECTION", "transport 只允许 STREAMABLE_HTTP 或 SSE_LEGACY");
                    String name =
                            input.containsKey("name")
                                    ? text(input, "name")
                                    : row.get("name").toString();
                    if (name.length() > 128) throw error(400, "INVALID_MCP_CONNECTION", "名称过长");
                    String secretRef =
                            input.containsKey("secretRef")
                                    ? secretRef(input.get("secretRef"))
                                    : (String) row.get("secret_ref");
                    int timeoutMs =
                            input.containsKey("timeoutMs")
                                    ? timeoutMs(input.get("timeoutMs"))
                                    : ((Number) row.get("timeout_ms")).intValue();
                    String targetStatus =
                            input.containsKey("status")
                                    ? text(input, "status")
                                    : row.get("status").toString();
                    if (!Set.of("DRAFT", "ACTIVE", "DISABLED").contains(targetStatus))
                        throw error(400, "INVALID_MCP_CONNECTION", "status 只允许 DRAFT/ACTIVE/DISABLED");
                    int oldRevision = revision(row);
                    if (input.containsKey("requestId") || input.containsKey("expectedRevision")) {
                        requestId(input);
                        requireExpected(input, "expectedRevision", oldRevision, "MCP_CONNECTION_REVISION_STALE");
                    }
                    boolean configChanged =
                            !transportType.equals(row.get("transport").toString())
                                    || !Objects.equals(endpoint.profileRef(), oldProfile)
                                    || !Objects.equals(endpoint.baseEndpoint(), oldBase)
                                    || !Objects.equals(secretRef, row.get("secret_ref"))
                                    || timeoutMs != ((Number) row.get("timeout_ms")).intValue()
                                    || !targetStatus.equals(row.get("status"));
                    int newRevision = configChanged ? oldRevision + 1 : oldRevision;
                    int updated =
                            db.update(
                                    "update skill.mcp_connection set name=?,transport=?,endpoint_profile_ref=?,"
                                        + "base_endpoint=?,secret_ref=?,timeout_ms=?,revision=?,status=?,updated_at=now(),"
                                        + " last_test_result=case when ? then null else last_test_result end,"
                                        + " last_test_at=case when ? then null else last_test_at end"
                                        + " where tenant_id=? and code=? and revision=?",
                                    name,
                                    transportType,
                                    endpoint.profileRef(),
                                    endpoint.baseEndpoint(),
                                    secretRef,
                                    timeoutMs,
                                    newRevision,
                                    targetStatus,
                                    configChanged,
                                    configChanged,
                                    tenant(),
                                    code,
                                    oldRevision);
                    if (updated == 0)
                        throw error(409, "MCP_CONNECTION_CONFLICT", "连接配置已被并发修改，请重试");
                    if (configChanged) storeRevision(code);
                    return connectionView(connectionRow(code));
                });
    }

    // ------------------------------------------------------------------ 查询

    /** 管理查询（接口稿 §5.6 GET /{id}）：修订号、目录版本（最近完整发布批次）、最近测试投影。 */
    public Map<String, Object> connection(String code) {
        admin();
        return connectionView(connectionRow(code));
    }

    /** Only the gateway's scoped console action may call these workspace projections. */
    public Map<String, Object> workspaceConnection(String code, String app) {
        return workspaceRead(code, app).connection();
    }

    public Map<String, Object> workspaceTools(String code, String app) {
        var read = workspaceRead(code, app);
        var out = new LinkedHashMap<>(read.connection());
        out.put("tools", read.tools());
        return out;
    }

    private record WorkspaceRead(Map<String, Object> connection, List<Map<String, Object>> tools) {}

    private WorkspaceRead workspaceRead(String code, String app) {
        var head = connectionRow(code);
        int revision = revision(head);
        String transport = head.get("transport").toString();
        String connectionDigest = PluginCapabilityResolver.connectionDigest(code, revision, transport);
        var grants = db.queryForList("""
                select c.capability::text
                  from skill.plugin_grant g
                  join skill.plugin_version v on v.id=g.plugin_version_id
                  join skill.plugin p on p.id=v.plugin_id and p.tenant_id=v.tenant_id
                  join skill.plugin_source s on s.id=v.source_id and s.tenant_id=v.tenant_id
                  cross join lateral jsonb_array_elements(g.capabilities) c(capability)
                 where v.tenant_id=? and g.grantee_type='WORKSPACE' and g.grantee_code=? and g.status='GRANTED'
                   and p.status='ACTIVE' and s.status='ACTIVE' and v.status='ENABLED'
                   and v.capabilities @> jsonb_build_array(c.capability)
                """, String.class, tenant(), app);
        boolean connectionAllowed = false;
        var tools = new TreeMap<String, Map<String, Object>>();
        for (String grant : grants) {
            var capability = Json.read(grant);
            String type = capability.path("type").asText();
            String ref = capability.path("ref").asText();
            String digest = capability.path("digest").asText();
            if ("MCP_CONNECTION".equals(type) && (code + "@" + revision).equals(ref) && connectionDigest.equals(digest))
                connectionAllowed = true;
            if ("SKILL".equals(type)) addWorkspaceTool(tools, code, revision, transport, ref, digest);
        }
        if (!connectionAllowed && tools.isEmpty())
            throw error(403, "SYS-APP-4031", "该工作区没有此 MCP 连接或工具的有效授权");
        var projection = new LinkedHashMap<String, Object>();
        for (String key : List.of("code", "name", "transport", "status", "revision")) projection.put(key, head.get(key));
        if (head.get("last_test_result") != null) {
            var details = Json.read(head.get("last_test_result").toString());
            projection.put("lastTestResult", Map.of("ok", details.path("ok").asBoolean("OK".equals(details.path("result").asText())),
                    "category", details.path("category").asText(), "protocolVersion", details.path("protocolVersion").asText()));
        }
        return new WorkspaceRead(projection, List.copyOf(tools.values()));
    }

    private void addWorkspaceTool(Map<String, Map<String, Object>> output, String code, int revision, String transport,
            String skillRef, String digest) {
        String[] ref = skillRef.split("@", -1);
        if (ref.length != 2 || !ref[1].matches("[1-9][0-9]{0,8}") || !digest.matches("[a-f0-9]{64}")) return;
        var rows = db.queryForList("""
                select t.tool_name,t.schema,t.output_schema,t.schema_digest,t.batch_no
                  from skill.skill_version v
                  join skill.skill s on s.tenant_id=v.tenant_id and s.code=v.skill_code
                  join skill.mcp_tool_snapshot t on t.tenant_id=v.tenant_id and t.connection_code=?
                    and t.connection_revision=? and t.tool_name=v.contract->'mcpBinding'->>'toolName'
                    and t.schema_digest=v.contract->'mcpBinding'->>'schemaDigest'
                    and t.batch_no::text=v.contract->'mcpBinding'->>'batchNo'
                    and t.skill_draft_ref=(v.skill_code || '@' || v.version_no) and t.status='AUTHORIZED'
                 where v.tenant_id=? and v.skill_code=? and v.version_no=? and v.sha256=?
                   and v.status in ('PUBLISHED','ARCHIVED') and s.status='PUBLISHED' and s.kind='TOOL'
                   and v.contract->'mcpBinding'->>'connectionCode'=? and v.contract->'mcpBinding'->>'revision'=?
                   and v.contract->'mcpBinding'->>'transport'=?
                """, code, revision, tenant(), ref[0], Integer.parseInt(ref[1]), digest, code, String.valueOf(revision), transport);
        for (var row : rows) {
            var tool = new LinkedHashMap<String, Object>();
            String name = row.get("tool_name").toString();
            tool.put("toolName", name);
            tool.put("batchNo", row.get("batch_no"));
            tool.put("schemaDigest", row.get("schema_digest"));
            tool.put("inputSchema", Json.read(row.get("schema").toString(), Object.class));
            if (row.get("output_schema") != null)
                tool.put("outputSchema", Json.read(row.get("output_schema").toString(), Object.class));
            output.put(skillRef, tool);
        }
    }

    private Map<String, Object> connectionRow(String code) {
        return connectionRow(code, false);
    }

    private Map<String, Object> connectionRow(String code, boolean locked) {
        var rows =
                db.queryForList(
                        "select tenant_id,code,name,transport,endpoint_profile_ref,base_endpoint,"
                            + "secret_ref,timeout_ms,revision,status,batch_no,issued_batch_no,issued_test_no,"
                            + "last_test_at,last_test_result,created_by,created_at,updated_at"
                            + " from skill.mcp_connection where tenant_id=? and code=?" + (locked ? " for update" : ""),
                        tenant(),
                        code);
        if (rows.isEmpty()) throw error(404, "MCP_CONNECTION_NOT_FOUND", "MCP 连接不存在");
        return rows.getFirst();
    }

    private Map<String, Object> connectionView(Map<String, Object> row) {
        var view = new LinkedHashMap<String, Object>();
        view.put("code", row.get("code"));
        view.put("name", row.get("name"));
        view.put("transport", row.get("transport"));
        view.put("status", row.get("status"));
        view.put("revision", ((Number) row.get("revision")).intValue());
        view.put("batchNo", ((Number) row.get("batch_no")).longValue());
        view.put("issuedBatchNo", ((Number) row.get("issued_batch_no")).longValue());
        view.put("endpointProfileRef", row.get("endpoint_profile_ref"));
        view.put("baseEndpoint", row.get("base_endpoint"));
        // 凭据只回"已配置"标记，opaque secret_ref 不成为可转接的能力票据（对齐技能管理 publicView）。
        view.put("secretConfigured", row.get("secret_ref") != null);
        view.put("timeoutMs", ((Number) row.get("timeout_ms")).intValue());
        view.put("lastTestAt", toString(row.get("last_test_at")));
        view.put(
                "lastTestResult",
                row.get("last_test_result") == null
                        ? null
                        : Json.read(row.get("last_test_result").toString(), Object.class));
        view.put("createdBy", row.get("created_by"));
        view.put("createdAt", toString(row.get("created_at")));
        view.put("updatedAt", toString(row.get("updated_at")));
        var latest = db.queryForList("select * from skill.mcp_discovery_receipt"
                + " where tenant_id=? and connection_code=? and connection_revision=? order by batch_no desc limit 1",
                tenant(), row.get("code"), revision(row));
        view.put("lastDiscovery", latest.isEmpty() ? null : discoveryView(latest.getFirst()));
        boolean currentCatalog = batch(row) > 0 && Boolean.TRUE.equals(db.queryForObject("select exists ("
                        + "select 1 from skill.mcp_discovery_receipt where tenant_id=? and connection_code=?"
                        + " and connection_revision=? and batch_no=? and status='SUCCEEDED' union all"
                        + " select 1 from skill.mcp_tool_snapshot where tenant_id=? and connection_code=?"
                        + " and connection_revision=? and batch_no=?)", Boolean.class,
                tenant(), row.get("code"), revision(row), batch(row), tenant(), row.get("code"), revision(row), batch(row)));
        view.put("catalogBatchNo", currentCatalog ? batch(row) : null);
        return view;
    }

    // ------------------------------------------------------------------ 连接测试（探针）

    /**
     * 连接测试（接口稿 §5.6 POST /{id}/test）：按次建连——握手+鉴权，再完整走一遍工具列举
     * 证明链路可用；失败返回具体失败类别（AUTH_FAILED/TIMEOUT/UNREACHABLE/PROTOCOL_ERROR）。
     * 探针绑定当前修订号：写回 last_test_* 时守卫 revision 未变，修订已递增（连接已替换）的
     * 迟到探针结果拦截丢弃（响应 discarded=true，不改当前档案）。
     */
    public Map<String, Object> test(String code) {
        admin();
        var row = tx.execute(status -> {
            var locked = connectionRow(code, true);
            requireOperable(locked);
            long testNo = db.queryForObject("update skill.mcp_connection set issued_test_no=issued_test_no+1"
                    + " where tenant_id=? and code=? returning issued_test_no", Long.class, tenant(), code);
            locked.put("issued_test_no", testNo);
            return locked;
        });
        int boundRevision = revision(row);
        long started = System.nanoTime();
        var catalog = fetch(row);
        var result = catalog.handshake();
        var projection = new LinkedHashMap<String, Object>();
        projection.put("ok", result.ok());
        projection.put("result", result.ok() ? "OK" : "FAILED");
        projection.put("category", result.category());
        if (result.message() != null) projection.put("message", result.message());
        if (result.protocolVersion() != null) projection.put("protocolVersion", result.protocolVersion());
        if (result.serverInfo() != null) projection.put("serverInfo", result.serverInfo());
        projection.put("toolCount", catalog.tools().size());
        projection.put("latencyMs", (System.nanoTime() - started) / 1_000_000);
        int updated = db.update("update skill.mcp_connection set last_test_at=now(),last_test_result=?::jsonb,"
                + "updated_at=now() where tenant_id=? and code=? and revision=? and issued_test_no=?"
                + " and status<>'DISABLED'", Json.write(projection), tenant(), code, boundRevision, row.get("issued_test_no"));
        projection.put("code", code);
        projection.put("revision", boundRevision);
        projection.put("discarded", updated == 0);
        if (updated == 0) projection.put("discardReason",
                revision(connectionRow(code)) == boundRevision ? "TEST_SUPERSEDED" : "REVISION_CHANGED");
        return projection;
    }

    private void requireOperable(Map<String, Object> row) {
        if ("DISABLED".equals(row.get("status")))
            throw error(409, "MCP_CONNECTION_DISABLED", "停用的连接不受理测试或发现");
    }

    private McpTransport.McpCatalog fetch(Map<String, Object> row) {
        try {
            return transport.fetch(spec(row, null, "read"));
        } catch (McpTransportFailure failure) {
            return new McpTransport.McpCatalog(McpHandshake.fail(failure.category(), failure.getMessage()), List.of());
        }
    }

    private McpEndpointSpec spec(Map<String, Object> row, String skillCode, String use) {
        String profile = (String) row.get("endpoint_profile_ref");
        var approved = profile == null ? null : profileEndpoint(profile, skillCode, use);
        String endpoint = approved == null ? (String) row.get("base_endpoint") : approved.baseEndpoint();
        String ref = approved == null ? (String) row.get("secret_ref") : approved.secretRef();
        return new McpEndpointSpec(tenant(), row.get("code").toString(), revision(row), row.get("transport").toString(),
                endpoint, ref, ((Number) row.get("timeout_ms")).intValue(), approved);
    }

    private ApprovedConnectionExecution profileEndpoint(String reference, String skillCode, String use) {
        if (approvedConnections == null || !reference.matches("[a-z][a-z0-9-]{2,47}@[1-9][0-9]{0,8}"))
            throw error(409, "MCP_CONNECTION_PROFILE_UNRESOLVED", "批准端点档案需指定 profileId@revision");
        var parts = reference.split("@", 2);
        return approvedConnections.mcpEndpoint(parts[0], Integer.parseInt(parts[1]), skillCode, use);
    }

    // ------------------------------------------------------------------ 发现与批次串行发布

    /**
     * 发现（接口稿 §5.6 POST /{id}/discover）：受理即签发批次号并绑定当前修订；按次建连
     * 完整走完分页链后单事务发布目录。分页不完整/传输失败整批作废、保留上一代目录
     * （响应 status=FAILED 携带具体类别与 catalogPreserved 标记）；旧修订/旧批次/停用连接的
     * 发布在 {@link #publishBatch} 拦截（409）。失败发现不落任何快照行，批次号随
     * issued_batch_no 单调消耗，下一次发现必然大于本次。
     */
    Map<String, Object> discover(String code) {
        return discover(code, UUID.randomUUID().toString());
    }

    public Map<String, Object> discover(String code, String requestId) {
        admin();
        var actor = Actor.current();
        String digest = Digest.sha256(Json.canonical(List.of("mcp-discover", code)));
        Map<String, Object> bound;
        try {
            bound = tx.execute(status -> {
                var head = connectionRow(code, true);
                var previous = receipt(actor, requestId, digest);
                if (previous != null) return previous;
                requireOperable(head);
                var allocated = allocateBatch(code);
                db.update("insert into skill.mcp_discovery_receipt(tenant_id,connection_code,connection_revision,"
                        + "batch_no,principal_id,request_id,request_digest,status) values(?,?,?,?,?,?,?,'RUNNING')",
                        tenant(), code, revision(allocated), allocated.get("issued_batch_no"), actor.principalId(), requestId, digest);
                return allocated;
            });
        } catch (DataIntegrityViolationException race) {
            if (!uniqueViolation(race)) throw race;
            var previous = receipt(actor, requestId, digest);
            if (previous == null) throw race;
            return discoveryView(previous);
        }
        if (bound.containsKey("request_id")) return discoveryView(bound);
        int boundRevision = revision(bound);
        long batch = ((Number) bound.get("issued_batch_no")).longValue();
        try {
            var catalog = fetch(bound);
            if (!catalog.handshake().ok()) {
                completeReceipt(code, boundRevision, batch, catalog.handshake().category(), null);
            } else {
                tx.executeWithoutResult(status -> {
                    var published = publishBatch(code, boundRevision, batch, catalog.tools());
                    completeReceipt(code, boundRevision, batch, null, Map.of("toolCount", published.toolCount(),
                            "added", published.added(), "changed", published.changed(), "removed", published.removed()));
                });
            }
        } catch (PlatformException failed) {
            String category = switch (failed.code()) {
                case "MCP_CONNECTION_REVISION_STALE", "MCP_DISCOVERY_BATCH_STALE", "MCP_CONNECTION_DISABLED",
                     "MCP_CONNECTION_PROFILE_UNRESOLVED" -> failed.code();
                default -> Categories.PROTOCOL_ERROR;
            };
            completeReceipt(code, boundRevision, batch, category, null);
            if (!Categories.PROTOCOL_ERROR.equals(category)) throw failed;
        }
        return discoveryView(Objects.requireNonNull(receipt(actor, requestId, digest)));
    }

    private Map<String, Object> receipt(Actor actor, String requestId, String digest) {
        var rows = db.queryForList("select * from skill.mcp_discovery_receipt"
                + " where tenant_id=? and principal_id=? and request_id=?", actor.tenantId(), actor.principalId(), requestId);
        if (rows.isEmpty()) return null;
        var row = rows.getFirst();
        if (!digest.equals(row.get("request_digest"))) throw error(409, "REQUEST_REPLAY", "请求号已用于另一 MCP 连接");
        return row;
    }

    private void completeReceipt(String code, int revision, long batch, String category, Map<String, Object> changes) {
        db.update("update skill.mcp_discovery_receipt set status=?,completed_at=now(),category=?,changes=?::jsonb"
                + " where tenant_id=? and connection_code=? and connection_revision=? and batch_no=? and status='RUNNING'",
                changes == null ? "FAILED" : "SUCCEEDED", category, changes == null ? null : Json.write(changes),
                tenant(), code, revision, batch);
    }

    private Map<String, Object> discoveryView(Map<String, Object> row) {
        var view = new LinkedHashMap<String, Object>();
        view.put("code", row.get("connection_code"));
        view.put("connectionCode", row.get("connection_code"));
        view.put("revision", row.get("connection_revision"));
        view.put("batchNo", row.get("batch_no"));
        view.put("status", row.get("status"));
        view.put("startedAt", toString(row.get("started_at")));
        view.put("completedAt", toString(row.get("completed_at")));
        if (row.get("category") != null) {
            view.put("category", row.get("category"));
            view.put("catalogPreserved", true);
        }
        if (row.get("changes") != null) {
            var material = object(Json.read(row.get("changes").toString(), Object.class));
            view.put("changes", material);
            view.putAll(material);
            view.put("catalogPublished", true);
        }
        return view;
    }

    /**
     * 批次签发（发现受理）：issued_batch_no 原子 +1 并锁定行读取当前修订与端点配置——
     * 同一连接并行发现按签发顺序获得严格递增的批次号，发布按批次号串行（台账 A3-6：目录
     * 发布=完整批次串行）。停用连接不签发（未完成批次随停用失效）。
     */
    Map<String, Object> allocateBatch(String code) {
        return tx.execute(
                status -> {
                    var rows =
                            db.queryForList(
                                    "update skill.mcp_connection set issued_batch_no=issued_batch_no+1,"
                                        + "updated_at=now() where tenant_id=? and code=? and status<>'DISABLED'"
                                        + " returning code,revision,transport,base_endpoint,endpoint_profile_ref,"
                                        + "secret_ref,timeout_ms,issued_batch_no",
                                    tenant(),
                                    code);
                    if (rows.isEmpty()) {
                        if (db.queryForList(
                                        "select 1 from skill.mcp_connection where tenant_id=? and code=?",
                                        tenant(),
                                        code)
                                .isEmpty())
                            throw error(404, "MCP_CONNECTION_NOT_FOUND", "MCP 连接不存在");
                        throw error(409, "MCP_CONNECTION_DISABLED", "停用的连接不受理发现");
                    }
                    return rows.getFirst();
                });
    }

    /** 完整批次发布结果：目录条数与相对上一代目录的差异（ADDED/CHANGED/REMOVED 工具名）。 */
    record BatchPublication(long batchNo, int toolCount, List<String> added, List<String> changed,
            List<String> removed) {}

    /**
     * 发布完整批次（discover 内部缝，测试用于确定性构造迟到/旧批次发布）：单事务内
     * 写本批次快照行（与上一代目录比摘要：一致 AVAILABLE、不同 CHANGED 进待审核）、
     * 上一代目录缺席工具标记 REMOVED（既有 skill_draft_ref 保留，对齐"已发布引用只解析到
     * 原版本"）、推进 batch_no。发布守卫（修订绑定 + 批次单调 + 非停用）失败即 409，
     * 事务回滚不留半批。
     */
    BatchPublication publishBatch(
            String code, int boundRevision, long boundBatch, List<McpToolDescriptor> tools) {
        Objects.requireNonNull(tools, "tools");
        return tx.execute(
                status -> {
                    var rows =
                            db.queryForList(
                                    "select code,revision,status,batch_no from skill.mcp_connection"
                                        + " where tenant_id=? and code=? for update",
                                    tenant(),
                                    code);
                    if (rows.isEmpty())
                        throw error(404, "MCP_CONNECTION_NOT_FOUND", "MCP 连接不存在");
                    var row = rows.getFirst();
                    if ("DISABLED".equals(row.get("status")))
                        throw error(409, "MCP_CONNECTION_DISABLED", "停用连接的未完成批次失效");
                    if (((Number) row.get("revision")).intValue() != boundRevision)
                        throw error(
                                409,
                                "MCP_CONNECTION_REVISION_STALE",
                                "发现绑定的修订已过期（连接配置已变更），旧修订发现结果拦截丢弃");
                    long publishedBatch = ((Number) row.get("batch_no")).longValue();
                    if (publishedBatch >= boundBatch)
                        throw error(
                                409,
                                "MCP_DISCOVERY_BATCH_STALE",
                                "发现批次 " + boundBatch + " 不大于已发布批次 " + publishedBatch
                                        + "，旧批次结果不覆盖目录");
                    // 上一代目录（同修订、当前已发布批次）；修订变更后第一代目录为空 → 全部视为新增。
                    var previous = new LinkedHashMap<String, Map<String, Object>>();
                    if (publishedBatch > 0)
                        db.queryForList(
                                        "select tool_name,schema_digest,schema_digest_version,reviewed_at,skill_draft_ref,status"
                                            + " from skill.mcp_tool_snapshot"
                                            + " where tenant_id=? and connection_code=? and connection_revision=?"
                                            + " and batch_no=?",
                                        tenant(),
                                        code,
                                        boundRevision,
                                        publishedBatch)
                                .forEach(
                                        r ->
                                                previous.put(
                                                        r.get("tool_name").toString(),
                                                        r));
                    var digests = new LinkedHashMap<String, String>();
                    var added = new ArrayList<String>();
                    var changed = new ArrayList<String>();
                    for (var tool : tools) {
                        String name = validatedToolName(tool);
                        String schemaJson = Json.write(object(tool.inputSchema()));
                        if (schemaJson.getBytes(StandardCharsets.UTF_8).length > MAX_SCHEMA_BYTES)
                            throw error(400, "INVALID_MCP_TOOL_SCHEMA", "工具 " + name + " 的 Schema 超过 256KB 上限");
                        String outputJson = tool.outputSchema() == null ? null : Json.write(tool.outputSchema());
                        if (outputJson != null && outputJson.getBytes(StandardCharsets.UTF_8).length > MAX_SCHEMA_BYTES)
                            throw error(400, "INVALID_MCP_TOOL_SCHEMA", "工具 " + name + " 的输出 Schema 超过 256KB 上限");
                        String digest = McpAdapter.schemaDigest(tool.inputSchema(), tool.outputSchema());
                        if (digests.containsKey(name))
                            throw error(409, "MCP_TOOL_DUPLICATED", "本批次工具名重复: " + name);
                        digests.put(name, digest);
                        String nextStatus;
                        var old = previous.get(name);
                        Object reviewedAt = null;
                        Object draftRef = null;
                        if (old == null) {
                            nextStatus = "AVAILABLE";
                            added.add(name);
                        } else if (sameToolSchema(old, tool, digest)) {
                            nextStatus = old.get("status").toString();
                            reviewedAt = old.get("reviewed_at");
                            draftRef = old.get("skill_draft_ref");
                        } else {
                            nextStatus = "CHANGED";
                            changed.add(name);
                        }
                        db.update(
                                "insert into skill.mcp_tool_snapshot(tenant_id,connection_code,"
                                    + "connection_revision,batch_no,tool_name,schema,output_schema,schema_digest,"
                                    + "schema_digest_version,status,reviewed_at,skill_draft_ref)"
                                    + " values(?,?,?,?,?,?::jsonb,?::jsonb,?,2,?,?,?)",
                                tenant(),
                                code,
                                boundRevision,
                                boundBatch,
                                name,
                                schemaJson,
                                outputJson,
                                digest,
                                nextStatus,
                                reviewedAt,
                                draftRef);
                    }
                    var removed = new ArrayList<String>();
                    for (var name : previous.keySet())
                        if (!digests.containsKey(name)) {
                            db.update(
                                    "update skill.mcp_tool_snapshot set status='REMOVED'"
                                        + " where tenant_id=? and connection_code=? and connection_revision=?"
                                        + " and batch_no=? and tool_name=?",
                                    tenant(),
                                    code,
                                    boundRevision,
                                    publishedBatch,
                                    name);
                            removed.add(name);
                        }
                    int updated =
                            db.update(
                                    "update skill.mcp_connection set batch_no=?,updated_at=now()"
                                        + " where tenant_id=? and code=? and revision=? and batch_no<?"
                                        + " and status<>'DISABLED'",
                                    boundBatch,
                                    tenant(),
                                    code,
                                    boundRevision,
                                    boundBatch);
                    if (updated == 0)
                        throw error(
                                409,
                                "MCP_DISCOVERY_BATCH_STALE",
                                "目录已推进，本批次发布被拦截（并发发布或修订变更）");
                    Collections.sort(added);
                    Collections.sort(changed);
                    Collections.sort(removed);
                    return new BatchPublication(boundBatch, digests.size(), added, changed, removed);
                });
    }

    private boolean sameToolSchema(Map<String, Object> old, McpToolDescriptor tool, String newDigest) {
        String previousDigest = old.get("schema_digest").toString();
        if (((Number) old.get("schema_digest_version")).intValue() == 1)
            return tool.outputSchema() == null && Digest.sha256(Json.canonical(tool.inputSchema())).equals(previousDigest);
        return newDigest.equals(previousDigest);
    }

    private String validatedToolName(McpToolDescriptor tool) {
        if (tool == null || tool.name() == null || tool.name().isBlank() || tool.name().length() > 160)
            throw error(400, "INVALID_MCP_TOOL", "远端工具名无效（<=160 字符）");
        if (!(tool.inputSchema() instanceof Map))
            throw error(400, "INVALID_MCP_TOOL_SCHEMA", "工具 " + tool.name() + " 的 Schema 必须为JSON对象");
        return tool.name();
    }

    // ------------------------------------------------------------------ 目录与差异

    /**
     * 目录查询（接口稿 §5.6 GET /{id}/tools?diff=true）：目录 = 当前修订的已发布批次快照行
     * （修订变更后尚未重发现时目录为空，catalogBatchNo 为 null）。diff=true 时与同修订
     * 相邻已发布批次比摘要，给出 ADDED/CHANGED/REMOVED 工具名清单。
     */
    public Map<String, Object> tools(String code, boolean diff) {
        admin();
        var row = connectionRow(code);
        int revision = ((Number) row.get("revision")).intValue();
        long catalogBatch = ((Number) row.get("batch_no")).longValue();
        var catalog =
                db.queryForList(
                        "select tool_name,schema,output_schema,schema_digest,schema_digest_version,status,discovered_at,reviewed_at,"
                            + "skill_draft_ref from skill.mcp_tool_snapshot"
                            + " where tenant_id=? and connection_code=? and connection_revision=?"
                            + " and batch_no=? order by tool_name",
                        tenant(),
                        code,
                        revision,
                        catalogBatch);
        var view = new LinkedHashMap<String, Object>();
        view.put("code", code);
        view.put("revision", revision);
        view.put("batchNo", catalogBatch);
        var published = db.queryForList("select changes from skill.mcp_discovery_receipt where tenant_id=?"
                + " and connection_code=? and connection_revision=? and batch_no=? and status='SUCCEEDED'",
                tenant(), code, revision, catalogBatch);
        view.put("catalogBatchNo", catalog.isEmpty() && published.isEmpty() ? null : catalogBatch);
        var toolViews = new ArrayList<Map<String, Object>>();
        var currentDigests = new LinkedHashMap<String, String>();
        for (var r : catalog) {
            String name = r.get("tool_name").toString();
            currentDigests.put(name, r.get("schema_digest").toString());
            var item = new LinkedHashMap<String, Object>();
            item.put("toolName", name);
            item.put("schemaDigest", r.get("schema_digest"));
            item.put("schemaDigestVersion", r.get("schema_digest_version"));
            item.put("inputSchema", Json.read(r.get("schema").toString(), Object.class));
            item.put("outputSchema", r.get("output_schema") == null ? null : Json.read(r.get("output_schema").toString(), Object.class));
            item.put("status", r.get("status"));
            item.put("discoveredAt", toString(r.get("discovered_at")));
            item.put("reviewedAt", toString(r.get("reviewed_at")));
            item.put("skillDraftRef", r.get("skill_draft_ref"));
            toolViews.add(item);
        }
        view.put("tools", toolViews);
        if (diff && !published.isEmpty()) {
            var changes = object(Json.read(published.getFirst().get("changes").toString(), Object.class));
            view.put("diff", Map.of("added", changes.get("added"), "changed", changes.get("changed"), "removed", changes.get("removed")));
            return view;
        }
        if (diff) {
            var previous = new LinkedHashMap<String, String>();
            if (!catalog.isEmpty()) {
                Long previousBatch =
                        db.queryForObject(
                                "select coalesce(max(batch_no),0) from skill.mcp_tool_snapshot"
                                    + " where tenant_id=? and connection_code=? and connection_revision=?"
                                    + " and batch_no<?",
                                Long.class,
                                tenant(),
                                code,
                                revision,
                                catalogBatch);
                if (previousBatch != null && previousBatch > 0)
                    db.queryForList(
                                    "select tool_name,schema_digest from skill.mcp_tool_snapshot"
                                        + " where tenant_id=? and connection_code=? and connection_revision=?"
                                        + " and batch_no=?",
                                    tenant(),
                                    code,
                                    revision,
                                    previousBatch)
                            .forEach(
                                    r ->
                                            previous.put(
                                                    r.get("tool_name").toString(),
                                                    r.get("schema_digest").toString()));
            }
            var added = new ArrayList<String>();
            var changed = new ArrayList<String>();
            for (var entry : currentDigests.entrySet()) {
                String before = previous.get(entry.getKey());
                if (before == null) added.add(entry.getKey());
                else if (!before.equals(entry.getValue())) changed.add(entry.getKey());
            }
            var removed = new ArrayList<String>();
            for (var name : previous.keySet())
                if (!currentDigests.containsKey(name)) removed.add(name);
            Collections.sort(added);
            Collections.sort(changed);
            Collections.sort(removed);
            var diffView = new LinkedHashMap<String, Object>();
            diffView.put("added", added);
            diffView.put("changed", changed);
            diffView.put("removed", removed);
            view.put("diff", diffView);
        }
        return view;
    }

    // ------------------------------------------------------------------ 差异审核

    /**
     * 差异审核（接口稿 §5.6 POST .../tools/review）：对象为当前目录中的工具。
     * decision=APPROVE（缺省）经既有技能登记入口生成技能草稿（编码 mcp__&lt;连接&gt;__&lt;工具&gt;，
     * 主方案 §6.3 名称前缀约定），快照行迁移 AUTHORIZED 并冻结 skill_draft_ref；重复审核
     * 幂等返回既有引用。decision=SUBMIT 将 CHANGED 受理为 PENDING_REVIEW（人工审核队列）；
     * decision=REJECT 把 PENDING_REVIEW 驳回 CHANGED。
     */
    public Map<String, Object> review(String code, Map<String, Object> body) {
        admin();
        var input = object(Objects.requireNonNullElse(body, Map.of()));
        String toolName = text(input, "toolName");
        if (toolName.length() > 160) throw error(400, "INVALID_MCP_REVIEW", "toolName 无效");
        String decision =
                input.containsKey("decision") ? text(input, "decision") : "APPROVE";
        if (!Set.of("APPROVE", "SUBMIT", "REJECT").contains(decision))
            throw error(400, "INVALID_MCP_REVIEW", "decision 只允许 APPROVE/SUBMIT/REJECT");
        return tx.execute(status -> {
                    var row = connectionRow(code, true);
                    requireOperable(row);
                    int revision = revision(row);
                    long catalogBatch = batch(row);
                    if (catalogBatch == 0)
                        throw error(409, "MCP_DISCOVERY_BATCH_STALE", "尚无已发布目录，先完成一次发现");
                    if (input.containsKey("requestId")) {
                        requestId(input);
                        requireExpected(input, "revision", revision, "MCP_CONNECTION_REVISION_STALE");
                        requireExpected(input, "batchNo", catalogBatch, "MCP_DISCOVERY_BATCH_STALE");
                    }
                    var targets =
                            db.queryForList(
                                    "select tool_name,status,skill_draft_ref,schema,output_schema,schema_digest,schema_digest_version from skill.mcp_tool_snapshot"
                                        + " where tenant_id=? and connection_code=? and connection_revision=?"
                                        + " and batch_no=? and tool_name=? for update",
                                    tenant(),
                                    code,
                                    revision,
                                    catalogBatch,
                                    toolName);
                    if (targets.isEmpty())
                        throw error(404, "MCP_TOOL_NOT_FOUND", "当前目录中没有该工具: " + toolName);
                    var target = targets.getFirst();
                    if (input.containsKey("requestId") && !text(input, "schemaDigest").equals(target.get("schema_digest")))
                        throw error(409, "MCP_TOOL_SCHEMA_CHANGED", "审核提交的工具 Schema 摘要已变化");
                    String current = target.get("status").toString();
                    if ("REMOVED".equals(current))
                        throw error(409, "MCP_CONNECTION_STATE", "工具已移除，不能审核: " + toolName);
                    switch (decision) {
                        case "SUBMIT" -> {
                            if (!"CHANGED".equals(current))
                                throw error(
                                        409,
                                        "MCP_CONNECTION_STATE",
                                        "只有差异变更（CHANGED）工具可受理审核: " + toolName);
                            db.update(
                                    "update skill.mcp_tool_snapshot set status='PENDING_REVIEW'"
                                        + " where tenant_id=? and connection_code=? and connection_revision=?"
                                        + " and batch_no=? and tool_name=? and status='CHANGED'",
                                    tenant(),
                                    code,
                                    revision,
                                    catalogBatch,
                                    toolName);
                        }
                        case "REJECT" -> {
                            if (!"PENDING_REVIEW".equals(current))
                                throw error(
                                        409,
                                        "MCP_CONNECTION_STATE",
                                        "只有已受理（PENDING_REVIEW）工具可驳回: " + toolName);
                            db.update(
                                    "update skill.mcp_tool_snapshot set status='CHANGED'"
                                        + " where tenant_id=? and connection_code=? and connection_revision=?"
                                        + " and batch_no=? and tool_name=? and status='PENDING_REVIEW'",
                                    tenant(),
                                    code,
                                    revision,
                                    catalogBatch,
                                    toolName);
                        }
                        default -> {
                            if ("AUTHORIZED".equals(current))
                                return reviewView(code, revision, catalogBatch, toolName, "AUTHORIZED",
                                        target.get("skill_draft_ref").toString());
                            String draftRef = createSkillDraft(code, row, toolName, catalogBatch, target);
                            int updated =
                                    db.update(
                                            "update skill.mcp_tool_snapshot set status='AUTHORIZED',"
                                                + "reviewed_at=now(),skill_draft_ref=?"
                                                + " where tenant_id=? and connection_code=? and connection_revision=?"
                                                + " and batch_no=? and tool_name=?"
                                                + " and status in ('AVAILABLE','CHANGED','PENDING_REVIEW')",
                                            draftRef,
                                            tenant(),
                                            code,
                                            revision,
                                            catalogBatch,
                                            toolName);
                            if (updated == 0)
                                throw error(409, "MCP_CONNECTION_STATE", "工具状态已变化，审核未生效: " + toolName);
                        }
                    }
                    return reviewView(code, revision, catalogBatch, toolName, null, null);
                });
    }

    private Map<String, Object> reviewView(
            String code, int revision, long batch, String toolName, String status, String draftRef) {
        var fresh =
                db.queryForList(
                        "select status,reviewed_at,skill_draft_ref,schema_digest from skill.mcp_tool_snapshot"
                            + " where tenant_id=? and connection_code=? and connection_revision=?"
                            + " and batch_no=? and tool_name=?",
                        tenant(),
                        code,
                        revision,
                        batch,
                        toolName);
        var r = fresh.getFirst();
        var view = new LinkedHashMap<String, Object>();
        view.put("code", code);
        view.put("connectionCode", code);
        view.put("schemaDigest", r.get("schema_digest"));
        view.put("revision", revision);
        view.put("batchNo", batch);
        view.put("toolName", toolName);
        view.put("status", r.get("status"));
        view.put("reviewedAt", toString(r.get("reviewed_at")));
        view.put("skillDraftRef", r.get("skill_draft_ref"));
        if (status != null) view.put("previousStatus", status);
        if (draftRef != null) view.put("skillDraftRef", draftRef);
        return view;
    }

    private String createSkillDraft(String connectionCode, Map<String, Object> connection, String toolName, long batch,
            Map<String, Object> snapshot) {
        var spec = spec(connection, null, "read");
        String draftCode = draftCode(connectionCode, toolName);
        var body = new LinkedHashMap<String, Object>();
        body.put("code", draftCode);
        body.put("name", ("MCP " + toolName).substring(0, Math.min(128, 4 + toolName.length())));
        body.put("type", "MCP");
        body.put("description", "MCP 连接 " + connectionCode + " 工具 " + toolName);
        body.put("endpoint", spec.endpoint());
        body.put("toolName", toolName);
        body.put("timeoutMs", spec.timeoutMs());
        body.put("inputSchema", Json.read(snapshot.get("schema").toString(), Object.class));
        if (snapshot.get("output_schema") != null)
            body.put("outputSchema", Json.read(snapshot.get("output_schema").toString(), Object.class));
        body.put("execution", Map.of("readonly", true, "sideEffect", false, "idempotent", false, "cancellable", false));
        body.put("guard", Map.of("attributes", Map.of(), "roles", List.of("ADMIN")));
        return catalog.createReviewedMcpDraft(body, Map.of("connectionCode", connectionCode, "revision", spec.connectionRevision(),
                "transport", spec.transport(), "toolName", toolName, "batchNo", batch, "schemaDigest", snapshot.get("schema_digest")));
    }

    public void requireExecutable(Map<String, Object> skill) {
        executionContract(skill);
    }

    /** Verify the reviewed exact version before exposing endpoint and credentials to an adapter. */
    Map<String, Object> executionContract(Map<String, Object> skill) {
        if (!(skill.get("mcpBinding") instanceof Map<?, ?> binding)) return skill;
        String code = binding.get("connectionCode").toString();
        var head = connectionRow(code);
        if (!"ACTIVE".equals(head.get("status")))
            throw error(409, "MCP_CONNECTION_DISABLED", "MCP 技能只允许使用启用的连接");
        var rows = db.queryForList("select r.connection_code as code,r.revision,r.transport,r.endpoint_profile_ref,"
                + "r.base_endpoint,r.secret_ref,r.timeout_ms,t.schema_digest_version from skill.mcp_connection_revision r"
                + " join skill.mcp_tool_snapshot t on r.tenant_id=t.tenant_id and r.connection_code=t.connection_code"
                + " and r.revision=t.connection_revision where r.tenant_id=? and r.connection_code=? and r.revision=?"
                + " and r.transport=? and t.batch_no=? and t.tool_name=? and t.schema_digest=? and t.skill_draft_ref=?",
                tenant(), code, binding.get("revision"), binding.get("transport"), binding.get("batchNo"),
                binding.get("toolName"), binding.get("schemaDigest"), skill.get("code") + "@" + skill.get("versionNo"));
        if (rows.isEmpty()) throw error(409, "MCP_REVIEW_CONFLICT", "MCP 技能版本缺少审核工具快照");
        var row = rows.getFirst();
        var declared = object(skill.get("execution"));
        String use = Boolean.TRUE.equals(declared.get("sideEffect")) ? "write"
                : Boolean.TRUE.equals(declared.get("readonly")) ? "read" : "execute";
        var spec = spec(row, skill.get("code").toString(), use);
        var runtime = new LinkedHashMap<>(skill);
        runtime.put("endpoint", spec.endpoint());
        runtime.put("authRef", Objects.toString(spec.secretRef(), ""));
        var checked = new LinkedHashMap<String, Object>(object(binding));
        checked.put("schemaDigestVersion", ((Number) row.get("schema_digest_version")).intValue());
        runtime.put("mcpBinding", checked);
        if (spec.approved() != null) runtime.put(ApprovedConnectionExecution.KEY, spec.approved());
        return runtime;
    }

    /**
     * mcp__&lt;连接&gt;__&lt;工具&gt; 编码约定（主方案 §6.3）：非法字符折叠为 _；连接段截到
     * 40 字符、工具段用剩余预算，总长不超过技能编码上界 64。长名截断可能撞编码——由
     * SKILL_CODE_CONFLICT 映射为 409 MCP_REVIEW_CONFLICT 明确暴露。
     */
    static String draftCode(String connectionCode, String toolName) {
        String codePart =
                connectionCode.length() <= 40 ? connectionCode : connectionCode.substring(0, 40);
        int toolRoom = 64 - ("mcp__".length() + codePart.length() + "__".length());
        if (toolRoom <= 0)
            throw error(400, "INVALID_MCP_REVIEW", "连接编码过长，无法生成 mcp__ 前缀技能编码");
        String toolPart = toolName.replaceAll("[^A-Za-z0-9_-]", "_").replaceAll("_+", "_");
        if (toolPart.length() > toolRoom) toolPart = toolPart.substring(0, toolRoom);
        return "mcp__" + codePart + "__" + toolPart;
    }
}
