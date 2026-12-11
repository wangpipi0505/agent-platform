// Display projection only. The server still controls which facts and business rows the caller may read.
const internalKey = /^(?:(?:task|run|trace|call|session|step|request|modelEntry|toolCall|invocation|plan|span|executionTask|event|tenant|principal)[\s_-]*(?:id|no|number)|(?:event[\s_-]*)?(?:cursor|watermark|seq)|nextAfterSeq|afterSeq|idempotencyKey|(?:result|config|manifest)?digest|sha256|hash|skillCode|modelParameters|actualModel|outputValidation|usage|(?:(?:input|output|prompt|completion|total)Tokens)|contextWindow|tokenUsage|tokens?\/s|authorization|access[_-]?Token|refresh[_-]?Token|api[_-]?Key|secret[_-]?Ref|password|clientSecret|(?:任务|运行|追踪|跟踪|调用|会话|步骤|事件|幂等)\s*(?:编号|标识|序号|号|ID)|游标|事件水位|摘要哈希|技能编码|接口地址|模型参数|令牌用量|模型用量|上下文占比)$/i;
const label = internalKey.source.slice(1, -1);
const assignment = new RegExp('(?:[\\x60*"“\\[]*)' + label + '(?:[\\x60*"”\\]]*)[ \\t]*(?:[:：=]|为|是|#|[ \\t]+)[ \\t]*(?:\\x60[^\\x60\\n]*\\x60|"[^"\\n]*"|“[^”\\n]*”|[^ \\t,，;；。()（）\\n|}\\]]+)[ \\t]*(?:[,，;；][ \\t]*)?', 'gi');
const internalValue = /\b(?:r|run|aiop|task|tsk|trace|call|s|sess|step|req|inv)[_-][0-9a-f]{8}(?:[0-9a-f-]{8,})\b/gi;
const usageLine = /(?:↑\d+\s*tk\s*·\s*↓\d+\s*tk(?:\s*·\s*(?:≈[\d.]+\s*tk\/s|上下文\s*[\d.]+%|\d+\s*轮))*)/gi;

const internalMention = /(?:[ \t]*(?:以及|并记录|及|和|与)[ \t]*)?[\x60*]*\b(?:traceId|taskId|runId|sessionId|callId|eventWatermark|requestId)\b[\x60*]*/gi;
const toolCaption = /((?:只读)?(?:工具|技能))(?:名称)?[ \t]*[：:]?[ \t]*[\x60"“]?([a-z][\w]*[-_.][a-z][\w.-]+)[\x60"”]?[ \t]*/gi;
const bearer = /\bBearer[ \t]+[A-Za-z0-9._~+/=-]+/gi;

