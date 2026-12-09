package cn.agentplatform.engine.api;




import cn.agentplatform.common.*;
import cn.agentplatform.common.authority.IntegrationRuntimeRoutes;
import cn.agentplatform.common.authority.PortalTaskRoutes;
import cn.agentplatform.engine.infra.PortalOwnedTaskAccess;
import cn.agentplatform.engine.infra.PortalRuntimeAccess;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * T2-2（台账 §7.3）：任务域 HTTP 端点（接口稿 §5.2）。
 * 网关/authority 登记照 S2-1 目录行方式（admin-common agent-service-authority.json）。
 *
 * <p>R-9⑤（M5-2 缺陷登记②收口）：{taskId} 路径变量为对外业务号（public_id/taskId 形态，
 * contracts/error-codes.md §1 + 接口稿 §5.2）——受理/列表回业务号、后续端点同形状回传；
 * {@link cn.agentplatform.engine.application.Tasks#resolveTaskId} 解析到内部 id
 * （纯数字形态保持兼容）。网关路由形状 [A-Za-z0-9_-]+ 两种形态均可入（R-9② 已接线）。
 */
@RestController
public class TaskController {

  private final cn.agentplatform.engine.application.Tasks tasks;
  private final cn.agentplatform.engine.application.Plans plans;
  private final cn.agentplatform.engine.application.TaskReconciliation reconciliation;

  public TaskController(cn.agentplatform.engine.application.Tasks tasks,
          cn.agentplatform.engine.application.Plans plans,
          cn.agentplatform.engine.application.TaskReconciliation reconciliation) {
    this.tasks = tasks;
    this.plans = plans;
    this.reconciliation = reconciliation;
  }

  private cn.agentplatform.engine.application.PlannedExecution plannedExecution;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void plannedExecution(cn.agentplatform.engine.application.PlannedExecution value) {
    this.plannedExecution = value;
  }
  private PortalOwnedTaskAccess portalTasks;
  private PortalRuntimeAccess runtime;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void portalTasks(PortalOwnedTaskAccess access) {
    this.portalTasks = access;
  }

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void runtime(PortalRuntimeAccess access) {
    this.runtime = access;
  }

  private PortalOwnedTaskAccess.Access ownedAccess(String taskId, Actor actor) {
    var current = PortalTaskRoutes.current(taskId);
    if (current == null) return new PortalOwnedTaskAccess.Access(tasks.resolveTaskId(taskId, actor), false, true, true);
    if (portalTasks == null || !current.actor().equals(actor))
      throw new PlatformException(403, "TASK_OWNER_DENIED", "无法验证任务归属");
    return portalTasks.authorize(taskId, current);
  }

  /** {taskId} 业务号→内部 id 解析（R-9⑤；形状解析归 Tasks，归属核验仍在 ownedTask）。 */
  private long resolve(String taskId, Actor actor) {
    return ownedAccess(taskId, actor).id();
  }

  private long resolveRead(String taskId, Actor actor) {
    var scope = IntegrationRuntimeRoutes.currentTaskScope(taskId);
    return scope == null ? resolve(taskId, actor) : tasks.resolveIntegrationTask(taskId, actor, scope);
  }

  /** POST /v1/apps/{code}/tasks：受理（mode 必填；requestId 幂等；TASK_INTERNAL 根会话）。 */
  @PostMapping("/v1/apps/{code}/tasks")
  public Object create(
          @PathVariable("code") String code, @RequestBody JsonNode req) {
    var actor = Actor.current();
    var scope = IntegrationRuntimeRoutes.currentStartScope(code);
    if (req.has("plannedExecutionTaskId")) {
      if (scope != null || !cn.agentplatform.common.authority.PortalRuntimeRoutes.currentTaskStartMatches(code, actor))
        throw new PlatformException(403, "TASK_OWNER_DENIED", "准备计划步骤需要本人应用发布授权");
      if (req.size() != 1 || !req.path("plannedExecutionTaskId").asText().matches("task-[a-f0-9]{20}"))
        throw new PlatformException(400, "TASK_REQUEST_INVALID", "执行任务号不合法");
      if (plannedExecution == null) throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "计划执行服务暂不可用");
      plannedExecution.prepare(code, req.path("plannedExecutionTaskId").asText(), actor);
      return ApiResponse.ok(java.util.Map.of("executionTaskId", req.path("plannedExecutionTaskId").asText()));
    }
    return ApiResponse.ok(scope == null ? tasks.create(code, req, actor)
            : tasks.createIntegration(code, req, actor, scope));
  }

  @GetMapping("/v1/apps/{code}/tasks")
  public Object listForApp(
          @PathVariable("code") String code,
          @RequestParam(value = "state", required = false) String state,
          @RequestParam(value = "page", required = false) String page,
          @RequestParam(value = "pageSize", required = false) String pageSize) {
    return ApiResponse.ok(tasks.list(state, code, null, null, null, page, pageSize, Actor.current()));
  }

  /**
   * B4-1（台账 §7.5）：GET /v1/tasks 任务列表（接口稿 §5.7）——state/appCode/from/to/principalId
   * 过滤+分页；confirmableBy=me 时切换为确认中心"计划确认"投影（以修订为单位，仅无有效凭据
   * 修订，照 §5.7 形状）。角色范围过滤先于分页（Tasks.list/confirmableRevisions javadoc）。
   */
  @GetMapping("/v1/tasks")
  public Object list(
          @RequestParam(value = "state", required = false) String state,
          @RequestParam(value = "appCode", required = false) String appCode,
          @RequestParam(value = "from", required = false) String from,
          @RequestParam(value = "to", required = false) String to,
          @RequestParam(value = "principalId", required = false) String principalId,
          @RequestParam(value = "page", required = false) String page,
          @RequestParam(value = "pageSize", required = false) String pageSize,
          @RequestParam(value = "confirmableBy", required = false) String confirmableBy) {
    Actor actor = Actor.current();
    var grant = runtime == null ? null : runtime.current();
    if (grant != null && (grant.view().empty() || appCode != null && !appCode.isBlank())) {
      grant.requireView(appCode);
    }
    if (confirmableBy != null && !confirmableBy.isBlank()) {
      if (!"me".equals(confirmableBy))
        throw new cn.agentplatform.common.PlatformException(
                400, "TASK_CONFIRMABLE_INVALID", "confirmableBy 仅支持 me");
      return ApiResponse.ok(
              java.util.Map.of(
                      "items", grant == null ? tasks.confirmableRevisions(appCode, actor)
                              : tasks.confirmableRevisions(appCode, actor, grant.view(),
                                      grant.scope(java.util.Set.of("ADMIN", "APPROVER"))),
                      "appCode", appCode == null ? "" : appCode));
    }
    return ApiResponse.ok(grant == null ? tasks.list(state, appCode, from, to, principalId, page, pageSize, actor)
            : tasks.list(state, appCode, from, to, principalId, page, pageSize, actor,
                    grant.view(), grant.scope(java.util.Set.of("ADMIN"))));
  }

  /** GET /v1/tasks/{taskId}：详情（服务端计算 availableActions + recovery 角色投影）。 */
  @GetMapping("/v1/tasks/{taskId}")
  public Object detail(@PathVariable("taskId") String taskId) {
    Actor actor = Actor.current();
    var scope = IntegrationRuntimeRoutes.currentTaskScope(taskId);
    if (scope != null) return ApiResponse.ok(tasks.integrationDetail(taskId, actor, scope));
    var access = ownedAccess(taskId, actor);
    var detail = tasks.detail(access.id(), actor);
    if ("PLAN".equals(detail.get("purpose"))) {
      plans.latestRevision(access.id(), actor).ifPresent(revision -> detail.put("plan", permittedRevision(revision, access)));
    }
    return ApiResponse.ok(detail);
  }

  /** GET /v1/tasks/{taskId}/events?afterSeq=：事件增量（排他游标，不 +1）。 */
  @GetMapping("/v1/tasks/{taskId}/events")
  public Object events(
          @PathVariable("taskId") String taskId,
          @RequestParam(value = "afterSeq", defaultValue = "0") long afterSeq,
          @RequestParam(value = "limit", defaultValue = "200") int limit) {
    Actor actor = Actor.current();
    return ApiResponse.ok(tasks.events(resolveRead(taskId, actor), afterSeq, limit, actor));
  }

  /** T2-11（接口稿 §7）：任务事件 SSE——Last-Event-ID 排他续读，15s :ping，断开不取消任务。 */
  @GetMapping("/v1/tasks/{taskId}/events/stream")
  public org.springframework.web.servlet.mvc.method.annotation.SseEmitter stream(
          @PathVariable("taskId") String taskId,
          @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
          @RequestParam(value = "Last-Event-ID", required = false) String lastEventIdParam) {
    Actor actor = Actor.current();
    return tasks.eventStream(resolve(taskId, actor), lastEventId, lastEventIdParam, actor);
  }

  /** POST /v1/tasks/{taskId}/cancel：取消（终态幂等）。 */
  @PostMapping("/v1/tasks/{taskId}/cancel")
  public Object cancel(@PathVariable("taskId") String taskId, @RequestBody(required = false) JsonNode req) {
    Actor actor = Actor.current();
    var scope = IntegrationRuntimeRoutes.currentTaskScope(taskId);
    if (scope != null) return ApiResponse.ok(tasks.cancelIntegration(taskId, req, actor, scope));
    return ApiResponse.ok(tasks.cancel(resolve(taskId, actor), req, actor));
  }

  /** POST /v1/tasks/{taskId}/resume：恢复（写 TASK_RESUMED；终态无恢复）。 */
  @PostMapping("/v1/tasks/{taskId}/resume")
  public Object resume(@PathVariable("taskId") String taskId, @RequestBody(required = false) JsonNode req) {
    Actor actor = Actor.current();
    return ApiResponse.ok(tasks.resume(resolve(taskId, actor), req, actor));
  }
  /** POST /v1/tasks/{taskId}/steps/{stepId}/calls/{callId}/reconcile：对账处置提交（T2-12）。 */
  @PostMapping("/v1/tasks/{taskId}/steps/{stepId}/calls/{callId}/reconcile")
  public Object reconcile(
          @PathVariable("taskId") String taskId,
          @PathVariable("stepId") String stepId,
          @PathVariable("callId") String callId,
          @RequestBody JsonNode req) {
    Actor actor = Actor.current();
    return ApiResponse.ok(reconciliation.reconcile(resolve(taskId, actor), stepId, callId, req, actor));
  }

  /** GET /v1/tasks/{taskId}/steps/{stepId}/calls：步骤调用列表（锚点定位，接口稿 §5.7）。 */
  @GetMapping("/v1/tasks/{taskId}/steps/{stepId}/calls")
  public Object stepCalls(
          @PathVariable("taskId") String taskId,
          @PathVariable("stepId") String stepId,
          @RequestParam(value = "page", defaultValue = "1") int page,
          @RequestParam(value = "pageSize", defaultValue = "20") int pageSize) {
    Actor actor = Actor.current();
    return ApiResponse.ok(tasks.stepCalls(resolve(taskId, actor), stepId, page, pageSize, actor));
  }

  // T2-3：计划 API——修订追加/确认/execute/修订读（主方案 §5.6 三要素；Plans 服务）。
  @GetMapping("/v1/tasks/{taskId}/plans")
  public Object listPlans(@PathVariable String taskId,
          @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
    var actor = Actor.current();
    return ApiResponse.ok(plans.list(ownedAccess(taskId, actor).id(), page, pageSize, actor));
  }

  /** POST /v1/tasks/{taskId}/plans：追加计划修订（baseRevision CAS）。 */
  @PostMapping("/v1/tasks/{taskId}/plans")
  public Object appendPlan(@PathVariable("taskId") String taskId, @RequestBody JsonNode req) {
    Actor actor = Actor.current();
    return ApiResponse.ok(plans.appendRevision(resolve(taskId, actor), req, actor));
  }

  /** GET /v1/tasks/{taskId}/plans/{planId}/revisions/{revision}：修订读（含确认状态投影）。 */
  @GetMapping("/v1/tasks/{taskId}/plans/{planId}/revisions/{revision}")
  public Object planRevision(
          @PathVariable("taskId") String taskId,
          @PathVariable("planId") String planId,
          @PathVariable("revision") int revision) {
    Actor actor = Actor.current();
    var access = ownedAccess(taskId, actor);
    return ApiResponse.ok(permittedRevision(plans.revisionDetail(access.id(), planId, revision, actor), access));
  }

  private static java.util.Map<String, Object> permittedRevision(
          java.util.Map<String, Object> revision, PortalOwnedTaskAccess.Access access) {
    var detail = new java.util.LinkedHashMap<>(revision);
    detail.computeIfPresent("canConfirm", (key, value) -> Boolean.TRUE.equals(value) && access.canConfirm());
    detail.computeIfPresent("canExecute", (key, value) -> Boolean.TRUE.equals(value) && access.canExecute());
    detail.put("operationReasonRequired", access.reasonRequired());
    return detail;
  }

  /** POST .../plans/{planId}/revisions/{revision}/confirm：计划版本级确认。 */
  @PostMapping("/v1/tasks/{taskId}/plans/{planId}/revisions/{revision}/confirm")
  public Object confirmPlan(
          @PathVariable("taskId") String taskId,
          @PathVariable("planId") String planId,
          @PathVariable("revision") int revision,
          @RequestBody JsonNode req) {
    Actor actor = Actor.current();
    return ApiResponse.ok(plans.confirm(resolve(taskId, actor), planId, revision, req, actor));
  }

  /** POST /v1/tasks/{taskId}/execute：选定计划执行（五项受理校验）。 */
  @PostMapping("/v1/tasks/{taskId}/execute")
  public Object executePlan(@PathVariable("taskId") String taskId, @RequestBody JsonNode req) {
    Actor actor = Actor.current();
    var access = ownedAccess(taskId, actor);
    if (PortalTaskRoutes.current(taskId) != null && (!req.path("requestId").isTextual()
            || req.path("requestId").asText().isBlank() || req.path("requestId").asText().length() > 128))
      throw new PlatformException(400, "TASK_REQUEST_INVALID", "执行请求需要有效的 requestId");
    String reason = null;
    if (access.reasonRequired()) {
      var value = req.path("operationReason");
      if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > 256
              || value.textValue().chars().anyMatch(Character::isISOControl))
        throw new PlatformException(400, "TASK_OPERATION_REASON_REQUIRED", "请提供 1 至 256 字的操作原因");
      reason = value.textValue().trim();
    }
    return ApiResponse.ok(plans.execute(access.id(), req, actor, reason));
  }

  @PostMapping("/admin/apps/{code}/draft/plan-import")
  public Object planImport(@PathVariable("code") String code, @RequestBody JsonNode req) {
    var result = plans.importToCanvas(code, req, Actor.current());
    if (result.path("rejected").asBoolean())
      return ResponseEntity.unprocessableEntity().body(new ApiResponse<>(
              "PLAN_IMPORT_NOT_CONVERTIBLE", "计划无法转换成可执行的流程图",
              java.util.Map.of("validation", result.path("validation")), cn.agentplatform.common.TraceContextFilter.current()));
    return ApiResponse.ok(result);
  }

  /**
   * T2-15（台账 §7.3）：GET /v1/tasks/{taskId}/result——任务结果读取（SERVICE 四端点白名单之一）。
   * 已提交的单步 AGENT 输出通过 result 返回，附件引用沿用独立交付契约。
   */
  @GetMapping("/v1/tasks/{taskId}/result")
  public Object result(@PathVariable("taskId") String taskId) {
    Actor actor = Actor.current();
    var scope = IntegrationRuntimeRoutes.currentTaskScope(taskId);
    return ApiResponse.ok(scope == null ? tasks.result(resolve(taskId, actor), actor)
            : tasks.integrationResult(taskId, actor, scope));
  }

  @GetMapping(IntegrationRuntimeRoutes.RESULT_FILE_TEMPLATE)
  public ResponseEntity<byte[]> downloadResult(@PathVariable String runId, @PathVariable String artifactId) {
    var actor = Actor.current();
    var scope = IntegrationRuntimeRoutes.currentResultFileScope(runId, artifactId);
    if (scope == null) throw new PlatformException(403, "APP_BINDING_DENIED", "需要有效的集成下载授权");
    var file = tasks.downloadIntegrationResult(runId, artifactId, actor, scope);
    return ResponseEntity.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .contentLength(file.content().length)
            .eTag(file.digest())
            .cacheControl(CacheControl.noStore())
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file.artifactId() + ".json\"")
            .body(file.content());
  }
}
