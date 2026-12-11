"""用独立、未发布的只读草稿验证超时。已有执行事实的草稿须保留。"""
import time
import uuid
import argparse
from v07_um import platform
from v08_contracts import contract, save
from v08_publish import LINK


def main():
    api = platform()
    parser = argparse.ArgumentParser()
    parser.add_argument('code', help='复用本机专用超时草稿，避免重复创建有历史引用的记录')
    code = parser.parse_args().code
    if not code.startswith('v08-timeout-') or not code.replace('-', '').isalnum():
        raise ValueError('非专用草稿')
    path = '/admin/skills/'+code
    draft, = api(path+'/versions')
    expected = dict(contract('downlink'),code=code,timeoutMs=100)
    if draft['status']!='DRAFT' or any(draft.get(k)!=v for k,v in expected.items()
                                       if k not in ('name','kind','category')):
        raise ValueError('草稿契约已变化')
    evidence = dict(code=code,timeoutMs=100,probes=[])
    try:
        for end in ('2026-07-08T10:00:00Z','2026-07-01T10:01:00Z'):
            start = time.monotonic()
            response = api(path+'/drafts/1/connection-test',dict(requestId=str(uuid.uuid4()),
                inputs=dict(body=dict(LINK,endTime=end))))
            run = response['runId']
            while time.monotonic()-start<30:
                r = api('/admin/runs/'+run)
                if r['status'] in ('SUCCEEDED','FAILED','CANCELLED','UNKNOWN'):
                    break
                time.sleep(.25)
            else:
                raise TimeoutError(run)
            evidence['probes'].append(dict(end=end,run=run,status=r['status'],error=r.get('error'),
                call=r.get('controlledCallId'),elapsedMs=round((time.monotonic()-start)*1000)))
    finally:
        save('timeout-repeat.json',evidence)
    assert [p['status'] for p in evidence['probes']]==['FAILED','SUCCEEDED'],evidence


if __name__=='__main__':
    main()
