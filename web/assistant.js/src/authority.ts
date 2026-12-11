import { goalOutcomeRows, authoritativeView } from '../../shared/semantic-runtime';
import type { RunAuthority } from '../../shared/server-authority';
import { publicAnswerText } from '../../shared/public-answer';
import { previousQueryLabel } from '../../shared/previous-query-source';
import { toolReceiptState } from '../../shared/tool-receipt-state';
export function renderToolReceipts(host:HTMLElement,receipts:unknown,previousQueryAt?:unknown){
 host.querySelector(".previous-query")?.remove();
 const label = previousQueryLabel(previousQueryAt);
 if (label && !(Array.isArray(receipts) && receipts.length)) {
   const source = document.createElement("p");
   source.className = "previous-query";
   source.textContent = label;
   host.append(source);
 }
 host.querySelector(".tool-receipt")?.remove();
 if(!Array.isArray(receipts)||!receipts.length)return;
 const details=document.createElement("details");details.className="tool-receipt";
 const summary=document.createElement("summary");summary.textContent="本轮工具记录";details.append(summary);
 for(const r of receipts.slice(0,16)){
   const t=new Date(r?.observedAt??"");const row=document.createElement("p");
   const status=toolReceiptState(r ?? {});
   row.textContent=status+(isNaN(t.valueOf())?"":" · "+t.toLocaleString("zh-CN",{hour12:false}));details.append(row);
 }
 host.append(details);
}
/** Only authorised server receipts describe business effects. No internal references in chat. */
export function renderAuthority(host: HTMLElement, view: RunAuthority) {
  host.querySelector('[data-run-authority]')?.remove();
  const lines: string[]=[];
  for(const row of goalOutcomeRows(view.goals)) lines.push([row.label,row.nextStep].filter(Boolean).join('。'));
  for(const receipt of view.receipts) {
    const result=authoritativeView(receipt.server);
    lines.push(result.state==='SUCCEEDED' && result.authoritative?'已收到服务端读回结果。':'暂未核实，请重新查询。');
  }
  if(view.error && (view.goals.length||view.receipts.length)) lines.push('暂时无法读取业务依据。');
  if(!lines.length) return;
  const section=document.createElement('section');section.dataset.runAuthority='true';section.setAttribute('aria-label','业务依据');
  for(const text of new Set(lines)){const line=document.createElement('p');line.textContent=publicAnswerText(text);section.append(line);}
  host.append(section);
}
