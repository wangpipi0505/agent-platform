import {describe, it, expect} from 'vitest';
import {readTranscript, applySourceEvent} from '../shared/portal-conversation';
import {previousQueryLabel} from '../shared/previous-query-source';

describe('复述上轮真实查询', () => {
  const time = '2026-12-11T02:32:00Z';
  it('恢复和流式消息使用服务端给出的时间，正文原样保留', () => {
    const state = readTranscript({eventWatermark: 4, messages:[
      {seq:4,role:'assistant',content:{content:'1 个场景。',previousQueryAt:time}}
    ]});
    expect(state.messages[0]).toMatchObject({text:'1 个场景。',previousQueryAt:time});
    const live = readTranscript({eventWatermark:4,messages:[{seq:4,role:'assistant',content:'1 个场景。'}]});
    applySourceEvent(live,{type:'assistant/message',seq:'4',data:{previousQueryAt:time}});
    expect(live.messages[0].previousQueryAt).toBe(time);
    expect(previousQueryLabel(time)).toMatch(/上轮查询.*\d{2}:\d{2}.*本轮未重新查询/);
  });
  it('旧记录缺回执或时间非法时留空', () => {
    for (const time of [undefined, '', '2026', '无回执', 5]) expect(previousQueryLabel(time)).toBe('');
  });
});
