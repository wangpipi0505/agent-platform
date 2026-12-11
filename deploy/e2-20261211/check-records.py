"""在 E2 内比对旧库的每条持久记录。输出只有计数，发布快照只比较摘要。"""
import subprocess
import sys

source = "agent_platform_dev_v12"
target = sys.argv[1]
if target not in {"ap_platform_20261211", "ap_upgrade_trial_20261211"}:
    raise ValueError("未知升级副本")


def records(database, query):
    output = subprocess.check_output([
        "docker", "exec", "ubatch-pg", "sh", "-c",
        'exec psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$1" -Atc "$2"',
        "sh", database, query,
    ])
    return set(output.splitlines())


checks = {
    "applications": "select tenant_id,code,id,current_version_no from app.application",
    "published versions": "select tenant_id,id,app_code,version_no,md5(snapshot::text) from app.app_version",
    "frozen tools": "select tenant_id,id,md5(tools_refs::text) from app.publish_report where tools_refs<>'[]'::jsonb",
    "sessions": "select tenant_id,public_id,app_code from engine.chat_session",
    "skills": "select tenant_id,id,code from skill.skill",
}
for label, query in checks.items():
    old = records(source, query)
    new = records(target, query)
    if old - new:
        raise RuntimeError("{} 有 {} 条记录无法核对".format(label, len(old - new)))
    print("{}: preserved {}, added {}".format(label, len(old), len(new - old)))
