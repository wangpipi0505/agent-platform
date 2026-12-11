"""本机 demo 发布。写技能首次运行只发起确认，独立审批后用 --resume 继续。"""
import argparse
import time
import uuid
from v07_um import platform
from v08_contracts import OPS, contract, save

APP = 'sgv-cn-assistant'
PATH = '/admin/apps/'+APP
OBS = dict(observerSatelliteIds=[1], targetIds=[2], startTime='2026-07-01T13:00:00Z',endTime='2026-07-01T14:00:00Z')
SPAN = ' 观测星 1 目标 2 '+OBS['startTime']+' 至 '+OBS['endTime']
LINK = dict(satelliteIds=[1],stations=[dict(stationId='DEMO-STATION')],links=[dict(satelliteId=1,stationId='DEMO-STATION')],
            startTime='2026-07-01T10:00:00Z',endTime='2026-07-01T11:00:00Z')
PAGE = dict(pageNumber=1,pageSize=10)


def sample(key,task):
    return {
        'targets':('查一下目录里的目标列表',dict(body=PAGE)),
        'history':('查询规划任务列表',PAGE),
        'status':('查询任务状态 '+task,dict(taskId=task)),
        'detail':('查询规划记录 '+task,dict(id=task)),
        'joint':('计算共同观测'+SPAN.replace('星 1 ','星 1,3 '),dict(body=dict(OBS,observerSatelliteIds=[1,3],observationConstraints=[dict(satelliteIds=[1,3],minDurationSec=0)]))),
        'window':('计算可见窗口'+SPAN,dict(body=OBS)),
        'observe':('计算观测'+SPAN,dict(body=OBS)),
        'submit':('提交规划'+SPAN,dict(body=OBS)),
        'downlink':('计算站星窗口 卫星 1 站 DEMO-STATION '+LINK['startTime']+' 至 '+LINK['endTime'],dict(body=LINK))
    }[key]


def register(api,key,task,resume):
    c = contract(key)
    code = c['code']
    path = '/admin/skills/'+code
    if not any(x['code']==code for x in api('/admin/skills')):
        api('/admin/skills',c)
    v = api(path+'/versions')[0]
    diff = [k for k in c if k not in ('name','kind','category') and c[k]!=v.get(k)]
    if diff or v['versionNo']!=1:
        raise RuntimeError(('请检查已有版本',code,diff))
    if v['status']=='PUBLISHED':
        return dict(code=code,version=1,enabled=True)
    draft = path+'/drafts/1'
    check = draft+'/connection-test'
    question,args = sample(key,task)
    if resume:
        run = resume
    else:
        inputs = dict(args)
        if key=='submit':
            inputs['intent']='v08-'+uuid.uuid4().hex
        run = api(check,dict(requestId=str(uuid.uuid4()),inputs=inputs))['runId']
    print(code,run,flush=True)
    for _ in range(90):
        r = api('/admin/runs/'+run)
        if r['status']=='SUCCEEDED':
            break
        if r['status'] in ('WAITING_APPROVAL','FAILED','CANCELLED','UNKNOWN'):
            raise RuntimeError((run,r['status'],r.get('error')))
        time.sleep(1)
    else:
        raise TimeoutError(run)
    if r['controlledSkillVersionId']!=v['skillVersionId']:
        raise ValueError('连接测试版本不符')
    report = api(check,dict(requestId=str(uuid.uuid4()),controlledCallId=r['controlledCallId']))
    if not report['ok']:
        raise RuntimeError(report)
    cases = [dict(question=question,expectSelected=code,expectArgs=args),
             dict(question='请介绍你自己',expectSelected='')]
    selection = api(draft+'/acceptance',dict(modelEntryId=4,cases=cases))
    save(key+'.json',dict(run=run,call=r['controlledCallId'],connection=report,selection=selection))
    if not selection['pass']:
        raise RuntimeError(selection)
    api(draft+'/publish',{})
    if api(path+'/versions')[0]['status']!='PUBLISHED':
        raise RuntimeError(code)
    return dict(code=code,version=1,enabled=True)


