import assert from 'node:assert/strict';
import { chromium } from 'playwright';
const browser = await chromium.launch({ channel: 'chrome' });
try {
  const page = await browser.newPage();
  await page.goto(process.env.APP_URL || 'http://127.0.0.1:15174/build_real_1211');
  const result = await page.evaluate(async () => {
    const { answerHtml } = await import(new URL('./answer-html.ts', performance.getEntriesByType('resource').find(e=>e.name.includes('/shared/PortalConversation.vue')).name).href);
    const el = document.createElement('div');
    el.innerHTML = answerHtml('|项目|数量|\\n|---|---|\\n|**待办**|0|\\n\\n<img src=x onerror=alert(1)><button>批准</button>\\n\\n[x](javascript:alert(1)) ![图](https://invalid.example/x)'.replaceAll('\\n','\n'));
    return { count:el.querySelector('td:last-child')?.textContent, label:el.querySelector('strong')?.textContent,
      active:!!el.querySelector('img,button,a,script,iframe,svg,style,[onerror]'), text:el.textContent };
  });
  assert.equal(result.count,'0');assert.equal(result.label,'待办');assert.equal(result.active,false);
  assert.match(result.text,/批准/);
} finally { await browser.close(); }
