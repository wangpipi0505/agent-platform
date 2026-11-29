set -eu
cd /home/agent-platform/r22-candidates/cand-20261130-a8f10770/formal-a
prefix=agent-platform-s4-a8f10770
suite=../../cand-20261127-489b5a17/r51-suite
test ! -e r52-observe
mkdir -m 700 r52-observe
cp -r "$suite"/lib "$suite"/scenarios "$suite"/run-iam.mjs r52-observe/
python3 - <<'PY'
from pathlib import Path
p=Path('r52-observe/lib/harness.mjs')
s=p.read_text()
i=s.index('return { status: r.status, code: envelope.code')
s=s[:i]+'''if (url.includes('/confirm') || r.status===503) console.log(JSON.stringify({at:new Date().toISOString(),caseUrl:url.split('?')[0],http:r.status,code:envelope.code,traceId:envelope.traceId}));\n  '''+s[i:]
p.write_text(s)
PY
docker run --rm --network "container:$prefix-pg" -e E2E_GATEWAY=http://127.0.0.1:18090 -e E2E_ENGINE=http://127.0.0.1:18090 -v "$PWD/r52-observe:/suite:ro" -v "$PWD:/result" -w /result node:22-bookworm-slim node /suite/run-iam.mjs
