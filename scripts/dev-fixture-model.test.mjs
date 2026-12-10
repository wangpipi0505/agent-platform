import test from "node:test";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { fileURLToPath } from "node:url";

test("流式用量仅在调用方请求时发送，且与非流式 fixture 一致", {timeout:15000}, async t => {
  const child = spawn(process.execPath, [fileURLToPath(new URL("./dev-fixture-model.mjs", import.meta.url))], {
    env:{...process.env, PORT:"0", FIXTURE_DELAY_MS:"0", FIXTURE_CONTENT:"base"}, stdio:["ignore","pipe","inherit"],
  });
  t.after(() => child.kill());
  const [line] = await once(child.stdout,"data");
  const url = String(line).match(/http:\/\/127\.0\.0\.1:\d+\/v1/)[0]+"/chat/completions";
  const call = body => fetch(url,{method:"POST",headers:{"content-type":"application/json"},body:JSON.stringify(body)});
  for (const tools of [[],[{type:"function",function:{name:"example",parameters:{type:"object"}}}]]) {
    const plain = await (await call({tools})).json();
    for (const include_usage of [true,false]) {
      const raw = await (await call({tools,stream:true,stream_options:{include_usage}})).text();
      const frames = raw.trim().split(/\n\n/).map(x=>x.slice(6));
      assert.equal(frames.pop(),"[DONE]");
      const chunks = frames.map(x=>JSON.parse(x));
      assert.equal(chunks.filter(c=>c.usage).length,include_usage?1:0);
      if (include_usage) {
        assert.deepEqual(chunks.at(-1).choices,[]);
        assert.deepEqual(chunks.at(-1).usage,plain.usage);
        assert.ok(plain.usage.total_tokens > 0);
      }
    }
  }
});
