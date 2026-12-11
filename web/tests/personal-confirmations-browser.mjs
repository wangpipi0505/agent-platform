import assert from 'node:assert/strict';
import {mkdir,writeFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
import {resolve} from 'node:path';
import {createServer} from 'vite';
import vue from '@vitejs/plugin-vue';
import {chromium,expect} from '@playwright/test';

const root=fileURLToPath(new URL('../',import.meta.url));
const app='fixed-account-fixture',session='s_'+'1'.repeat(32),run='r_'+'a'.repeat(32);
const report=resolve(root,'../docs/evidence/Assistant-vNext/history-query/personal-counts');
await mkdir(report,{recursive:true});
const server=await createServer({root,configFile:false,plugins:[vue()],define:{'import.meta.env.VITE_BUILD_ASSISTANT_APP_CODE':JSON.stringify(app)},
  cacheDir:resolve(root,'node_modules/.vite-personal-counts'),server:{host:'127.0.0.1',port:0,hmr:false},logLevel:'error'});
await server.listen();
const query='查待办',answer='接入账号可见的待办合计 0 项。';
const events=[{type:'turn/start',data:{turn:1}},{type:'user/message',data:{content:{message:query}}},
  {type:'assistant/message',data:{content:answer,runId:run,confirmationAccountScope:'FIXED_CONNECTION_ACCOUNT'}},
  {type:'turn/end',data:{turn:1,status:'SUCCEEDED',reason:'completed'}}].map((e,i)=>({...e,seq:i+1}));
const snapshot={sessionId:session,versionNo:1,eventWatermark:events.length,turns:[{turn_no:1,run_public_id:run}],
  messages:events.filter(e=>e.type.endsWith('/message')).map(e=>({seq:e.seq,role:e.type.split('/')[0],content:e.data}))};
const data={publishReview:0,highRisk:1,planConfirmation:0,draftMemory:0,total:1};
const result=[];
try {
  for (const channel of ['chrome','msedge']) {
    const browser=await chromium.launch({channel});
    try {
      for(const client of ['admin','standalone']) {
        const page=await browser.newPage();
        const seen=[];
        await page.exposeFunction('desktopIdentity',()=>({accessToken:'viewer-fixture',user:{principalId:'member',tenantId:'test',roles:['ADMIN']}}));
        await page.route(url=>/^\/(?:v1\/|admin\/(?:confirmation-center\/|skills$|runs\/))/.test(url.pathname),async route=>{
          const req=route.request(),path=new URL(req.url()).pathname;
          assert.equal(req.method(),'GET');
          let status=200,value={};
          if(path==='/admin/confirmation-center/counts'){
            assert.equal(req.headers().authorization,'Bearer viewer-fixture');assert.equal(new URL(req.url()).search,'');
            seen.push(req.method());
            if(seen.length===1)status=403;
            else value=seen.length===2?{...data,total:0}:data;
          }else if(path.endsWith('/events/stream'))return route.abort();
          else if(path.endsWith('/sessions'))value={sessions:[{sessionId:session,title:'历史会话'}]};
          else if(path.endsWith('/'+session))value=snapshot;
          else if(path.endsWith('/events'))value={events,nextAfterSeq:events.length,truncated:false};
          else if(path==='/admin/skills')value=[];
          await route.fulfill({status,contentType:'application/json',body:JSON.stringify({code:status===200?'OK':'FORBIDDEN',data:value})}).catch(()=>{});
        });
        await page.goto(server.resolvedUrls.local[0]+'tests/assistant-desktop.html?'+new URLSearchParams({client,session}));
        if (client==='admin') {
          await page.locator('[data-testid=build-assistant-entry]').click();
          await page.locator('.assistant-panel header nav button').nth(1).click();
          await page.getByRole('button',{name:'历史会话',exact:true}).click();
        }
        const section=page.getByRole('region',{name:'我的待办'}),button=section.getByRole('button');
        await expect(button).toBeVisible();assert.equal(seen.length,0);
        await button.click();await expect(section.getByRole('alert')).toContainText('没有查看个人待办的权限');
        assert.equal(await section.locator('dd').count(),0);
        await button.click();await expect(section.getByRole('alert')).toContainText('未能读取');
        assert.equal(await section.locator('dd').count(),0);
        await button.click();await expect(section.getByRole('status')).toContainText('当前登录账号可见的待办合计 1 项');
        assert.deepEqual(await section.locator('dd').allTextContents(),['0','1','0','0']);
        await expect(section).toContainText('来源为平台确认中心 · 本次读取于');
        await expect(page.getByText(answer,{exact:true})).toBeVisible();
        result.push({client,channel,version:browser.version(),explicitReads:seen.length,responses:[403,'invalid aggregate',200],
          independentValues:[0,1,0,0],viewerTotal:1,fixedTotal:0});
        await page.close();
      }
    } finally {await browser.close();}
  }
  await writeFile(resolve(report,'result.json'),JSON.stringify({fixture:true,result},null,2)+'\n');
  console.log(JSON.stringify(result));
} finally {await server.close();}
