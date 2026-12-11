import {describe,it,expect} from 'vitest';
import {readSessionId} from '../assistant.js/src/host-events';
describe('嵌入会话所有权提示仅用于选择，读取仍须服务端重新签票',()=>{
 it('既有单一 sessionId 深链继续可打开',()=>{expect(readSessionId('?sessionId=old','work')).toBe('old');});
 it('同页两个应用或接入档案不会误恢复另一个助手',()=>{
 const p=new URLSearchParams({sessionId:'second',assistantScope:JSON.stringify(['a','b.c'])});
 p.set('assistantSession.'+JSON.stringify(['a.b','c']),'first');
 expect(readSessionId(p.toString(),'a','b.c')).toBe('second');
 expect(readSessionId(p.toString(),'a.b','c')).toBe('first');
 expect(readSessionId(p.toString(),'other','c')).toBe('');
 });
});
