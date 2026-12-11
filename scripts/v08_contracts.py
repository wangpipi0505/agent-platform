"""SGV-CN 本机技能。以 Spring 控制器、业务 DTO 和演示回读为准，不读取接口文档。"""
import json
from pathlib import Path

BASE = 'http://127.0.0.1:8080'
PREFIX = '/api/v1/space/'
OUT = Path(__file__).resolve().parents[1] / 'docs/evidence/V-08'


def save(name, value):
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT/name).write_text(json.dumps(value, ensure_ascii=False, indent=2)+'\n', encoding='utf8')


def obj(props, required=None):
    return dict(type='object',properties=props,required=list(props) if required is None else required,
                additionalProperties=False)


def array(item, minimum=0):
    return dict(type='array',items=item,**({'minItems':minimum} if minimum else {}))


S = dict(type='string')
I = dict(type='integer')
N = dict(type='number')
ROWS = array(dict(type='object'))
PAGE = dict(pageNumber=dict(type='integer',minimum=1),pageSize=dict(type='integer',minimum=1,maximum=200))
TIME = dict(startTime=S,endTime=S)
OBS = dict(observerSatelliteIds=array(I,1),targetIds=array(I),**TIME)
POS = dict(type='integer',minimum=1)
WINDOW = dict(observerSatelliteIds=array(POS,1),targetIds=array(POS,1),**TIME)
LINK = dict(satelliteIds=array(I,1),
            stations=array(obj(dict(stationId=S,minElevationDeg=N,maxElevationDeg=N),['stationId']),1),
            links=array(obj(dict(satelliteId=I,stationId=S)),1),**TIME)
JOINT = dict(**OBS,observationConstraints=array(obj(dict(satelliteIds=array(I,2),minDurationSec=N)),1))
RESULT = dict(results=ROWS,totalSkippedPairs=I)
STATUS = dict(taskId=S,status=S,completedPairs=I,totalPairs=I)

# 同步规划与提交共用 VisibilityPlanRequest，只有提交建立任务和持久记录。
# 详情 ID 虽绑定 Java Long，出参采用字符串，禁止经 JS Number 中转。
OPS = {
    'targets': ('目标目录','targets/query','POST',PAGE,dict(total=I,targets=ROWS)),
    'history': ('规划任务记录','visibility/task-results','GET',PAGE,dict(total=I,records=ROWS)),
    'status': ('规划任务状态','visibility/tasks/{taskId}','GET',dict(taskId=S),STATUS),
    'detail': ('持久规划记录详情','visibility/task-results/{id}','GET',dict(id=S),dict(id=S,**STATUS)),
    'downlink': ('站星下传窗口','downlink/plan','POST',LINK,dict(satelliteStationWindows=ROWS,totalSkippedLinks=I)),
    'window': ('目录可见窗口','visibility/search','POST',WINDOW,dict(referenceUtc=S,payloadResults=array(dict(type='object'),1))),
    'observe': ('单星或共同观测','visibility/plan','POST',OBS,RESULT),
    'joint': ('双星演示库共同观测','visibility/plan','POST',JOINT,RESULT),
    'submit': ('提交异步规划（须确认）','visibility/tasks','POST',OBS,dict(taskId=S)),
}


def contract(key):
    title,path,method,fields,output = OPS[key]
    mapping = dict(path=[],query=[],body='')
    if method=='POST':
        props = dict(body=obj(fields))
        mapping['body']='body'
    else:
        props = dict(fields)
        mapping['path' if '{' in path else 'query']=list(fields)
    required = list(props)
    write = key=='submit'
    execution = dict(readonly=not write,sideEffect=write,idempotent=not write,cancellable=False)
    if write:
        props['intent'] = S
        mapping['query'] = ['intent']
        execution.update(confirmRoles=['ADMIN'],approval=dict(mode='SINGLE_STEP',businessIntentInput='intent'))
    base = 'http://127.0.0.1:8081' if key=='joint' else BASE
    return dict(code='sgv-'+key,name='可见窗口·'+title,kind='TOOL',category='space',
                description=title+'。仅限本机演示目录，时间使用 UTC。',type='HTTP',
                endpoint=base+PREFIX+path,httpMethod=method,httpMapping=mapping,
                execution=execution,guard=dict(roles=['SGV_DEMO'],attributes=dict(region=[])),
                authScheme='NONE',inputSchema=obj(props,required),
                outputSchema=dict(type='object',properties=output,required=list(output)),timeoutMs=60000)
