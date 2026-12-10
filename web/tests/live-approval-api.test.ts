import { expect, it, vi } from "vitest";
import { listPendingHighRiskApprovals, decideHighRiskApproval } from "../shared/api-confirmation";

const api = vi.hoisted(() => vi.fn());
vi.mock("../shared/api", () => ({ useApi: () => api }));

it("loads live approvals and sends the exact displayed digest to the selected node", async () => {
  api.mockResolvedValueOnce([{ runId: "run/1", nodeInstanceId: 17, status: "WAITING_APPROVAL",
    snapshotDigest: "frozen", confirmRoles: ["ADMIN"],
    parameterSnapshot: { actionPlan: { approvalMode: "SINGLE_STEP" } } }]);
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
  expect(api).toHaveBeenCalledTimes(2);
});
