const fs=require("node:fs");
const path=require("node:path");
const assert=require("node:assert/strict");
const {createRequire}=require("node:module");
const {chromium}=createRequire(path.resolve("web/package.json"))("playwright");
const cfg=JSON.parse(fs.readFileSync(0,"utf8"));
const output=cfg.output;
const source=cfg.origin+"/console/";
const matrix={
 ADMIN:["/apps","/operations","/runs","/services","/tasks","/skills","/model/prompt-templates","/assets/rules","/integration/console","/assets/plugins","/assets/mcp","/assets/memories","/capability-packages","/model/management","/approvals","/statistics","/audit","/platform/authorizations","/system","/evaluations"],
 BUILDER:["/apps","/runs","/skills","/model/prompt-templates","/assets/rules","/integration/console","/approvals","/evaluations"],
 OPERATOR:["/operations","/runs","/services","/tasks","/approvals","/statistics","/audit"],
 USER:[],
};
const forbidden={
 BUILDER:["/platform/authorizations","/operations","/system"],
 OPERATOR:["/skills","/model/management","/system"],
 USER:["/apps","/runs","/tasks"],
};
(async()=>{
 const browser=await chromium.launch({channel:"chrome"});
 const results=[];fs.mkdirSync(output,{recursive:true});
 async function setup(role,width) {
  const context=await browser.newContext({viewport:{width,height:920}});
  await context.addInitScript(({origin,ticket})=>{
   if(location.origin===origin)window.agentPlatformPortal={
    getAccessToken:async()=>ticket,onSessionChanged:()=>()=>{},
   };
  },{origin:cfg.origin,ticket:cfg.identities[role].token});
  const page=await context.newPage();
  const http=[];const errors=[];
  page.on("response",r=>{if(r.status()>=400)http.push({path:new URL(r.url()).pathname,status:r.status()});});
  page.on("pageerror",error=>errors.push(error.message.slice(0,150)));
  return {context,page,http,errors};
 }
 async function open(page,route){
  const arrived=page.waitForResponse(r=>r.url().endsWith("/auth/session"),{timeout:18000});
  await page.goto(source+"#"+route,{waitUntil:"domcontentloaded"});
  const session=await arrived;
  assert.equal(session.status(),200,"portal session");
  await page.getByTestId("portal-identity").waitFor({timeout:14000});
 }
 async function write(record){
  results.push(record);
  fs.writeFileSync(path.join(output,"results.json"),JSON.stringify(results,null,2)+"\n","utf8");
 }
 async function navigate(page,route) {
  await page.evaluate(route=>location.hash=route,route);
  await page.waitForTimeout(950);
 }
 try {
  for(const role of Object.keys(matrix)){
   const h=await setup(role,1440);
   try {
    await open(h.page,"/");
    if(role==="USER") await h.page.getByTestId("console-access-denied").waitFor({timeout:5000});
    else await h.page.locator("aside.nav a").first().waitFor({timeout:5000});
    for(const width of [1440,1024,768]){
     await h.page.setViewportSize({width,height:920});
     await h.page.waitForTimeout(180);
     const vals=await h.page.locator("aside.nav a").evaluateAll(nodes=>nodes.map(n=>n.getAttribute("href").slice(1)).sort());
     const overflow=await h.page.evaluate(()=>document.documentElement.scrollWidth>innerWidth);
     const rootHash=new URL(h.page.url()).hash;
     await h.page.screenshot({path:path.join(output,role.toLowerCase()+"-"+width+".png"),animations:"disabled",timeout:6000});
     await write({kind:"menu",role,width,observed:vals,expected:[...matrix[role]].sort(),rootHash,overflow,http:[...h.http],errors:[...h.errors],
      pass:JSON.stringify(vals)===JSON.stringify([...matrix[role]].sort())&&!overflow&&(role!=="USER"||!h.http.some(r=>r.status===404||r.status>=500))});
    }
    await h.page.setViewportSize({width:1440,height:920});
    for(const route of forbidden[role]||[]){
     const begin=h.http.length;
     try{
      await navigate(h.page,route);
      const denial=role==="USER"?h.page.getByTestId("console-access-denied"):h.page.getByText("403 · 无权访问",{exact:true});
      await denial.waitFor({timeout:5500});
      await h.page.screenshot({path:path.join(output,"deny-"+role.toLowerCase()+route.replaceAll("/","-")+".png"),animations:"disabled",timeout:6500});
      await write({kind:"deep-link",role,route,pass:true,http:h.http.slice(begin)});
     }catch(e){await write({kind:"deep-link",role,route,pass:false,error:e.message.slice(0,150),http:h.http.slice(begin)});}
    }
    if(role==="ADMIN"){
     const routes=["/operations","/runs","/services","/tasks","/integration/console","/assets/memories","/integration/semantic-bindings","/capability-packages","/onboarding/templates","/approvals","/statistics","/system",...cfg.parameterRoutes];
     for(const [index,route] of routes.entries()){
      const begin=h.http.length,errs=h.errors.length;
      try{
       await navigate(h.page,route);
       await h.page.waitForFunction(()=>document.querySelector(".content")?.children.length>0,{},{timeout:5000});
       const view=await h.page.locator(".content").innerText();
       const target=new URL(h.page.url()).hash;
       const pass=view.trim().length>0&&!target.startsWith("#/not-found")&&h.errors.length===errs;
       await h.page.screenshot({path:path.join(output,"admin-page-"+index+".png"),animations:"disabled",timeout:6500});
       await write({kind:"admin-page",role,route,target,pass,http:h.http.slice(begin),errors:h.errors.slice(errs)});
      }catch(e){await write({kind:"admin-page",role,route,pass:false,error:e.message.slice(0,150),http:h.http.slice(begin),errors:h.errors.slice(errs)});}
     }
    }
   }catch(e){await write({kind:"session-error",role,pass:false,error:e.message.slice(0,150),http:h.http});}
   finally{await h.context.close();}
  }
 }finally{
  await browser.close();
  fs.writeFileSync(path.join(output,"results.json"),JSON.stringify(results,null,2)+"\n","utf8");
  console.log(JSON.stringify(Object.fromEntries(["menu","deep-link","admin-page"].map(kind=>[kind,results.filter(x=>x.kind===kind).map(x=>x.pass)]))));
 }
})().catch(e=>{console.error(e.message);process.exitCode=1;});
