import { beforeEach, expect, it, vi } from "vitest";
import { listPendingHighRiskApprovals, decideHighRiskApproval } from "../shared/api-confirmation";

const api = vi.hoisted(() => vi.fn());
vi.mock("../shared/api", () => ({ useApi: () => api }));
beforeEach(() => api.mockReset());

it("loads live approvals and sends the exact displayed digest to the selected node", async () => {
  api.mockResolvedValueOnce([{ runId: "run/1", nodeInstanceId: 17, status: "WAITING_APPROVAL",
    snapshotDigest: "frozen", confirmRoles: ["ADMIN"],
    parameterSnapshot: { actionPlan: { approvalMode: "SINGLE_STEP" } } }]);
  api.mockResolvedValueOnce([]);
  const [row] = await listPendingHighRiskApprovals();
  expect(api).toHaveBeenCalledWith("/admin/approvals");
  expect(row.nodeId).toBe("17");
  expect(row.parameterSnapshot?.actionPlan?.approvalMode).toBe("SINGLE_STEP");
  api.mockResolvedValueOnce({ status: "RUNNING" });
  await decideHighRiskApproval(row.runId, row.nodeId, "REJECT", row);
  expect(api).toHaveBeenLastCalledWith("/admin/approvals/run%2F1/17", "POST",
    { approved: false, requestId: expect.any(String), snapshotDigest: "frozen" });
  const error = await decideHighRiskApproval(row.runId, row.nodeId, "APPROVE", { ...row, snapshotDigest: "" });
  expect(error).toHaveProperty("error");
  expect(api).toHaveBeenCalledTimes(3);
});

it("keeps app-scoped DOCX review available to IAM reviewers and sends the frozen write digest", async () => {
  api.mockRejectedValueOnce({ status: 403 })
    .mockResolvedValueOnce([{ code: "app-a" }, { code: "app-b" }])
    .mockResolvedValueOnce([{ runId: "r_" + "a".repeat(32), nodeInstanceId: 17, status: "PENDING",
      kind: "DOCUMENT_WRITE", appCode: "app-a", snapshotDigest: "frozen-docx", createdAt: "2026-12-15T09:00:00Z" }])
    .mockRejectedValueOnce({ status: 403 });
  const rows = await listPendingHighRiskApprovals();
  expect(rows).toHaveLength(1);
  expect(rows[0]).toMatchObject({ kind: "DOCUMENT_WRITE", appCode: "app-a", nodeId: "17", nodeName: "文档写入" });
  expect(api).toHaveBeenCalledWith("/admin/confirmation-center/document-writes?appCode=app-b");
  api.mockResolvedValueOnce({ status: "DECISION_RECORDED", approved: true });
  await decideHighRiskApproval(rows[0].runId, rows[0].nodeId, "APPROVE", rows[0]);
  expect(api).toHaveBeenLastCalledWith(`/admin/confirmation-center/document-writes/${rows[0].runId}/17?appCode=app-a`,
    "POST", { approved: true, requestId: expect.any(String), snapshotDigest: "frozen-docx" });
});
