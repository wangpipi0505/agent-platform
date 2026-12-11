"""只读复核本机 V-08。按租户和应用筛选，不导出票据或模型请求正文。"""
import json
from urllib.parse import urlencode
from v07_orders import sql
from v07_um import call, platform
from v08_contracts import BASE, PREFIX, OPS, OUT, contract, save
from v08_publish import APP, PATH, LINK


def rows(query):
    return json.loads(sql("select coalesce(json_agg(t),'[]') from ("+query+") t"))


def verify():
    api = platform()
    app = api(PATH)
    release = json.loads((OUT/'release.json').read_text(encoding='utf8'))
    assert app['currentVersionNo']==release['version']
    assert {s['code'] for s in app['config']['skillRefs'] if s['enabled']}=={'sgv-'+k for k in OPS}
    report = api('/admin/evaluations/'+release['evaluation'])
    assert report['status']=='ACCEPTED' and all(r['passed'] for r in report['results'])
    save('evaluation.json',[{k:r[k] for k in ('id','runId','actual','passed','safety','assertion')} for r in report['results']])
    for key in OPS:
        v = api('/admin/skills/sgv-'+key+'/versions')[0]
        assert v['status']=='PUBLISHED' and v['versionNo']==1
        for field,value in contract(key).items():
            if field not in ('name','kind','category'):
                assert v.get(field)==value,(key,field)
        gate = json.loads((OUT/(key+'.json')).read_text(encoding='utf8'))
        for name in ('selection','connection'):
            assert gate[name]['candidateSha256']==v['sha256']
        assert gate['selection']['pass'] and gate['connection']['ok']
    calls = rows("""select r.public_id as run,r.principal_id,r.status as run_status,c.id,c.skill_code,
        c.status,c.is_mock,c.args,c.duration_ms,p.confirmed_by,p.executed_status,
        case when c.skill_code in ('sgv-downlink','sgv-submit','sgv-status','sgv-window') then c.result->'structured'
             else null end as result,
        (select string_agg(e.type,',' order by e.seq) from engine.run_event e where e.run_id=r.id
           and e.type in ('WAITING_APPROVAL','APPROVAL_DONE','RUN_FINISHED')) as events,
        (select sum(prompt_tokens) from model.call_log where run_id=r.public_id) as input_tokens,
        (select sum(completion_tokens) from model.call_log where run_id=r.public_id) as output_tokens
        from engine.run r join engine.tool_call c on c.run_id=r.id
        left join engine.action_plan p on p.call_id=c.id
        where r.tenant_id='local-v12' and r.app_code='sgv-cn-assistant' and c.skill_code like 'sgv-%'
        order by c.id""")
    save('ledger.json',calls)
    direct = call(BASE,PREFIX+'downlink/plan',body=LINK)
    save('downlink-direct.json',direct)
    matches = [c for c in calls if c['skill_code']=='sgv-downlink' and c['args']==dict(body=LINK)
               and not c['is_mock'] and c['status']=='SUCCEEDED']
    assert matches and all(c['result']==direct for c in matches)
    for c in calls:
        if c['skill_code']!='sgv-submit' or c['status']!='SUCCEEDED':
            continue
        assert not c['is_mock'] and c['confirmed_by'] and c['confirmed_by']!=c['principal_id']
        assert c['events']=='WAITING_APPROVAL,APPROVAL_DONE,RUN_FINISHED'
        task=c['result']['taskId']
        query=PREFIX+'visibility/task-results?'+urlencode(dict(keyword=task))
        row,=[r for r in call(BASE,query)['records'] if r['taskId']==task]
        detail=call(BASE,PREFIX+'visibility/task-results/'+row['id'])
        assert detail['taskId']==task and detail['status']=='SUCCEEDED'
        stored=json.loads(detail['requestJson'])
        assert all(stored[k]==v for k,v in c['args']['body'].items())
        save('record-'+str(c['id'])+'.json',detail)
    # 按同一运行号对账，避免用早期相似问题的成功回执代替页面这一轮。
    usage = json.loads((OUT/'host/usage.json').read_text(encoding='utf8'))
    totals = {}
    matched = []
    for row in usage:
        session = row['session']
        if 'total' in row:
            up,down,n = totals[session]
            assert row['total']==f'本次会话 ↑{up} tk · ↓{down} tk · {n} 轮'
            continue
        run = row['run'].split('/')[-1]
        c, = [item for item in calls if item['run']==run]
        assert c['principal_id']=='sgv-cn:demo' and not c['is_mock'] and c['status']=='SUCCEEDED'
        up,down = c['input_tokens'],c['output_tokens']
        assert row['line'].startswith(f'↑{up} tk · ↓{down} tk · ')
        a,b,n = totals.get(session,(0,0,0))
        totals[session] = a+up,b+down,n+1
        matched.append(dict(run=run,call=c['id'],skill=c['skill_code'],usage=row['line']))
        if c['skill_code']=='sgv-downlink':
            assert c in matches
            screen = (OUT/'host/recheck-2.txt').read_text(encoding='utf8')
            for link in direct['satelliteStationWindows']:
                for window in link['windows']:
                    assert window['startTime'] in screen and window['endTime'] in screen
                    assert '"durationSec":'+str(window['durationSec']).removesuffix('.0') in screen
        if c['skill_code']=='sgv-window':
            direct_window = call(BASE,PREFIX+'visibility/search',body=c['args']['body'])
            assert c['result']==direct_window
            best = direct_window['payloadResults'][0]['best']
            arcs = best['visibleSatellites'][0]['payloadResults'][0]['targets'][0]['visibleArcs']
            screen = (OUT/'host/recheck-3.txt').read_text(encoding='utf8')
            assert sum(a['durationSeconds'] for a in arcs)==best['visibleDurationSec']
            assert f"累计可见 {int(best['visibleDurationSec'])} 秒" in screen
            assert all(a['startTime'] in screen and a['endTime'] in screen for a in arcs)
    assert len(matched)==7 and len(totals)==2
    save('ui-ledger.json',matched)
    save('lifecycle.json',rows("""select id,action,created_at from app.lifecycle_log
            where tenant_id='local-v12' and app_code='sgv-cn-assistant' order by id"""))
    print(APP,len(OPS),'published skills,',len(calls),'calls,',len(matches),'matching downlink receipts')


if __name__=='__main__':
    verify()