function projectJson(text: string): string | undefined {
  if (!/^[\s]*[[{]/.test(text)) return;
  try {
    let changed = false;
    const cleaned = JSON.parse(text, (key, value) => {
      if (internalKey.test(key)) { changed = true; return undefined; }
      return value;
    });
    return changed ? JSON.stringify(cleaned, null, 2) : text;
  } catch { return; }
}

function projectFences(text: string, streaming: boolean) {
  const lines = text.split("\n");
  const output: string[] = [];
  for (let i = 0; i < lines.length; i++) {
    const opening = /^ {0,3}(\x60{3,}|~{3,})(.*)$/.exec(lines[i]!);
    if (!opening) { output.push(lines[i]!); continue; }
    const marker = opening[1]!;
    let end = i + 1;
    while (end < lines.length) {
      const close = /^ {0,3}(\x60{3,}|~{3,})[ \t]*\r?$/.exec(lines[end]!);
      if (close?.[1]?.startsWith(marker)) break;
      end++;
    }
    const body = lines.slice(i + 1, end).join("\n");
    const structured = /^\s*[[{]/.test(body) || /^\s*(?:application\/)?json(?:\s|$)/i.test(opening[2] ?? "");
    if (structured && streaming && end === lines.length)
      return output.length ? output.join("\n") + "\n" : "";
    output.push(lines[i]!);
    if (structured) {
      const clean = projectJson(body);
      const hasPrivateField = clean === undefined && Array.from(body.matchAll(/"([^"\n]+)"\s*:/g))
        .some(match => internalKey.test(match[1]!));
      output.push(clean ?? (hasPrivateField ? "该结构化片段不完整，暂时无法显示。" : body));
    } else if (end > i + 1) output.push(body);
    if (end < lines.length) output.push(lines[end]!);
    i = end;
  }
  return output.join("\n");
}

function cells(line: string) {
  return line.trim().replace(/^\||(?<!\\)\|$/g, "").split(/(?<!\\)\|/);
}
function projectTables(lines: string[]) {
  // Use the GFM separator as evidence of column structure. Plain business prose containing pipes stays intact.
  for (let index = 0; index < lines.length - 1; index++) {
    const header = lines[index]!;
    if (!header.includes("|")) continue;
    const columns = cells(header);
    const separators = cells(lines[index + 1]!);
    if (columns.length !== separators.length || !separators.every(item => /^\s*:?-+:?\s*$/.test(item))) continue;
    const keep = columns.map(item => !internalKey.test(item.replace(/[*_\x60]/g, "").trim()));
    const keyValue = columns.length === 2;
    let end = index + 1;
    while (end + 1 < lines.length && lines[end + 1]!.includes("|")) end++;
    for (let row = index; row <= end; row++) {
      const values = cells(lines[row]!);
      if (keyValue && row > index + 1 && internalKey.test(values[0]!.replace(/[*\x60]/g, "").trim())) lines[row] = "";
      else if (keep.includes(false)) {
        lines[row] = keep.includes(true) ? "|" + columns.flatMap((_, col) => keep[col] ? [values[col] ?? ""] : []).join("|") + "|" : "";
      }
    }
    index = end;
  }
}

/** Only the validated prefix of an in-flight answer may reach DOM, accessibility, raw view or clipboard. */
export function publicAnswerText(text: string, streaming = false, technicalNames: readonly string[] = []): string {
  let visible = text;
  if (streaming) {
    // A partial key or JSON field is indistinguishable from ordinary text. Commit complete lines and
    // Chinese sentence endings, keeping the trailing fragment until the next chunk or durable snapshot.
    const boundary = Math.max(text.lastIndexOf("\n"), text.lastIndexOf("。"), text.lastIndexOf("！"), text.lastIndexOf("？"));
    const english = Array.from(text.matchAll(/[.!?](?=\s)/g)).at(-1)?.index ?? -1;
    visible = text.slice(0, Math.max(boundary, english) + 1);
    if (/^\s*[[{]/.test(visible) && projectJson(visible) === undefined) return "";
  }
  visible = projectJson(visible) ?? visible;
  visible = projectFences(visible, streaming);
  for (const name of technicalNames) {
    if (/^[a-z][a-z0-9_.-]{2,127}$/i.test(name) && /[_.-]/.test(name)) {
      const exact = new RegExp("(?<![\\w.-])" + name.replaceAll(".", "\\.") + "(?![\\w.-])", "g");
      visible = visible.replace(exact, "业务工具");
    }
  }
  const lines = visible.split("\n");
  projectTables(lines);
  let fence = "";
  return lines.map(line => {
    const marker = line.match(/^\s*(\x60{3,}|~{3,})/);
    if (marker) fence = fence && marker[1]!.startsWith(fence) ? "" : fence || marker[1]!;
    let result = line.replace(bearer, "").replace(assignment, "").replace(internalValue, "").replace(usageLine, "");
    if (streaming && line.includes("|") && cells(line).some(value => internalKey.test(value.replace(/[*\x60]/g,"").trim()))) return "";
    if (!fence) result = result.replace(/(?:其中[，,\s]*)?租户\s*(?:为|是|[:：])\s*[\x60]?\b[a-z][a-z0-9]*[-_][a-z0-9_-]+\b[\x60]?[。；;，,]?[ \t]*/gi, "")
      .replace(toolCaption, "$1").replace(/工具\s*[\x60]?业务工具[\x60]?/g,"工具")
      .replace(internalMention, "").replace(/[（(]\s*[)）]/g, "")
      .replace(/\x60?\bexternalTruth\x60?\s*(?:为|是|[:：=])\s*\x60?NOT_ASSESSED\b\x60?/gi, "尚未独立核验")
      .replace(/\x60?\bproducerEnvironment\x60?\s*(?:为|是|[:：=])\s*\x60?DEMO\b\x60?/gi, "数据来自演示环境")
      .replace(/(状态|回执)\s*(?:为|是|[:：=])?\s*\x60?SUCCEEDED\x60?/g, "$1为成功")
      .replace(/\x60?structured\.data\x60?/g, "业务数据");
    return result;
  }).join("\n");
}