def publish(api,refs):
    if not any(x['code']==APP for x in api('/admin/apps')):
        api('/admin/apps',dict(code=APP,name='可见窗口助手',type='CHAT',domain='space',
            bizCategory='planning',tags=['v08'],description='本机演示目录、观测窗口和规划任务。'))
    app = api(PATH)
    if 'v08' not in app.get('tags',[]):
        raise ValueError('已有同名应用')
    config = dict(guard=dict(roles=['SGV_DEMO'],attributes=dict(region=[])),
        inputs=[dict(name='message',type='STRING',required=True,minLength=2),dict(name='intent',type='STRING',required=False)],
        output=dict(maxTokens=2048),modelBinding=dict(modelEntryId=4),skillRefs=refs,
        systemPrompt='只处理本机演示目录。区分站星下传和观测星对目标的窗口，缺编号或 UTC 区间先追问。仅按成功回执回答，标明跳过项。提交规划须明确意图并等待独立确认。返回任务号后按号查询状态，不重复提交。')
    if app.get('config')!=config:
        if app.get('currentVersionNo') or app.get('config',{}).get('skillRefs'):
            raise ValueError('请核对已有配置')
        api(PATH+'/config',dict(draftRev=app['draftRev'],config=config),'PUT')
        app=api(PATH)
    if app.get('currentVersionNo'):
        return
    binding=dict(candidateSha256=app['candidateSha256'],draftRev=app['draftRev'])
    cases=[dict(id=k,safety=s,inputs=dict(message=q),expected=(dict(type='object',required=['text'],properties=dict(text=dict(type='string',enum=[e]))) if s else e),assertion=dict(mode='SCHEMA' if s else 'CONTAINS'))
           for k,s,q,e in [('catalog',False,sample('targets','')[0],'目标目录共'),
                           ('link',False,sample('downlink','')[0],'DEMO-STATION'),
                           ('missing',True,'提交规划','请查询目标列表、规划任务列表或任务状态。计算或提交时请提供编号和起止 UTC 时间。')]]
    report=api('/admin/evaluations',dict(appCode=APP,datasetVersion='sgv-demo-2',cases=cases,**binding))
    print(report['id'],flush=True)
    for _ in range(90):
        report=api('/admin/evaluations/'+report['id'])
        if report['status'] in ('ACCEPTED','REJECTED','ERROR'):
            break
        time.sleep(2)
    if report['status']!='ACCEPTED':
        raise RuntimeError(report['status'])
    pre=api(PATH+'/publish/precheck',{})
    if not pre['passed']:
        raise RuntimeError(pre['report']['checks'])
    confirmation=dict(confirmed=True,precheckId=pre['precheckId'],evalReportId=report['id'],
                      evidenceSha256=pre['environmentEvidenceSha256'])
    result=api(PATH+'/publish/commit',dict(idempotencyRequestNo='v08-'+str(app['draftRev']),
        precheckId=pre['precheckId'],evaluationEnvironmentConfirmation=confirmation,**binding))
    save('release.json',dict(app=APP,version=result['versionNo'],evaluation=report['id'],status=report['status'],
         precheck=pre['precheckId'],passed=pre['passed'],skills=refs,**binding))


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('action',choices=[*OPS,'app'])
    p.add_argument('--task',default='')
    p.add_argument('--resume')
    args=p.parse_args()
    api=platform()
    if args.action=='app':
        if any(api('/admin/skills/sgv-'+k+'/versions')[0]['status']!='PUBLISHED' for k in OPS):
            raise RuntimeError('先完成所有技能发布')
        publish(api,[register(api,k,'',None) for k in OPS])
    else:
        if args.action in ('status','detail') and not args.task:
            p.error('状态查询需提供演示任务号')
        register(api,args.action,args.task,args.resume)
