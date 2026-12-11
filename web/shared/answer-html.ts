import DOMPurify from "dompurify";
import { Marked } from "marked";
import { publicAnswerText } from "./public-answer";
export { publicAnswerText } from "./public-answer";

const escapeText = (text: string) => text.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;");
const markdown = new Marked({
  gfm: true,
  breaks: true,
  renderer: {
    html: ({ text }) => escapeText(text),
    image: ({ text }) => escapeText(text || "图片"),
    checkbox: ({ checked }) => checked ? "☑ 已完成 " : "☐ 未完成 ",
    link({ href, tokens }) {
      const caption = this.parser.parseInline(tokens);
      // No application-wide outbound allowlist is configured. Even HTTPS destinations remain inert.
      try {
        const target = new URL(href);
        if (target.protocol === "https:") return caption + "（" + escapeText(target.hostname) + "）";
      } catch { /* Relative and unrecognised targets have no authorised navigation. */ }
      return caption;
    },
    code({ text, lang }) {
      const name = (lang ?? "").split(/\s/)[0]?.match(/^[a-z0-9+#.-]{1,32}$/i)?.[0] ?? "";
      return '<pre><code class="language-' + name + '">' + escapeText(text) + "</code></pre>";
    },
  },
});

function safeHtml(text: string): string {
  // Avoid unbounded recursive parsing / large table DOMs. All visible text remains available in the fallback.
  if (text.length > 96000 || text.split("\n").length > 1600 || /^(?:(?:\s*>){25}|[ \t]{80}|(?:\s*[-*+] ){25})/m.test(text)
      || /(?:[|][^|\n]{0,256}){128}/.test(text) || /[()[\]*_>]{256}/.test(text)) {
    return "<p>内容较长或嵌套较深，以下按原文显示。</p><pre>" + escapeText(text) + "</pre>";
  }
  try {
    return DOMPurify.sanitize(markdown.parse(text, { async: false }), {
      ALLOWED_TAGS: ["p", "br", "strong", "em", "del", "code", "pre", "ul", "ol", "li", "blockquote",
        "hr", "h1", "h2", "h3", "h4", "h5", "h6", "table", "thead", "tbody", "tr", "th", "td"],
      ALLOWED_ATTR: ["start", "align", "class"], ALLOW_DATA_ATTR: false, ALLOW_ARIA_ATTR: false,
    });
  } catch {
    return "<pre>" + escapeText(text) + "</pre>";
  }
}
export function answerHtml(text: string): string {
  return safeHtml(publicAnswerText(text));
}

function button(label: string, action: (source: HTMLButtonElement) => void) {
  const el = document.createElement("button");
  el.type = "button";
  el.textContent = label;
  el.addEventListener("click", () => action(el));
  return el;
}
function modal(parent: HTMLElement, title: string, content: HTMLElement) {
  const dialog = document.createElement("dialog");
  dialog.className = "assistant-reading";
  dialog.setAttribute("aria-label", title);
  const heading = document.createElement("div");
  heading.className = "assistant-reading-head";
  const name = document.createElement("strong");
  name.textContent = title;
  heading.append(name, button("关闭", () => dialog.close()));
  dialog.append(heading, content);
  parent.append(dialog);
  dialog.addEventListener("close", () => dialog.remove(), { once: true });
  dialog.showModal();
}
export type AnswerReader = (title: string, content: HTMLElement) => boolean;
const workspaceReaders = new WeakMap<HTMLElement, AnswerReader>();
function readContent(parent: HTMLElement, title: string, content: HTMLElement) {
  const answer = parent.closest<HTMLElement>(".assistant-answer");
  if (!answer || !workspaceReaders.get(answer)?.(title, content)) modal(parent, title, content);
}
async function copy(text: string, source: HTMLButtonElement) {
  try {
    await navigator.clipboard.writeText(text);
    const old = source.textContent;
    source.textContent = "已复制";
    setTimeout(() => { if (source.textContent === "已复制") source.textContent = old; }, 1200);
  } catch {
    const area = document.createElement("textarea");
    area.value = text;
    area.readOnly = true;
    area.setAttribute("aria-label", "要复制的正文");
    modal(source.parentElement!, "手动复制", area);
    area.focus();
    area.select();
  }
}
function clipboardCell(cell: HTMLTableCellElement): string {
  const value = (cell.textContent ?? "").replace(/[\t\r\n]/g, " ");
  return /^\s*[=+@\-\uFF1D\uFF0B\uFF20\uFF0D]/.test(value) ? "'" + value : value;
}
function tsv(table: HTMLTableElement): string {
  return Array.from(table.rows, row => Array.from(row.cells, clipboardCell).join("\t")).join("\n");
}
function highlight(code: HTMLElement, language: string) {
  if (!/^(?:js|javascript|ts|typescript|json|py|python|sql)$/i.test(language)) return;
  const text = code.textContent ?? "";
  if (text.length > 16000) return;
  const fragment = document.createDocumentFragment();
  let start = 0;
  const lexemes = /"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|\b(?:const|let|function|return|if|else|def|import|from|class|true|false|null|None|SELECT|WHERE|COUNT|ORDER|BY|AS)\b/gi;
  for (const match of text.matchAll(lexemes)) {
    const token = document.createElement("span");
    token.className = /^[\x22\x27]/.test(match[0]) ? "md-string" : "md-keyword";
    token.textContent = match[0];
    fragment.append(text.slice(start, match.index), token);
    start = match.index! + match[0].length;
  }
  fragment.append(text.slice(start));
  code.replaceChildren(fragment);
}

function enhance(node: HTMLElement, allowExpand = true): HTMLElement {
  for (const original of [node, ...node.querySelectorAll<HTMLElement>("table,pre")]) {
    if (!original.matches("table,pre") || !original.parentNode) continue;
    const frame = document.createElement("section");
    frame.className = "assistant-md-block";
    const tools = document.createElement("div");
    tools.className = "assistant-md-tools";
    const viewport = document.createElement("div");
    viewport.className = "assistant-md-viewport";
    viewport.tabIndex = 0;
    const table = original instanceof HTMLTableElement ? original : null;
    const code = original.querySelector("code");
    const language = code?.className.replace(/^language-/, "") ?? "";
    const caption = table ? "表格" : language || "原文";
    viewport.setAttribute("aria-label", caption);
    const label = document.createElement("span");
    label.textContent = caption;
    tools.append(label);
    const clean = original.cloneNode(true) as HTMLElement;
    original.replaceWith(frame);
    frame.append(tools, viewport);
    viewport.append(original);
    if (table) {
      for (const [index, heading] of Array.from(table.tHead?.rows[0]?.cells ?? []).entries()) {
        if (heading.hasAttribute("align") || !/^(数量|合计|总数|金额|count|quantity|amount|total)$/i.test(heading.textContent?.trim() ?? "")) continue;
        const column = Array.from(table.tBodies[0]?.rows ?? [], row => row.cells[index]);
        if (column.length && column.every(cell => /^-?(?:0|[1-9][\d,]*)(?:\.\d+)?%?$/.test(cell?.textContent?.trim() ?? ""))) {
          for (const cell of [heading, ...column]) cell!.setAttribute("align", "right");
        }
      }
      let count = 40;
      const rows = Array.from(table.tBodies[0]?.rows ?? []);
      if (rows.length > count) {
        const more = button("查看更多行", () => {
          count += 40;
          rows.forEach((row, i) => row.hidden = i >= count);
          more.hidden = count >= rows.length;
        });
        rows.forEach((row, i) => row.hidden = i >= count);
        frame.append(more);
      }
      tools.append(button("复制表格", source => void copy(tsv(table), source)));
    } else {
      if (code) highlight(code, language);
      const wrap = button("换行", source => {
        source.setAttribute("aria-pressed", String(viewport.classList.toggle("md-wrap")));
      });
      wrap.setAttribute("aria-pressed", "false");
      tools.append(wrap, button("复制代码", source => void copy(original.textContent ?? "", source)));
    }
    if (allowExpand) tools.append(button("展开", () => {
      const contents = document.createElement("div");
      contents.className = "assistant-md";
      contents.append(clean.cloneNode(true));
      enhance(contents, false);
      readContent(frame, table ? "展开表格" : "展开代码", contents);
    }));
  }
  return node;
}

type AnswerView = { body: HTMLElement; raw: HTMLElement; controls: HTMLElement; empty:HTMLElement; signatures: string[];
  source: string; pending?: number; readable: string };
const views = new WeakMap<HTMLElement, AnswerView>();
function makeView(container: HTMLElement): AnswerView {
  container.classList.add("assistant-answer");
  const body = document.createElement("div");
  body.className = "assistant-md";
  const raw = document.createElement("pre");
  raw.className = "assistant-md-raw";
  raw.hidden = true;
  const controls = document.createElement("div");
  controls.className = "assistant-answer-actions";
  const empty=document.createElement("p");empty.hidden=true;empty.className="assistant-answer-empty";empty.setAttribute("role","status");
  empty.textContent="本次没有收到可显示的正文。可以简化问题后再问一次。";
  const view: AnswerView = { body, raw, controls, empty, signatures: [], source: "", readable: "" };
  const more = document.createElement("details");
  more.className = "assistant-md-more";
  const summary = document.createElement("summary");
  summary.textContent = "更多";
  more.append(summary, button("查看原文", source => {
      raw.hidden = !raw.hidden;
      body.hidden = !raw.hidden;
      raw.textContent = raw.hidden ? "" : view.source;
      source.textContent = raw.hidden ? "查看原文" : "返回排版";
      source.setAttribute("aria-pressed", String(!raw.hidden));
    }), button("复制 Markdown", source => void copy(view.source, source)),
    button("展开阅读", () => {
      const contents = document.createElement("div");
      contents.className = "assistant-md";
      contents.innerHTML = safeHtml(view.source);
      enhance(contents, false);
      readContent(container, "展开阅读", contents);
    }));
  controls.append(button("复制正文", source => void copy(view.readable, source)), more);
  container.replaceChildren(body, raw, empty, controls);
  views.set(container, view);
  return view;
}

function readableText(fragment: DocumentFragment) {
  const content = fragment.cloneNode(true) as DocumentFragment;
  for (const br of content.querySelectorAll("br")) br.replaceWith("\n");
  for (const row of content.querySelectorAll("tr")) row.replaceWith(Array.from(row.cells, clipboardCell).join("\t") + "\n");
  for (const list of content.querySelectorAll("ul,ol")) {
    let ordinal = Number(list.getAttribute("start") ?? 1);
    for (const li of list.children) li.prepend(list.tagName === "OL" ? String(ordinal++) + ". " : "• ");
  }
  for (const block of content.querySelectorAll("p,li,blockquote,pre,h1,h2,h3,h4,h5,h6")) block.append("\n");
  return (content.textContent ?? "").replace(/\n{3,}/g, "\n\n").trimEnd();
}

/** Uses the same sanitised document in Vue and Shadow DOM. Stable top-level blocks keep selection/scroll/focus. */
export function renderAssistantAnswer(container: HTMLElement, text: string, options: { streaming?: boolean; technicalNames?: readonly string[]; reader?: AnswerReader } = {}) {
  if (options.reader) workspaceReaders.set(container, options.reader);
  else workspaceReaders.delete(container);
  let view = views.get(container);
  if (!view || view.body.parentNode !== container) view = makeView(container);
  const current = view;
  if (current.pending !== undefined) cancelAnimationFrame(current.pending);
  const update = () => {
    current.pending = undefined;
    const source = publicAnswerText(text, options.streaming, options.technicalNames);
    current.empty.hidden=!!source.trim() || !!options.streaming;
    current.controls.hidden = !source.trim() || !!options.streaming;
    if (current.source === source) return;
    current.source = source;
    if (!current.raw.hidden) current.raw.textContent = source;
    const template = document.createElement("template");
    template.innerHTML = safeHtml(source);
    current.readable = readableText(template.content);
    const blocks = Array.from(template.content.children) as HTMLElement[];
    const signatures = blocks.map(el => el.outerHTML);
    blocks.forEach((el, index) => {
      if (signatures[index] === current.signatures[index]) return;
      const holder = document.createElement("div");
      holder.className = "assistant-md-part";
      holder.append(el);
      enhance(holder);
      const existing = current.body.children[index];
      if (existing) existing.replaceWith(holder);
      else current.body.append(holder);
    });
    while (current.body.children.length > blocks.length) current.body.lastElementChild!.remove();
    current.signatures = signatures;
  };
  if (options.streaming) current.pending = requestAnimationFrame(update);
  else update();
}
