import {describe,it,expect} from 'vitest';
import { requestForTurn, enterSends, historyTitle } from '../assistant.js/src/turn-state';
describe('嵌入助手对话',()=>{
 it('同会话同参数在受理未知时沿用同一请求，改变参数或会话则重新分配',()=>{
 const a=requestForTurn(undefined,'a',{message:'查询',n:1});
 expect(requestForTurn(a,'a',{message:'查询',n:1})).toBe(a);
 expect(requestForTurn(a,'a',{message:'查询',n:2}).id).not.toBe(a.id);
 expect(requestForTurn(a,'b',{message:'查询',n:1}).id).not.toBe(a.id);
 });
 it('中文输入法和 Shift+Enter 保留编辑',()=>{
 const e={key:'Enter',shiftKey:false,isComposing:false,keyCode:13,ctrlKey:false,altKey:false,metaKey:false};
 expect(enterSends(e)).toBe(true); for(const x of [{shiftKey:true},{isComposing:true},{keyCode:229},{key:'a'}]) expect(enterSends({...e,...x})).toBe(false);
 });
 it('历史没有标题时不暴露会话编号',()=>{expect(historyTitle('',3)).toBe('对话 3');});
});
