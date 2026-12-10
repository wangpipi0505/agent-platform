"""V-07 local-only UM directory skills. Python 3 + cryptography. No credential is printed."""
import argparse, datetime, hashlib, json, os, time, uuid
from pathlib import Path
from urllib.request import Request, build_opener, HTTPRedirectHandler, ProxyHandler
from urllib.error import HTTPError
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

ROOT = Path(__file__).resolve().parents[1]
STATE = ROOT / '.local/v07-um.json'
UM = 'http://127.0.0.1:18070'
AP = 'http://127.0.0.1:18080'
TOOLS = {
    'approvals': ('approverA', '审批待办', ['现在有多少待审批的新用户？', '查询审批待办']),
    'users': ('operatorA', '用户目录', ['当前有多少用户？', '查看用户列表']),
    'keys': ('admin', '接入密钥目录', ['查看接入密钥', '查询密钥列表']),
}

class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None

def call(base, path, headers=None, body=None, method=None):
    payload = None if body is None else json.dumps(body).encode()
    req = Request(base + path, payload, {'Content-Type': 'application/json', **(headers or {})}, method=method)
    try:
        with build_opener(ProxyHandler({}), NoRedirect).open(req, timeout=120) as response:
            return json.load(response)
    except HTTPError as error:
        try:
            return json.load(error)
        except ValueError:
            raise RuntimeError((path, error.code)) from None

def checked(result, path):
    if result.get('code') not in ('OK', 200, 0):
        raise RuntimeError((path, result.get('code'), str(result.get('message', ''))[:120]))
    return result.get('data')

def platform():
    login = checked(call(AP, '/auth/dev-token', body={}), 'dev-token')
    if login['user']['tenantId'] != 'local-v12': raise RuntimeError('wrong tenant')
    def api(path, body=None, method=None):
        return checked(call(AP, path, {'Authorization': 'Bearer ' + login['accessToken']}, body, method), path)
    return api

def vault(value):
    env = dict(line.split('=', 1) for line in (ROOT / '.env').read_text(encoding='utf8').splitlines()
               if '=' in line and not line.startswith('#'))
    master = env['AGENT_MASTER_KEY']
    if len(master) < 32:
        raise RuntimeError('invalid local vault configuration')
    nonce = os.urandom(12)
    key = AESGCM(hashlib.sha256(master.encode()).digest())
    record = json.dumps(dict(tenantId='local-v12', value=value)).encode()
    ident = str(uuid.uuid4())
    with (Path(env['AGENT_SECRET_DIR']) / (ident + '.secret')).open('xb') as target:
        target.write(nonce + key.encrypt(nonce, record, None))
    return 'vault:' + ident

def provision(name):
    state = json.loads(STATE.read_text()) if STATE.exists() else {}
    if name in state:
        return state[name]['ref']
    headers = {'X-API-Key': os.environ['UM_ISSUER_KEY']}
    expires = (datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(hours=24)).isoformat()
    if '/system/assistant/' + name not in call(UM, '/v3/api-docs').get('paths', {}):
        raise RuntimeError('install the UM projection and issuance audit fix before provisioning')
    user = TOOLS[name][0]
    result = checked(call(UM, '/system/apikeys', headers,
                          dict(userName=user, expiresAt=expires, remark='V07 local ' + name)), 'issue')
    try:
        key = result['apiKey']
        data = call(UM, '/system/assistant/' + name, {'X-API-Key': key})
        checked(data, name)
        if set(data) != {'code', 'total', 'rows'} or any(set(row) != {'id', 'status'} for row in data['rows']):
            raise RuntimeError('unexpected directory fields')
        state[name] = dict(ref=vault(key), keyId=result['id'], expires=expires)
        STATE.parent.mkdir(exist_ok=True)
        STATE.write_text(json.dumps(state))
        print(name, 'keyId', result['id'], 'total', data['total'], flush=True)
    except Exception:
        checked(call(UM, '/system/apikeys/' + str(result['id']) + '/revoke', headers, {}, 'PUT'), 'revoke')
        raise
    return state[name]['ref']

def contract(name, ref):
    user, title, _ = TOOLS[name]
    row = dict(type='object', required=['id','status'], additionalProperties=False,
               properties=dict(id=dict(type='integer'), status=dict(type='string')))
    output = dict(type='object', required=['code','total','rows'], additionalProperties=False,
                  properties=dict(code=dict(type='integer',enum=[200]), total=dict(type='integer',minimum=0),
                                  rows=dict(type='array',items=row,maxItems=20)))
    return dict(code='um-list-' + name, name='用户管理·' + title, kind='TOOL', category='user-management',
                description=f'查询 UM {user} 可见的{title}。total 是总数，rows 只列前 20 条编号和状态。',
                type='HTTP', endpoint=UM + '/system/assistant/' + name, httpMethod='GET',
                execution=dict(readonly=True,sideEffect=False,idempotent=True,cancellable=False),
                guard=dict(roles=['UM_ADMIN'],attributes=dict(region=[])), authRef=ref,authScheme='API_KEY',
                inputSchema=dict(type='object',properties={},required=[]),outputSchema=output,timeoutMs=30000)

def register(api, name):
    code = 'um-list-' + name
    path = '/admin/skills/' + code
    if not any(x['code'] == code for x in api('/admin/skills')):
        api('/admin/skills', contract(name, provision(name)))
    versions = api(path + '/versions')
    expected = contract(name, '')
    if any(versions[0].get(k) != expected[k] for k in ('guard','endpoint','httpMethod','authScheme')):
        raise RuntimeError('review existing skill before changing its contract')
    version = versions[0]['versionNo']
    if versions[0]['status'] == 'PUBLISHED':
        return version
    if version not in (1,2) or not STATE.exists() or name not in json.loads(STATE.read_text()):
        raise RuntimeError('review existing draft before publishing')
    draft = path + '/drafts/' + str(version)
    check = draft + '/connection-test'
    report = api(check, dict(requestId=str(uuid.uuid4()),inputs={}))
    run = report['runId']
    print(code, 'connection', run, flush=True)
    call_id = report.get('controlledCallId')
    for _ in range(30):
        if report.get('ok'):
            break
        time.sleep(1)
        status = api('/admin/runs/' + run)
        if status.get('status') in ('FAILED','CANCELED','CANCELLED'):
            raise RuntimeError((run,status.get('status'),status.get('errorCode')))
        call_id = call_id or status.get('controlledCallId') or status.get('callId')
        if call_id:
            report = api(check, dict(requestId=str(uuid.uuid4()),controlledCallId=call_id))
    if not report.get('ok'):
        raise RuntimeError((run,report.get('action')))
    cases = [dict(question=q,expectSelected=code) for q in TOOLS[name][2]]
    result = api(draft + '/acceptance',dict(modelEntryId=4,cases=cases))
    if not result.get('pass'):
        raise RuntimeError((code,'selection failed'))
    api(draft + '/publish',{})
    print(code, 'PUBLISHED', version, 'call', call_id, flush=True)
    return version

if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('name', choices=TOOLS)
    args = parser.parse_args()
    register(platform(), args.name)
