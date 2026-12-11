import {createServer as http} from 'node:http';
import {createServer as vite} from 'vite';
import {once} from 'node:events';
import assert from 'node:assert/strict';
import {setTimeout as delay} from 'node:timers/promises';

// 真实 Vite 代理配合临时 HTTP 流，只检查断开传播，不调用模型。
for(const app of ['webapp','admin'])for(const early of [false,true]){
 let closed=false;
 const upstream=http((req,res)=>{
  res.on('close',()=>{closed=true});
  if(early)return; // 首个心跳尚未到达
  res.writeHead(200,{'Content-Type':'text/event-stream'});
  res.write(':ping\n\n');
 });
 upstream.listen(0,'127.0.0.1');await once(upstream,'listening');
 process.env.AGENT_GATEWAY_URL='http://127.0.0.1:'+upstream.address().port;
 const server=await vite({configFile:app+'/vite.config.ts',logLevel:'error',
   optimizeDeps:{noDiscovery:true,include:[]},server:{hmr:false,watch:null,port:0}});
 try{
  await server.listen();
  const origin='http://127.0.0.1:'+server.httpServer.address().port;
  const controller=new AbortController();
  const received=once(upstream,"request");
  const response=fetch(origin+'/v1/apps/demo/sessions/s_1/events/stream',{signal:controller.signal});
  await received;
  if(!early)await (await response).body.getReader().read();
  assert.equal(closed,false);controller.abort();await response.catch(()=>{});
  for(let i=0;i<40&&!closed;i++)await delay(25);
  assert.equal(closed,true,app+' 客户端断开后仍有上游连接');
  console.log(app,early?'首帧前':'首帧后','断开已传递');
 }finally{upstream.closeAllConnections();upstream.close();await server.close()}
}
