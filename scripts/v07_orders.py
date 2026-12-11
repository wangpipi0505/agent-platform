"""V07 test-only writes. Never confirm a run for a pre-existing UM application."""
import contextlib, hashlib, json, os, secrets, subprocess, time, uuid
from v07_um import AP, UM, ROOT, STATE, call, checked, platform

DATA = ROOT / '.local/v07-test-orders.json'
def save(data):
    DATA.write_text(json.dumps(data))

def create(label):
    data = json.loads(DATA.read_text()) if DATA.exists() else {}
    if label not in data:
        username = 'u18-link' if label == 'mapping-approve' else 'v07_' + secrets.token_hex(6)
        headers = {'X-API-Key': os.environ['UM_OPERATOR_KEY']}
        body = dict(userName=username,nickName=username,password=secrets.token_urlsafe(16),
                    deptId=103,roleIds=[],postIds=[],status='1')
        checked(call(UM,'/system/user',headers,body),'create dedicated test account')
        data[label] = dict(username=username)
        save(data)
    record = data[label]
    headers = {'X-API-Key': os.environ['UM_APPROVER_KEY']}
    result = call(UM,'/system/approval/list?tab=all&pageNum=1&pageSize=100',headers)
    checked(result,'read back')
    rows = [r for r in result['rows'] if r['targetUserName']==record['username']]
    if len(rows)!=1 or rows[0]['applyUserName']!='operatorA':
        raise RuntimeError('test approval identity mismatch')
    row = rows[0]
    if record.setdefault('id',row['approvalId']) != row['approvalId']:
        raise RuntimeError('test approval changed')
    # A stale local state file must never authorize a decision for an account that acquired roles.
    detail = call(UM,'/system/user/'+str(row['userId']),{'X-API-Key':os.environ['UM_ISSUER_KEY']})
    user = checked(detail,'verify role-free test account')
    if (not user or user.get('userName') != record['username'] or user.get('deptId') != 103
        or detail.get('roleIds') != [] or detail.get('postIds') != []):
        raise RuntimeError('refusing a non-test account')
    record['status'] = row['status']
    save(data)
    return record

def sql(statement):
    env = dict(line.split('=',1) for line in (ROOT/'.env').read_text(encoding='utf8').splitlines()
               if '=' in line and not line.startswith('#'))
    db = 'agent_platform_u01_e2e'
    psql = ROOT/'.tools/postgresql-16.15/pgsql/bin/psql.exe'
    return subprocess.run([str(psql),'-XAt','-h','127.0.0.1','-p','25432','-U',env['AGENT_DB_USER'],
                           '-d',db,'-v','ON_ERROR_STOP=1'],input=statement,text=True,capture_output=True,
                          env={**os.environ,'PGPASSWORD':env['AGENT_DB_PASSWORD']},check=True).stdout.strip()

@contextlib.contextmanager
def temporary_actor(roles='ADMIN,APPROVER', mapping=False):
    if os.environ.get('V07_LOCAL_TEST') != 'agent_platform_u01_e2e':
        raise RuntimeError('explicit local test database selection required')
    if roles not in ('ADMIN,APPROVER','ADMIN','APPROVER','UM_ADMIN','USER'):
        raise ValueError('invalid test role')
    if mapping and roles != 'USER':
        raise ValueError('mapping test must have USER only')
    user = 'u18-link' if mapping else 'v07test' + secrets.token_hex(7)
    password = secrets.token_urlsafe(32)
    salt = os.urandom(16)
    digest = hashlib.pbkdf2_hmac('sha256',password.encode(),salt,120000).hex()
    sql(f"""insert into gateway.account_mapping(tenant_id,username,principal_id,display_name,roles,
         credential_salt,credential_hash,source,status) values ('local-v12','{user}','{user}','{user}',
         '{roles}','{salt.hex()}','{digest}','LOCAL','ACTIVE');""")
    try:
        login = checked(call(AP,'/auth/login',body=dict(username=user,password=password)),'login')
        yield {'Authorization':'Bearer '+login['accessToken']}
    finally:
        sql(f"update gateway.account_mapping set status='DISABLED',updated_at=now() where tenant_id='local-v12' and username='{user}' and principal_id='{user}';")

def contract(action):
    if action not in ('approve','reject'):
        raise ValueError('unsupported decision')
    title = '批准' if action=='approve' else '拒绝'
    ref = json.loads(STATE.read_text())['approvals']['ref']
    body = dict(type='object',additionalProperties=False,required=['approveOpinion'],
                properties=dict(approveOpinion=dict(type='string',minLength=1,maxLength=200)))
    return dict(code='um-'+action,name='用户管理·'+title+'审批单',kind='TOOL',category='user-management',
                description=title+'指定的新增用户审批单。必须提供审批单编号和审批意见，确认后由 UM 审批账号执行。',
                type='HTTP',endpoint=UM+'/system/approval/'+action+'/{approvalId}',httpMethod='PUT',
                httpMapping=dict(path=['approvalId'],query=['intent'],body='body'),
                execution=dict(readonly=False,sideEffect=True,idempotent=False,cancellable=False,
                               confirmRoles=['ADMIN'],approval=dict(mode='SINGLE_STEP',businessIntentInput='intent')),
                guard=dict(roles=['UM_ADMIN'],attributes=dict(region=[])),authRef=ref,authScheme='API_KEY',
                inputSchema=dict(type='object',properties=dict(intent=dict(type='string'),approvalId=dict(type='integer',minimum=1),body=body),
                                 required=['approvalId','body'],additionalProperties=False),
                outputSchema=dict(type='object',required=['code'],properties=dict(code=dict(type='integer',enum=[200]))),
                timeoutMs=30000)

if __name__ == '__main__':
    api = platform()
    for action in ('approve','reject'):
        body = contract(action)
        if not any(x['code']==body['code'] for x in api('/admin/skills')):
            api('/admin/skills',body)
        path='/admin/skills/'+body['code']
        current=api(path+'/versions')[0]
        if any(current.get(k)!=body[k] for k in ('guard','endpoint','httpMethod','authScheme')):
            raise RuntimeError('review existing decision contract')
        print(body['code'],'registered')
