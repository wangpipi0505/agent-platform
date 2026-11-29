from pathlib import Path
import json
from collections import Counter
from itertools import zip_longest
here=Path(__file__).resolve().parent
baseline=here.parent/'2026-11-27-R-51'/'m5-3-e2e-report.json'
now=json.loads((here/'m5-3-e2e-report.json').read_text(encoding='utf-8'))
old=json.loads(baseline.read_text(encoding='utf-8'))
def identities(items):
    seen=Counter(); result=[]
    for item in items:
        k=(item['scene'],item['label']);seen[k]+=1
        result.append((*k, seen[k]))
    return result
def diff(name):
    earlier=identities(old[name]);newer=identities(now[name])
    return [{'position':i,'old':a,'new':b} for i,(a,b) in enumerate(zip_longest(earlier,newer),1) if a!=b]
report={'baseline':str(baseline.parent.name),'candidate':now['setup']['revision'],
        'idFields':['scene','label','occurrence'],'orderedIdDiff':diff('records'),'authorizationIdDiff':diff('authorization'),
        'baselineCount':len(old['records']),'actualCount':len(now['records']),'passed':sum(i['ok'] for i in now['records']),
        'sample':{s:sum(i['ok'] for i in now['records'] if i['scene']==s) for s in ['S1','S3','S8']},
        'authorizationPassed':sum(i['ok'] for i in now['authorization']),'authorizationTotal':len(now['authorization']),
        'failures':[i for i in now['records'] if not i['ok']]}
(here/'assertion-diff.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
