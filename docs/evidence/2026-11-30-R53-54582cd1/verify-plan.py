"""使用归档的 E2 原始回执离线复核步骤、依赖、代次及 SHA-256。"""

import hashlib
import json
from pathlib import Path


ROOT = Path(__file__).resolve().parent


def load_records(filename):
    text = (ROOT / filename).read_text(encoding="utf-8")
    return [json.loads(line) for line in text.splitlines() if line.startswith("{")]


def digest(value):
    encoded = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(encoded.encode("utf-8")).hexdigest()


def only(records, key):
    matches = [record for record in records if key in record]
    assert len(matches) == 1, (key, len(matches))
    return matches[0]


def verify_success(filename, dependencies, expected_calls):
    records = load_records(filename)
    steps = {record["step"]: record for record in records if "dispatch" in record}
    assert set(steps) == set(dependencies) == set(expected_calls)
    events = [record for record in records if "seq" in record]
    assert [event["seq"] for event in events] == list(range(1, len(events) + 1))
    assert events[-1]["type"] == "TASK_FINISHED" and events[-1]["state"] == "SUCCEEDED"
    starts = {}
    finishes = {}
    manifest = []
    for step_id, step in sorted(steps.items()):
        assert step["state"] == step["runState"] == "SUCCEEDED", step_id
        assert step["dispatch"] == "DONE" and step["generation"] == 1, step_id
        assert step["modelCalls"] == expected_calls[step_id], step_id
        assert step["ref"] == "pg:run/" + step["run"] + "/output", step_id
        step_events = [event for event in events if event["step"] == step_id]
        assert [event["type"] for event in step_events] == ["STEP_STARTED", "STEP_FINISHED"]
        starts[step_id], finishes[step_id] = [event["seq"] for event in step_events]
        manifest.append({"step_id": step_id, "committed_result_ref": step["ref"], "result_digest": step["digest"]})
    for step_id, predecessors in dependencies.items():
        assert all(finishes[predecessor] < starts[step_id] for predecessor in predecessors), step_id

    receipt = only(records, "receipts")
    assert receipt["receipts"] == 1 and receipt["receiptMatches"] is True
    assert receipt["parentState"] == receipt["childState"] == "SUCCEEDED"
    assert digest(manifest) == receipt["digest"]
    replay = only(records, "sameChild")
    assert replay["sameChild"] is True and replay["replays"] == 3
    admitted = only(records, "pinned")
    assert admitted["pinned"] is True
    if "firstWave" in records[0]:
        assert records[0]["firstWave"] == [admitted["child"]] * 3
        results = [item for item in records if "resultFor" in item]
        assert {item["resultFor"] for item in results} == {admitted["child"], admitted["parent"]}
        for result in results:
            assert {s["id"] for s in result["steps"]} == set(steps)
            for output in result["steps"]:
                assert digest(output["output"]) == steps[output["id"]]["digest"]
    print(f"{filename}  {len(steps)} steps  {sum(expected_calls.values())} model calls  1 receipt  {receipt['digest']}")


if __name__ == "__main__":
    model_graph = {"root": [], "left": ["root"], "right": ["root"], "join": ["left", "right"]}
    verify_success("r53-e2.txt", model_graph, dict.fromkeys(model_graph, 1))
    mixed_graph = {"guard": [], "assistant": ["guard"], "producer": ["guard"], "done": ["assistant", "producer"]}
    verify_success("mixed-third.txt", mixed_graph, {"guard": 0, "assistant": 1, "producer": 1, "done": 0})
    verify_success("pure-flow-execute.txt", {"guard": [], "flow": ["guard"]}, {"guard": 0, "flow": 0})

    failed = load_records("skill-published.txt")
    step = only(failed, "dispatch")
    receipt = only(failed, "receipts")
    assert step["state"] == "FAILED" and step["generation"] == 0 and step["run"] is None
    assert receipt["error"] == step["reason"] == "PLAN_SKILL_UNAVAILABLE"
    assert receipt["receipts"] == 1 and receipt["parentState"] == receipt["childState"] == "FAILED"
    assert only(failed, "sameChild")["sameChild"] is True
    print("skill-published.txt  declined before dispatch  0 runs  1 failure receipt")
