"""Exercise only fresh, role-free V07 test orders via the two distinct local test identities."""
import argparse, os, re, time, uuid
from v07_orders import create, temporary_actor, platform, call, checked, AP, sql

def confirm(api, label, run, intent, opinion):
    record = create(label)
    action = label.split('-')[-1]
    if record['status'] != '0' or not (record['username'].startswith('v07_') or
            (label == 'mapping-approve' and record['username'] == 'u18-link')):
        raise RuntimeError('not a pending V07 test order')
    for _ in range(30):
        rows = [r for r in api('/admin/approvals') if r['runId'] == run and r['status']=='WAITING_APPROVAL']
        if rows:
            break
        time.sleep(1)
    if len(rows)!=1:
        raise RuntimeError(('missing unique approval',run,api('/admin/runs/'+run).get('status')))
    row = rows[0]
    plan = row['parameterSnapshot']['actionPlan']
    args = dict(plan['diff'])
    if (plan['target']!='um-'+action or plan['approvalMode']!='SINGLE_STEP'
        or plan['businessIdempotency']['intent']!=intent or args.pop('intent',intent)!=intent
        or args!={'approvalId':record['id'],'body':{'approveOpinion':opinion}}):
        raise RuntimeError(('review required',run))
    print('verified snapshot',run,record['id'],intent,action,row['callId'],flush=True)
    with temporary_actor() as headers:
        response = call(AP,f"/admin/approvals/{run}/{row['nodeInstanceId']}",headers,
                        dict(requestId=str(uuid.uuid4()),approved=True,snapshotDigest=row['snapshotDigest']))
        checked(response,'approval')
    for _ in range(45):
        # Embedded runs belong to the host principal, so verify their terminal state in the local test ledger.
        if label.startswith('embed-') and re.fullmatch(r'r_[0-9a-f]{32}', run):
            status = dict(status=sql(f"select status from engine.run where tenant_id='local-v12' and app_code='um-assistant' and principal_id='user-mgmt:1' and public_id='{run}'"))
        else:
            status = api('/admin/runs/'+run)
        if status['status'] in ('SUCCEEDED','FAILED','CANCELLED'):
            break
        time.sleep(1)
    after = create(label)
    print('readback',after,status['status'],flush=True)
    if status['status']!='SUCCEEDED' or after['status']!=('1' if action=='approve' else '2'):
        raise RuntimeError((run,status.get('error')))
    return row['callId']

def exercise(action, existing=None, chat=False):
    if os.environ.get('V07_LOCAL_TEST') != 'agent_platform_u01_e2e':
        raise RuntimeError('explicit local test database selection required')
    api=platform()
    label=('chat-' if chat else 'probe-')+action
    record=create(label)
    key=str(record['id'])
    intent='v07-'+('chat-' if chat else 'probe-')+key
    opinion='V07 专用无角色账号测试' if action=='approve' else '材料不齐'
    message=('批准' if action=='approve' else '拒绝')+'审批单 #'+key+'，理由：'+opinion
    path='/admin/skills/um-'+action+'/drafts/1'
    if existing:
        run=existing
    elif chat:
        run=api('/admin/apps/um-assistant/runs',dict(requestId=str(uuid.uuid4()),inputs=dict(message=message,intent=intent)))['runId']
    else:
        inputs=dict(intent=intent,approvalId=record['id'],body=dict(approveOpinion=opinion))
        run=api(path+'/connection-test',dict(requestId=str(uuid.uuid4()),inputs=inputs))['runId']
    print(label,run,flush=True)
    call_id=confirm(api,label,run,intent,opinion)
    if not chat:
        report=api(path+'/connection-test',dict(requestId=str(uuid.uuid4()),controlledCallId=call_id))
        if not report['ok']:
            raise RuntimeError(report.get('action'))
        cases=[dict(question=q,expectSelected='um-'+action) for q in (message,message.replace('#',''))]
        if not api(path+'/acceptance',dict(modelEntryId=4,cases=cases))['pass']:
            raise RuntimeError('selection failed')
        api(path+'/publish',{})
        print(action,'PUBLISHED')

if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('action',choices=['approve','reject'])
    parser.add_argument('--run')
    parser.add_argument('--chat',action='store_true')
    args=parser.parse_args()
    exercise(args.action,args.run,args.chat)
