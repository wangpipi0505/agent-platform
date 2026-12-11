import {describe,expect,it,vi} from "vitest";
import {meterDisplay, observeSessionUsage} from "../shared/session-token-meter";

const totals = {turns:2,calls:3,reportedCalls:3,totalTokens:23100,inputTokens:21000,outputTokens:2100,
  lastTotalTokens:500, contextWindow:10000, lastOutputPerSecond:25.4};
describe("当前会话 Token 用量", () => {
  it("以 1024 换算容量，上下文占比使用最近调用的实际 token", () => {
    const example={...totals,contextWindow:1048576,lastTotalTokens:301*1024,totalTokens:2*1048576};
    expect(meterDisplay(example)).toEqual({activity:"25.4 tok/s · 累计 2M", context:"29%", capacityHint:"301K / 1M", cache:""});
    expect(meterDisplay({...totals,totalTokens:1023,lastTotalTokens:1})).toMatchObject({context:"<1%",capacityHint:"1 / 9.8K"});
    expect(meterDisplay({...totals,lastTotalTokens:0})).toMatchObject({context:"0%",capacityHint:"0 / 9.8K"});
    expect(meterDisplay({...totals,contextWindow:null})).toMatchObject({context:"—",capacityHint:""});
    expect(meterDisplay({turns:0,calls:0,reportedCalls:0})).toMatchObject({activity:"— tok/s · 累计 0",capacityHint:""});
  });
  it("完整的缓存回执可以显示零命中，缺失和异常值不显示", () => {
    expect(meterDisplay({...totals,cacheHitPercent:0}).cache).toBe("命中 0%");
    expect(meterDisplay({...totals,cacheHitPercent:87.4}).cache).toBe("命中 87%");
    for(const value of [null,undefined,101,-1,NaN]) expect(meterDisplay({...totals,cacheHitPercent:value}).cache).toBe("");
  });
  it("同一回执不重复累计，新建或切换后忽略旧响应，收起停止轮询", async () => {
    vi.useFakeTimers();
    try {
      let release!: (x:unknown)=>void;
      const read = vi.fn((path:string,_signal:AbortSignal) => path==="A" ? new Promise(r=>release=r) : Promise.resolve(totals));
      const show = vi.fn();
      const meter=observeSessionUsage(read,show);
      meter.select("A",true);meter.select("B",true);
      await vi.advanceTimersByTimeAsync(1);
      release({...totals,totalTokens:98765});await vi.advanceTimersByTimeAsync(3000);
      expect(show.mock.lastCall?.[0]).toEqual(meterDisplay(totals));
      meter.select("",false);expect(show.mock.lastCall?.[0]).toMatchObject({activity:"— tok/s · 累计 0",capacityHint:""});
      meter.stop();const count=read.mock.calls.length;await vi.advanceTimersByTimeAsync(30000);
      expect(read).toHaveBeenCalledTimes(count);
    } finally {vi.useRealTimers();}
  });
});
