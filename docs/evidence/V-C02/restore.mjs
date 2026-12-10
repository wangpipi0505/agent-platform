import {chromium} from '../../../web/node_modules/playwright/index.mjs';
import fs from 'node:fs';
import {fileURLToPath} from 'node:url';
import assert from 'node:assert/strict';
const origin='http://127.0.0.1:18071',gateway='http://127.0.0.1:18080';
const component='/src/layout/components/UserAssistant.vue';
const vue=(await (await fetch(origin+component)).text()).match(/from "(\/node_modules\/\.vite\/deps\/vue\.js[^"]*)"/)[1];
const secret=fs.readFileSync(0,'utf8').trim();
const authorization=secret.startsWith('ApiKey ')?secret:'ApiKey '+secret;
const browser=await chromium.launch({executablePath:'C:/Program Files/Google/Chrome/Application/chrome.exe'});
const page=await browser.newPage({viewport:{width:1300,height:950}});
const result={hostLoginExercised:false,hostTicketAdapter:'test relay to real AP',reads:[],issued:0};
try {

 await page.route(origin+'/dev-api/system/assistant/ticket',async r=>{
   const res=await fetch(gateway+'/embed/ticket',{method:'POST',headers:{authorization,origin,'Content-Type':'application/json'},body:JSON.stringify({appCode:'um-assistant',userId:'1',roles:['UM_ADMIN'],attributes:{region:['LOCAL']}})});
   assert.equal(res.status,200);
   result.issued++;
   await r.fulfill({json:{code:200,ticket:(await res.json()).data.ticket}});
 });
 await page.route(gateway+'/**',r=>['GET','OPTIONS'].includes(r.request().method())?r.continue():r.abort());
 page.on('response',r=>{if(r.url().startsWith(gateway+'/v1/')&&r.request().method()==='GET')result.reads.push({path:new URL(r.url()).pathname,status:r.status()})});
 await page.goto(origin+component);
 await page.evaluate(async ({vue,component})=>{history.replaceState({},'', '/vc02-read?sessionId=s_659f74c815434d8fa29fc9090f1398dc');document.body.innerHTML='<main id=app></main>';const {createApp}=await import(vue);createApp((await import(component)).default).mount('#app')},{vue,component});
 await page.getByRole('button',{name:'打开智能助手'}).click({timeout:6000});
 const drawer=page.locator('agent-platform-assistant .drawer');
 await drawer.getByText(/拒绝审批单 #128/).first().waitFor({timeout:12000});
 await page.waitForLoadState('networkidle');
 await drawer.screenshot({path:fileURLToPath(new URL('restore.png',import.meta.url))});
 assert.ok(result.reads.length>=5);
 assert.equal(result.issued,result.reads.length);
 assert.ok(result.reads.every(r=>r.status===200));
 result.restored=true;
}finally{
 fs.writeFileSync(new URL('restore.json',import.meta.url),JSON.stringify(result,null,2)+'\n');
 await browser.close();
}
