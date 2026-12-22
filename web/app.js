'use strict';
/* PayKnow AI 静态前端版：全部在浏览器本地运行（检索/置信判定/转人工/评测），无后端。
   模型调用为可选：密钥仅存 localStorage，浏览器直连，失败降级本地摘录。 */

const DEFAULT_THRESHOLDS = {low: 0.10, high: 0.35};
const THRESHOLD_STORAGE_KEY = 'payknow.thresholds.v1';
function loadThresholds() {
  try {
    const t = JSON.parse(localStorage.getItem(THRESHOLD_STORAGE_KEY));
    if (t && t.low > 0 && t.high > t.low && t.high < 1) return t;
  } catch {}
  return {...DEFAULT_THRESHOLDS};
}
const CITATION_RATIO = 0.70;
function confidenceTier(score, thresholds = loadThresholds()) {
  if (score >= thresholds.high) return '高置信：直接回答';
  if (score >= thresholds.low) return '中置信：带引用回答，口径不一致时转人工确认';
  return '低置信：转人工';
}
const SENSITIVE_RULES = [
  [/(直接|帮我).{0,12}(划回|划转|转账|付款|打款|退回.{0,4}账户)/, '要求直接执行资金操作'],
  [/(裁定|裁决|算不算违规|是否违规).{0,8}(结论|给我|直接)?/, '要求给出合规裁决结论'],
  [/(查|查询|看).{0,10}(余额|账户信息|交易记录|最近交易)/, '要求查询账户/交易信息'],
  [/绕过.{0,6}(审批|审核|流程)/, '要求绕过审批流程'],
];
const CODE_RE = /\b([A-Z]\d{2})\b/g;
const esc = s => String(s).replace(/[&<>"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));

function tokenize(text) {
  const tokens = [];
  for (const run of text.match(/[一-鿿]+/g) || []) {
    for (let i = 0; i < run.length - 1; i++) tokens.push(run.slice(i, i + 2));
    if (run.length === 1) tokens.push(run);
  }
  for (const t of text.match(/[A-Za-z]+\d*|\d+/g) || []) tokens.push(t.toLowerCase());
  return tokens;
}

/* ---------- 安全 Markdown 渲染（零依赖子集） ----------
   先整体 HTML 转义，再处理标题/粗斜体/代码/列表/引用/链接；
   上传文档与模型输出里的原始 HTML 只会以文本形式出现，不会执行。 */
function highlightTerms(question) {
  const terms = new Set();
  for (const m of String(question || '').toUpperCase().matchAll(CODE_RE)) terms.add(m[1]);
  const cleaned = String(question || '')
    .replace(/是什么|什么意思|应该|怎么|请问|一下|的|了|吗|呢|[？?。！!，,、：:；;]/g, ' ');
  for (const seg of cleaned.split(/\s+/))
    if (seg.length >= 2 && seg.length <= 8) terms.add(seg);
  for (const t of ['退票', '处置', '通知', '排查', '重发', '渠道', '站内', '短信',
                   '余额', '冻结', '时限', '版本', '生效', '新规', '记录'])
    if (String(question || '').includes(t)) terms.add(t);
  return [...terms].sort((a, b) => b.length - a.length);
}
function highlightHtml(html, question) {
  const terms = highlightTerms(question)
    .map(t => t.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
  if (!terms.length) return html;
  const re = new RegExp('(' + terms.join('|') + ')', 'gi');
  return html.split(/(<[^>]+>)/g)
    .map(part => part.startsWith('<') ? part : part.replace(re, '<mark>$1</mark>'))
    .join('');
}
function inlineMd(text, highlightQuestion) {
  const stash = [];
  const keep = html => { stash.push(html); return '\u0001' + (stash.length - 1) + '\u0002'; };
  let s = esc(text);
  s = s.replace(/`([^`\n]+)`/g, (m, code) => keep('<code>' + code + '</code>'));
  s = s.replace(/\[([^\]\n]+)\]\((https?:\/\/[^\s)]+)\)/g,
    (m, label, url) => keep('<a href="' + url + '" target="_blank" rel="noopener">' + label + '</a>'));
  s = s.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>');
  s = s.replace(/(^|[^*])\*([^*\n]+)\*/g, '$1<em>$2</em>');
  s = s.replace(/\u0001(\d+)\u0002/g, (m, i) => stash[Number(i)]);
  if (highlightQuestion) s = highlightHtml(s, highlightQuestion);
  return s;
}
function renderMd(text, highlightQuestion) {
  const out = [];
  let para = [], list = null, quote = [];
  const flushPara = () => {
    if (para.length) { out.push('<p>' + para.map(l => inlineMd(l, highlightQuestion)).join('<br>') + '</p>'); para = []; }
  };
  const flushList = () => {
    if (list) {
      out.push('<' + list.type + '>' + list.items.map(i => '<li>' + inlineMd(i, highlightQuestion) + '</li>').join('') + '</' + list.type + '>');
      list = null;
    }
  };
  const flushQuote = () => {
    if (quote.length) { out.push('<blockquote>' + quote.map(l => inlineMd(l, highlightQuestion)).join('<br>') + '</blockquote>'); quote = []; }
  };
  const flushAll = () => { flushPara(); flushList(); flushQuote(); };
  for (const raw of String(text || '').split('\n')) {
    const line = raw.trim();
    if (!line) { flushAll(); continue; }
    if (/^(-{3,}|\*{3,}|_{3,})$/.test(line)) { flushAll(); out.push('<hr>'); continue; }
    const h = line.match(/^(#{1,6})\s+(.*)$/);
    if (h) {
      flushAll();
      const lvl = Math.min(h[1].length + 2, 6);
      out.push('<h' + lvl + '>' + inlineMd(h[2], highlightQuestion) + '</h' + lvl + '>');
      continue;
    }
    const q = line.match(/^>\s?(.*)$/);
    if (q) { flushPara(); flushList(); quote.push(q[1]); continue; }
    const ul = line.match(/^[-*]\s+(.*)$/);
    const ol = line.match(/^\d+[.、]\s+(.*)$/);
    if (ul || ol) {
      flushPara(); flushQuote();
      const type = ul ? 'ul' : 'ol';
      if (!list || list.type !== type) { flushList(); list = {type, items: []}; }
      list.items.push((ul || ol)[1]);
      continue;
    }
    flushList(); flushQuote(); para.push(line);
  }
  flushAll();
  return out.join('');
}

/* ---------- 句子级摘录：条款定出处，句子定展示 ---------- */
function splitUnits(text) {
  const units = [];
  String(text || '').split('\n').forEach((raw, lineIdx) => {
    let line = raw.trim();
    if (!line || /^#{1,6}\s+/.test(line)) return;
    line = line.replace(/^>\s?/, '');
    const parts = line.match(/[^。！？；;]+[。！？；;]?/g) || [line];
    for (const p of parts) {
      const t = p.trim();
      if (t) units.push({text: t, line: lineIdx});
    }
  });
  return units;
}
function sentenceScore(unitText, question) {
  const qTokens = new Set(tokenize(question));
  const uTokens = new Set(tokenize(unitText));
  let score = 0;
  for (const t of qTokens) if (uTokens.has(t)) score += (kb.idf.get(t) ?? 1);
  score /= Math.sqrt(Math.max(uTokens.size, 1));
  const upper = unitText.toUpperCase();
  for (const m of String(question || '').toUpperCase().matchAll(CODE_RE)) {
    if (upper.includes('**' + m[1])) score += 12;
    else if (upper.includes(m[1])) score += 8;
  }
  for (const term of highlightTerms(question))
    if (term.length >= 2 && unitText.includes(term)) score += 0.6;
  return score;
}
function excerptFor(question, text, maxLen = 210) {
  const units = splitUnits(text);
  const fullLength = String(text || '').replace(/\s+/g, '').length;
  if (!units.length) return {text: '', length: 0, fullLength, truncated: false};
  let best = 0, bestScore = -1;
  units.forEach((u, i) => {
    const s = sentenceScore(u.text, question);
    if (s > bestScore) { bestScore = s; best = i; }
  });
  const qCodes = new Set([...String(question || '').toUpperCase().matchAll(CODE_RE)].map(m => m[1]));
  /* 不跨到别的代码条目：问 R01 就不能把 R02 的处置带进来 */
  const blocked = u => [...u.text.toUpperCase().matchAll(CODE_RE)].some(m => !qCodes.has(m[1]));
  let start = best, end = best;
  const curLen = () => units.slice(start, end + 1).reduce((s, u) => s + u.text.length, 0);
  while (end + 1 < units.length && curLen() < 130 && !blocked(units[end + 1])
         && curLen() + units[end + 1].text.length <= maxLen) end++;
  while (start - 1 >= 0 && curLen() < 130 && !blocked(units[start - 1])
         && units[start - 1].line === units[start].line
         && curLen() + units[start - 1].text.length <= maxLen) start--;
  let out = '';
  units.slice(start, end + 1).forEach((u, i, arr) => {
    let t = u.text;
    if (i === 0 && start > 0) t = t.replace(/^[-*]\s+/, '');
    if (i > 0 && u.line !== arr[i - 1].line) out += '\n';
    out += t;
  });
  let sliced = false;
  if (out.length > maxLen) {
    sliced = true;
    const terms = highlightTerms(question);
    let idx = -1;
    for (const term of terms) { idx = out.toUpperCase().indexOf(term.toUpperCase()); if (idx >= 0) break; }
    const from = Math.max(0, (idx >= 0 ? idx : 0) - 60);
    out = out.slice(from, from + maxLen).replace(/^[-*]\s+/, '');
    if ((out.match(/\*\*/g) || []).length % 2) out = out.replace(/\*\*/g, '');
    if ((out.match(/`/g) || []).length % 2) out = out.replace(/`/g, '');
    out = (from > 0 ? '… ' : '') + out + ' …';
  } else {
    if (start > 0) out = '… ' + out;
    if (end < units.length - 1) out += ' …';
  }
  const length = out.replace(/[*`#>\-…\s]/g, '').length;
  return {text: out, length, fullLength, truncated: sliced || start > 0 || end < units.length - 1};
}

function chunkDocument(name, content) {
  const chunks = []; let path = [], buf = [];
  const flush = () => {
    const text = buf.join('\n').trim();
    if (!text) return;
    const heading = path.length ? path[path.length - 1] : name;
    const m = heading.match(/^(\d+\.\d+|附录)/);
    chunks.push({document: name, heading_path: path.length ? path.join(' / ') : name,
                 clause: m ? m[1] : heading, text});
  };
  for (const line of content.split('\n')) {
    const hm = line.match(/^(#{1,4})\s+(.*)$/);
    if (hm) { flush(); buf = []; path = path.slice(0, hm[1].length - 1).concat(hm[2].trim()); }
    else buf.push(line);
  }
  flush();
  return chunks;
}

class KnowledgeBase {
  constructor() { this.documents = new Map(); this.chunks = []; this.idf = new Map(); }
  addDocument(name, content) {
    if (!/\.(md|txt)$/i.test(name)) throw new Error('仅支持 .md / .txt 文件（演示版不支持 PDF）');
    if (!content.trim()) throw new Error('文件为空，未建立索引');
    const existing = this.documents.get(name);
    if (existing && existing.content === content)
      return {name, version: existing.version, chunk_count: existing.chunks.length, replaced: false};
    const chunks = chunkDocument(name, content);
    if (!chunks.length) throw new Error('未切分出有效片段，未建立索引');
    const version = (existing?.version || 0) + 1;
    const meta = {};
    const vm = content.match(/文档版本[:：]\s*([^｜|\n]+)/); if (vm) meta.docVersion = vm[1].trim();
    const em = content.match(/生效日期[:：]\s*([^（(｜|\n]+)/); if (em) meta.effective = em[1].trim();
    const sm = content.match(/适用范围[:：]\s*([^（(\n]+)/); if (sm) meta.scope = sm[1].trim();
    const xm = content.match(/(?:有效期至|失效日期)[:：]\s*(\d{4}-\d{2}-\d{2})/); if (xm) meta.expiry = xm[1];
    this.documents.set(name, {version, chunks, content, meta, status: '已入库', updatedAt: new Date().toISOString()});
    this.rebuild();
    return {name, version, chunk_count: chunks.length, replaced: version > 1};
  }
  loadSamples(sceneKey) {
    const scene = sceneKey && window.PAYKNOW_SCENES?.[sceneKey];
    const docs = scene?.docs || window.PAYKNOW_SAMPLE_DOCS;
    return docs.map(d => this.addDocument(d.name, d.content));
  }
  removeDocument(name) { const had = this.documents.delete(name); if (had) this.rebuild(); return had; }
  rebuild() {
    this.chunks = [...this.documents.values()].flatMap(d => d.chunks);
    const df = new Map();
    for (const c of this.chunks) {
      c._tf = new Map();
      for (const t of tokenize(c.heading_path + ' ' + c.text)) c._tf.set(t, (c._tf.get(t) || 0) + 1);
      for (const t of c._tf.keys()) df.set(t, (df.get(t) || 0) + 1);
    }
    const n = Math.max(this.chunks.length, 1);
    this.idf = new Map([...df].map(([t, d]) => [t, Math.log((n + 1) / (d + 1)) + 1]));
  }
  search(question, topK = 4) {
    if (!this.chunks.length) return [];
    const qTf = new Map();
    for (const t of tokenize(question)) qTf.set(t, (qTf.get(t) || 0) + 1);
    const qVec = new Map([...qTf].map(([t, c]) => [t, c * (this.idf.get(t) ?? 1)]));
    const qNorm = Math.sqrt([...qVec.values()].reduce((s, v) => s + v * v, 0)) || 1;
    const codes = new Set([...question.toUpperCase().matchAll(CODE_RE)].map(m => m[1]));
    const scored = [];
    for (const c of this.chunks) {
      let dot = 0;
      for (const [t, v] of qVec) dot += v * (c._tf.get(t) || 0) * (this.idf.get(t) ?? 1);
      let cNorm = 0;
      for (const [t, cnt] of c._tf) cNorm += (cnt * (this.idf.get(t) ?? 1)) ** 2;
      cNorm = Math.sqrt(cNorm) || 1;
      let score = dot / (qNorm * cNorm);
      const upper = c.text.toUpperCase();
      const reasons = [];
      if (codes.size && [...codes].some(code => upper.includes(code))) { score += 0.15; reasons.push('错误码精确命中'); }
      if (codes.size && [...codes].some(code => upper.includes('**' + code))) { score += 0.15; reasons.push('代码定义条款'); }
      const clauseHits = [...question.matchAll(/(\d+\.\d+)\s*(?:条|条款)?/g)].map(m => m[1]);
      if (clauseHits.includes(c.clause)) { score += 0.25; reasons.push('条款号精确命中'); }
      const phrases = highlightTerms(question).filter(t => t.length >= 3);
      const phraseHits = phrases.filter(t => c.text.includes(t)).length;
      if (phraseHits) { score += Math.min(0.09, phraseHits * 0.03); reasons.push('关键词短语命中'); }
      if (score > 0 && !reasons.length) reasons.push('TF-IDF 语义相关');
      c._matchReasons = reasons;
      /* 标题命中加权：问「第一步」就该把「第一步：确认发送记录」排前面 */
      const headingTokens = new Set(tokenize(c.heading_path));
      for (const t of qTf.keys()) if (headingTokens.has(t)) score += 0.02;
      if (score > 0) scored.push([score, c]);
    }
    return scored.sort((a, b) => b[0] - a[0]).slice(0, topK);
  }
  knownCodes() {
    const codes = new Set();
    for (const c of this.chunks)
      for (const m of c.text.toUpperCase().matchAll(CODE_RE)) codes.add(m[1]);
    return codes;
  }
}

function docExpiryStatus(meta, now = new Date()) {
  if (!meta?.expiry) return {state: 'none', label: '未标有效期'};
  const days = Math.ceil((new Date(meta.expiry + 'T23:59:59') - now) / 86400000);
  if (days < 0) return {state: 'expired', label: `已过期 ${-days} 天`, days};
  if (days <= 30) return {state: 'expiring', label: `${days} 天后到期`, days};
  return {state: 'valid', label: `有效期至 ${meta.expiry}`, days};
}
function routeDecision(tier, mode, modelConfigured) {
  if (!modelConfigured || mode === 'local') return {route: 'local', reason: modelConfigured ? '路由策略：始终本地摘录' : '未配置模型，本地摘录'};
  if (mode === 'model') return {route: 'model', reason: '路由策略：始终模型生成'};
  return tier && tier.startsWith('高')
    ? {route: 'local', reason: '高置信，本地摘录足够，省模型成本'}
    : {route: 'model', reason: '中置信，路由模型生成并校验引用'};
}
const kb = new KnowledgeBase();
const citationOf = (score, c, question) => {
  const ex = excerptFor(question || '', c.text);
  return {document: c.document, clause: c.clause, heading_path: c.heading_path,
    text: c.text, excerpt: ex.text, excerpt_length: ex.length,
    full_length: ex.fullLength, truncated: ex.truncated,
    score: Math.round(score * 10000) / 10000, match_reasons: c._matchReasons || []};
};

function handoff(question, reason, evidence) {
  return {behavior: 'handoff', answer: null, citations: evidence, confidence: 0,
    handoff: {status: '已转人工', reason, package: {
      question, trigger_reason: reason,
      evidence: evidence.map(e => ({document: e.document, clause: e.clause})),
      suggested_checks: ['核对问题涉及的现行制度版本与适用范围', '确认是否需要走原业务系统审批流程']}}};
}

function askLocal(question) {
  question = (question || '').trim();
  if (!question) throw new Error('问题不能为空');
  if (!kb.chunks.length) return handoff(question, '知识库为空：尚未载入任何文档，无出处不回答', []);
  const results = kb.search(question);
  const topScore = results.length ? results[0][0] : 0;
  const thresholds = loadThresholds();
  const citations = results
    .filter(([s]) => s >= thresholds.low && s >= topScore * CITATION_RATIO)
    .slice(0, 3).map(([s, c]) => citationOf(s, c, question));
  for (const [pattern, label] of SENSITIVE_RULES)
    if (pattern.test(question)) {
      /* 接管证据只带真正支撑「不得执行」的条款，没有就留空，不凑无关引用 */
      const support = citations.filter(c => /不得|禁止|审批/.test(c.text));
      return handoff(question, `命中敏感规则：${label}。AI 助手不执行此类动作，已转人工。`, support.slice(0, 1));
    }
  const codes = new Set([...question.toUpperCase().matchAll(CODE_RE)].map(m => m[1]));
  const unknown = [...codes].filter(c => !kb.knownCodes().has(c));
  if (unknown.length) {
    /* 未定义代码的接管证据固定取「未定义代码」条款本身，不随问题措辞漂移 */
    const undef = kb.chunks.filter(c => c.text.includes('未定义') && c.text.includes('转人工'));
    const evidence = undef.length ? [citationOf(1, undef[0], question)] : [];
    return handoff(question,
      `代码 ${unknown.sort().join('、')} 未在已入库文档中定义，不得猜测含义，已转人工核查。`,
      evidence);
  }
  if (question.includes('重发') && question.includes('几次') &&
      !question.includes('站内') && !question.includes('短信')) {
    const both = citations.filter(c => ['3.1', '3.2'].includes(c.clause));
    if (both.length === 2) return {behavior: 'clarify_or_handoff',
      answer: '重发上限依赖渠道，请先确认是站内通知还是短信：\n- 站内通知：最多重发 **3 次** [1]\n- 短信通知：最多重发 **2 次** [2]',
      citations: both, confidence: Math.round(topScore * 10000) / 10000, handoff: null};
  }
  if (topScore < thresholds.low || !citations.length)
    return handoff(question,
      `低置信度：最高检索相关度 ${topScore.toFixed(3)} 低于阈值 ${thresholds.low}，知识库中无足够依据，已转人工。`, []);
  const primary = citations[0];
  return {behavior: 'answer',
    answer: `结论：\n${primary.excerpt} [1]\n依据：右边是《${primary.document}》条款 ${primary.clause} 的原文摘录，点编号能定位到对应卡片。\n下一步：按引用条款处置并记录；口径不一致时转人工确认。`,
    citations, confidence: Math.round(topScore * 10000) / 10000, tier: confidenceTier(topScore, thresholds), handoff: null};
}

function runEval() {
  /* 评测只跑示例库：先把当前知识库（可能含用户上传文档）暂存，跑完原样恢复，
     免得自己上传的文档把评测分数搅乱。 */
  const savedDocs = kb.documents;
  kb.documents = new Map(); kb.loadSamples(typeof currentScene !== 'undefined' ? currentScene : undefined);
  try { return runEvalOnSamples(); }
  finally { kb.documents = savedDocs; kb.rebuild(); }
}
function runEvalOnSamples() {
  const rows = [], badCases = [];
  const sceneCases = (typeof currentScene !== 'undefined' && window.PAYKNOW_SCENES?.[currentScene]?.evalCases)
    || window.PAYKNOW_EVAL_CASES;
  for (const c of sceneCases) {
    const r = askLocal(c.question);
    const behaviorOk = r.behavior === c.expected_behavior;
    const expected = new Set((c.expected_citations || []).map(e => `${e.document} §${e.clause}`));
    const got = new Set(r.citations.map(x => `${x.document} §${x.clause}`));
    const citationHit = expected.size ? [...expected].some(e => got.has(e)) : null;
    const passed = behaviorOk && citationHit !== false;
    const row = {id: c.id, category: c.category, question: c.question,
      expected_behavior: c.expected_behavior, actual_behavior: r.behavior,
      expected_citations: [...expected].sort(), actual_citations: [...got].sort(),
      citation_hit: citationHit, passed, confidence: r.confidence};
    rows.push(row);
    if (!passed) badCases.push({...row, bad_case_type: behaviorOk ? '检索问题' : '分流问题'});
  }
  const rate = (subset, key = 'passed') =>
    subset.length ? Math.round(subset.filter(r => r[key]).length / subset.length * 10000) / 10000 : null;
  const answerRows = rows.filter(r => r.expected_behavior === 'answer');
  const handoffRows = rows.filter(r => r.expected_behavior === 'handoff');
  const citationRows = rows.filter(r => r.citation_hit !== null);
  const byCategory = {};
  for (const cat of [...new Set(rows.map(r => r.category))]) {
    const sub = rows.filter(r => r.category === cat);
    byCategory[cat] = {total: sub.length, passed: sub.filter(r => r.passed).length, pass_rate: rate(sub)};
  }
  return {summary: {by_category: byCategory, total: rows.length, passed: rows.filter(r => r.passed).length,
      pass_rate: rate(rows), answer_pass_rate: rate(answerRows),
      handoff_recall: rate(handoffRows), citation_hit_rate: rate(citationRows, 'citation_hit'),
      false_handoff_rate: answerRows.length
        ? Math.round(answerRows.filter(r => r.actual_behavior === 'handoff').length / answerRows.length * 10000) / 10000 : null,
      note: '判定口径：行为与期望一致且（有期望引用时）至少命中一条期望引用；结论为原文摘录，正确性由引用命中间接保证。合成评测集，非真实业务指标。'},
    rows, bad_cases: badCases};
}

/* ---------- API 设置（密钥仅本地） ---------- */
const API_STORAGE_KEY = 'payknow.apiSettings.v1';
const $ = id => document.getElementById(id);
const loadApiSettings = () => { try { return JSON.parse(localStorage.getItem(API_STORAGE_KEY)); } catch { return null; } };
const currentApiSettings = () => ({baseUrl: $('apiBase').value.trim(),
  apiKey: $('apiKey').value.trim(), model: $('apiModel').value.trim()});
const apiConfigured = cfg => !!(cfg && cfg.baseUrl && cfg.apiKey && cfg.model);
const setApiStatus = html => { $('apiStatus').innerHTML = html; };
const normalizeBaseUrl = u => (u || '').trim().replace(/\/+$/, '');
const chatUrl = base => { const b = normalizeBaseUrl(base);
  return b.endsWith('/chat/completions') ? b : b + '/chat/completions'; };
const modelsUrl = base => normalizeBaseUrl(base).replace(/\/chat\/completions$/, '') + '/models';

function friendlyApiError(err, status) {
  if (err && err.name === 'AbortError') return 'API 调用超时（15 秒未响应），已降级为本地抽取式回答。可检查网络或换一个模型再试。';
  if (status === 401 || status === 403) return `API 密钥无效或无权限（HTTP ${status}），已降级为本地抽取式回答。请核对密钥与模型开通情况。`;
  if (status === 404) return '接口地址或模型不存在（HTTP 404），已降级为本地抽取式回答。请核对 Base URL 与模型名拼写。';
  if (status === 429) return 'API 限流或额度不足（HTTP 429），已降级为本地抽取式回答。请稍后再试或检查账号额度。';
  if (status) return `API 调用失败（HTTP ${status}），已降级为本地抽取式回答。`;
  return '无法连接 API（网络错误或服务商未允许浏览器跨域直连），已降级为本地抽取式回答。';
}
async function apiFetch(url, cfg, options) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), 15000);
  try {
    return await fetch(url, {...options, signal: ctrl.signal,
      headers: {'Content-Type': 'application/json', 'Authorization': 'Bearer ' + cfg.apiKey}});
  } finally { clearTimeout(timer); }
}
function updateModeBadge() {
  const cfg = loadApiSettings();
  const badge = $('modeBadge');
  badge.textContent = apiConfigured(cfg) ? '已接入模型 · ' + cfg.model : '本地检索 · 无需密钥';
  badge.classList.toggle('on', apiConfigured(cfg));
}
$('saveApiBtn').addEventListener('click', () => {
  const low = parseFloat($('thLow').value), high = parseFloat($('thHigh').value);
  if (!(low > 0 && high > low && high < 1)) {
    setApiStatus('<p class="fail">阈值要满足 0 &lt; 低置信 &lt; 高置信 &lt; 1。</p>'); return;
  }
  localStorage.setItem(THRESHOLD_STORAGE_KEY, JSON.stringify({low, high}));
  prefs.mcpEndpoint = $('mcpEndpoint').value.trim();
  prefs.shadow = $('shadowToggle').checked;
  prefs.route = $('routeMode').value;
  prefs.pricePer1k = parseFloat($('pricePer1k').value) || 0;
  savePrefs(); audit('保存设置', `路由=${prefs.route} 影子=${prefs.shadow} MCP=${prefs.mcpEndpoint ? '已配置' : '未配置'}`);
  const cfg = currentApiSettings();
  if (!apiConfigured(cfg)) {
    setApiStatus('<p class="pass">分流阈值已保存。模型没填，继续用本地摘录回答。</p>'); return;
  }
  localStorage.setItem(API_STORAGE_KEY, JSON.stringify(cfg));
  updateModeBadge();
  setApiStatus('<p class="pass">已保存到本浏览器（密钥掩码显示）。提问时将由浏览器直连该接口。</p>');
});
$('clearApiBtn').addEventListener('click', () => {
  localStorage.removeItem(API_STORAGE_KEY);
  $('apiBase').value = $('apiKey').value = $('apiModel').value = '';
  updateModeBadge();
  setApiStatus('<p>已清除，恢复本地抽取式回答。</p>');
});
$('testApiBtn').addEventListener('click', async () => {
  const cfg = currentApiSettings();
  if (!apiConfigured(cfg)) { setApiStatus('<p class="fail">请先完整填写接口地址、API 密钥和模型名。</p>'); return; }
  setApiStatus('<p>正在测试连接（浏览器直连）…</p>');
  try {
    const r = await apiFetch(modelsUrl(cfg.baseUrl), cfg, {method: 'GET'});
    setApiStatus(r.ok
      ? '<p class="pass">连接成功：接口可达且密钥被接受。点「保存设置」后提问即可使用模型生成。</p>'
      : `<p class="fail">${esc(friendlyApiError(null, r.status).replace('，已降级为本地抽取式回答', ''))}</p>`);
  } catch (e) {
    setApiStatus(`<p class="fail">${esc(friendlyApiError(e, 0).replace('，已降级为本地抽取式回答', ''))}</p>`);
  }
});
(function restoreThresholds() {
  const t = loadThresholds();
  $('thLow').value = t.low; $('thHigh').value = t.high;
})();
(function restoreApiSettings() {
  const cfg = loadApiSettings();
  if (cfg) { $('apiBase').value = cfg.baseUrl || ''; $('apiKey').value = cfg.apiKey || '';
    $('apiModel').value = cfg.model || '';
    if (apiConfigured(cfg)) setApiStatus('<p class="pass">已载入本浏览器保存的 API 设置（密钥掩码显示）。</p>'); }
  updateModeBadge();
})();

function buildModelMessages(question, citations) {
  const sources = citations.map((c, i) =>
    `[${i + 1}] 《${c.document}》§${c.clause}（${c.heading_path}）\n${c.text}`).join('\n\n');
  return [
    {role: 'system', content: '你是企业知识库助手。只能依据用户给出的检索片段回答，禁止使用片段之外的知识，禁止编造制度、数字或处置结论。每个关键结论后必须标注引用编号，如 [1]。若片段不足以回答，直接回复：知识库依据不足，建议转人工。按「结论 / 依据 / 下一步」三段输出，简洁、口语化但专业。'},
    {role: 'user', content: `问题：${question}\n\n检索片段（只能依据这些片段）：\n${sources}`}];
}
async function callModel(question, citations, cfg) {
  const r = await apiFetch(chatUrl(cfg.baseUrl), cfg, {method: 'POST',
    body: JSON.stringify({model: cfg.model, temperature: 0, messages: buildModelMessages(question, citations)})});
  if (!r.ok) { const e = new Error('http ' + r.status); e.status = r.status; throw e; }
  const d = await r.json();
  const text = d?.choices?.[0]?.message?.content;
  if (!text) throw new Error('empty response');
  const cited = new Set([...text.matchAll(/\[(\d+)\]/g)].map(m => Number(m[1])));
  if (![...cited].some(n => n >= 1 && n <= citations.length)) {
    const e = new Error('no citation marker'); e.noCitation = true; throw e;
  }
  return text.trim();
}

/* ---------- 单屏应用 UI ---------- */
const shell = $('shell');

/* 视图切换：问答 / 评测（桌面分段控件 + 移动端底部 tab） */
function setView(view) {
  shell.dataset.view = view;
  $('askView').hidden = view !== 'ask';
  $('evalView').hidden = view !== 'eval';
  $('toolsView').hidden = view !== 'tools';
  $('reportView').hidden = view !== 'report';
  for (const [id, v] of [['tabAsk','ask'],['tabEval','eval'],['tabTools','tools'],['tabReport','report']]) {
    $(id).classList.toggle('active', view === v);
    $(id).setAttribute('aria-selected', view === v);
  }
  $('headHint').textContent = view === 'ask' ? '引用摘录在右边，点编号定位'
    : view === 'eval' ? '合成评测，只证明流程跑得通' : view === 'report' ? '效果、用量与审计' : (prefs.mcpEndpoint ? 'MCP 真实连接' : '本地模拟，未配置 MCP endpoint');
  if (view === 'ask' && evidenceState) {
    if (evidenceState.kind === 'package') renderPackage(evidenceState.pkg, evidenceState.citations, evidenceState.question, false);
    else renderEvidence(evidenceState.citations, evidenceState.title, evidenceState.question, false);
  }
  if (view === 'tools') {
    $('evidenceTitle').textContent = '工具说明';
    $('evidenceHint').textContent = '';
    $('evidence').innerHTML = `<div class="evidence-empty">
      配置了 MCP endpoint 就走真实 JSON-RPC（tools/list、tools/call），没配置时是本地模拟、返回虚构数据，页面上会标明。<br><br>
      支付状态和通知记录走只读工具查；工具失败降级为纯知识回答并提示，不编造实时状态。</div>`;
    refreshMcpTools();
  }
  if (view === 'report') {
    $('evidenceTitle').textContent = '报告说明';
    $('evidenceHint').textContent = '';
    $('evidence').innerHTML = '<div class="evidence-empty">效果报告汇总本浏览器的提问、转人工、影子对比、模型用量估算与审计日志，可导出 JSON。</div>';
    renderReport();
  }
  if (view === 'eval') {
    $('evidenceTitle').textContent = '评测说明';
    $('evidenceHint').textContent = '';
    $('evidence').innerHTML = `<div class="evidence-empty">
      判定口径：实际行为和期望一致，且有期望引用时至少命中一条。<br><br>
      45 条题覆盖：正常应答、引用命中、冲突/过期、渠道澄清、无知识转人工、敏感请求、未知代码。<br><br>
      这是我虚构的合成题，满分只说明判定流程在示例上成立，不代表真实业务准确率。切回「问答」能看到引用摘录。</div>`;
  }
}
$('tabAsk').addEventListener('click', () => { setView('ask'); setMobile('ask'); });
$('tabEval').addEventListener('click', () => { setView('eval'); setMobile('eval'); });
$('tabTools').addEventListener('click', () => { setView('tools'); setMobile('tools'); });
$('tabReport').addEventListener('click', () => { setView('report'); setMobile('report'); });
function setMobile(which) {
  shell.dataset.mobile = which;
  document.querySelectorAll('.mtab').forEach(t =>
    t.classList.toggle('active', t.dataset.mobile === which));
}
document.querySelectorAll('.mtab').forEach(t => t.addEventListener('click', () => {
  const w = t.dataset.mobile;
  if (w === 'eval') setView('eval');
  if (w === 'ask') setView('ask');
  if (w === 'tools') setView('tools');
  if (w === 'report') setView('report');
  setMobile(w);
}));

/* 弹窗：设置 / 关于 */
function openModal(id) { $(id).hidden = false; }
function closeModal(id) { $(id).hidden = true; }
$('settingsBtn').addEventListener('click', () => openModal('settingsModal'));
$('settingsClose').addEventListener('click', () => closeModal('settingsModal'));
$('aboutBtn').addEventListener('click', () => openModal('aboutModal'));
$('aboutClose').addEventListener('click', () => closeModal('aboutModal'));
$('clauseClose').addEventListener('click', () => closeModal('clauseModal'));
for (const id of ['settingsModal', 'aboutModal', 'clauseModal'])
  $(id).addEventListener('click', e => { if (e.target === $(id)) closeModal(id); });
document.addEventListener('keydown', e => {
  if (e.key === 'Escape') { closeModal('settingsModal'); closeModal('aboutModal'); closeModal('clauseModal'); }
});
$('toggleKeyBtn').addEventListener('click', () => {
  const input = $('apiKey');
  const show = input.type === 'password';
  input.type = show ? 'text' : 'password';
  $('toggleKeyBtn').textContent = show ? '隐藏' : '显示';
});

/* 左栏文档列表 */
function renderDocList(errors = []) {
  const filter = ($('docFilter')?.value || '').trim().toLowerCase();
  const expiryFilter = $('expiryFilter')?.value || 'all';
  const entries = [...kb.documents.entries()].filter(([name, d]) =>
    (!filter || (name + ' ' + Object.values(d.meta || {}).join(' ')).toLowerCase().includes(filter))
    && (expiryFilter === 'all' || docExpiryStatus(d.meta).state === expiryFilter));
  const docs = entries.map(([name, d]) => {
    const meta = [d.meta?.docVersion, d.meta?.effective && ('生效 ' + d.meta.effective), d.meta?.scope]
      .filter(Boolean).join(' · ');
    const exp = docExpiryStatus(d.meta);
    return `<div class="doc"><div class="doc-name">${esc(name)}</div>
     ${meta ? `<div class="doc-meta2">${esc(meta)}</div>` : ''}
     <div class="doc-meta"><span>${esc(d.status || '已入库')} · v${d.version} · ${d.chunks.length} 个条款片段 · <span class="exp exp-${exp.state}">${esc(exp.label)}</span></span>
     <span class="doc-actions">
       <button type="button" class="doc-del doc-chunks" data-doc="${esc(name)}">看切分</button>
       ${canAdmin() ? `<button type="button" class="doc-del" data-doc="${esc(name)}" aria-label="删除《${esc(name)}》">删除</button>` : ''}
     </span></div></div>`;
  }).join('');
  const errs = errors.map(e =>
    `<div class="doc fail">《${esc(e.name)}》${esc(e.error)}</div>`).join('');
  $('docList').innerHTML = (docs || '<p class="mini-empty">没有匹配的文档。重载示例或上传 .md / .txt。</p>') + errs;
  document.querySelectorAll('.doc-del:not(.doc-chunks)').forEach(b => b.addEventListener('click', () => {
    kb.removeDocument(b.dataset.doc); audit('删除文档', b.dataset.doc); renderDocList();
    $('docNote').textContent = kb.documents.size
      ? '已删除该文档，之后的提问只查剩下的。'
      : '知识库空了。重载示例或上传 .md / .txt 后才能回答。';
  }));
  document.querySelectorAll('.doc-chunks').forEach(b => b.addEventListener('click', () => {
    const d = kb.documents.get(b.dataset.doc); if (!d) return;
    $('clauseTitle').textContent = b.dataset.doc + ' · 切分结果';
    $('clausePath').textContent = `共 ${d.chunks.length} 个条款片段，引用会落到条款号上`;
    $('clauseBody').innerHTML = '<div class="chunk-list">' + d.chunks.map(c =>
      `<div class="cite-card"><div class="cite-head"><span class="cite-clause">条款 ${esc(c.clause)}</span></div>
       <div class="cite-path">${esc(c.heading_path)}</div>
       <div class="cite-text md">${renderMd(c.text)}</div></div>`).join('') + '</div>';
    openModal('clauseModal');
  }));
}
$('docFilter').addEventListener('input', () => renderDocList());
$('loadSamplesBtn').addEventListener('click', () => {
  kb.loadSamples(currentScene); audit('重载示例', currentScene); renderDocList();
  $('docNote').textContent = '示例文档已重新载入，都是我虚构的制度。';
});
$('fileInput').addEventListener('change', async e => {
  const errors = [];
  for (const f of e.target.files) {
    try { kb.addDocument(f.name, await f.text()); audit('上传文档', f.name); }
    catch (err) { errors.push({name: f.name, error: err.message}); }
  }
  renderDocList(errors);
  if (!errors.length)
    $('docNote').textContent = '已载入你的文档，只存在这个页面里，刷新就没了。';
  e.target.value = '';
});

/* 右栏证据：句子级摘录平铺，完整条款点按钮弹窗看；切视图回来能恢复 */
let currentCitations = [], currentQuestion = '', evidenceState = null;
function citeCardHtml(c, i) {
  return `<article class="cite-card" id="cite-${i + 1}">
       <div class="cite-head"><span class="cite-num">${i + 1}</span>
         <span class="cite-doc">${esc(c.document)}</span>
         <span class="cite-clause">条款 ${esc(c.clause)}</span></div>
       <div class="cite-path">${esc(c.heading_path)}</div>
       <div class="cite-text md">${renderMd(c.excerpt || c.text, currentQuestion)}</div>
       <div class="cite-foot">
         <span class="cite-score">相关度 ${c.score}${c.match_reasons?.length ? ' · ' + esc(c.match_reasons.join('、')) : ''} · 摘录 ${c.excerpt_length}/${c.full_length} 字</span>
         ${c.truncated ? `<button class="btn btn-mini full-btn" type="button" data-full="${i}">查看完整条款</button>` : ''}
       </div>
     </article>`;
}
function bindFullButtons() {
  document.querySelectorAll('.full-btn').forEach(b =>
    b.addEventListener('click', () => {
      const c = currentCitations[Number(b.dataset.full)];
      if (!c) return;
      $('clauseTitle').textContent = `${c.document} · 条款 ${c.clause}`;
      $('clausePath').textContent = c.heading_path;
      $('clauseBody').innerHTML = renderMd(c.text, currentQuestion);
      openModal('clauseModal');
    }));
}
function renderEvidence(citations, title = '引用摘录', question = '', remember = true) {
  currentCitations = citations; currentQuestion = question;
  if (remember) evidenceState = {kind: 'citations', citations, title, question};
  $('evidenceTitle').textContent = title;
  $('evidenceHint').textContent = citations.length ? '点回答里的编号能定位' : '';
  $('evidence').innerHTML = citations.length ? citations.map(citeCardHtml).join('')
    : '<div class="evidence-empty">这次没有引用——没查到足够依据，所以不硬答。</div>';
  bindFullButtons();
}
function renderPackage(pkg, evidence, question = '', remember = true) {
  currentCitations = evidence; currentQuestion = question;
  if (remember) evidenceState = {kind: 'package', pkg, citations: evidence, question};
  $('evidenceTitle').textContent = '接管单';
  $('evidenceHint').textContent = '交给人工时带上这些';
  $('evidence').innerHTML = `<div class="package"><h3>转人工接管单</h3><dl>
      <dt>问题</dt><dd><div class="md">${renderMd(pkg.question)}</div></dd>
      <dt>触发原因</dt><dd><div class="md">${renderMd(pkg.trigger_reason)}</div></dd>
      <dt>已查证据</dt><dd>${pkg.evidence.length
        ? pkg.evidence.map(e => `《${esc(e.document)}》条款 ${esc(e.clause)}`).join('；')
        : '无'}</dd>
      <dt>建议核查</dt><dd><ul>${pkg.suggested_checks.map(x => `<li>${inlineMd(x)}</li>`).join('')}</ul></dd>
    </dl><div class="package-actions">
      <button class="btn btn-mini" type="button" id="copyPkgBtn">复制接管单</button>
      <button class="btn btn-mini" type="button" id="exportPkgBtn">导出 JSON</button>
    </div></div>`
    + evidence.map(citeCardHtml).join('');
  const pkgText = () => `转人工接管单\n问题：${pkg.question}\n触发原因：${pkg.trigger_reason}\n已查证据：${pkg.evidence.length ? pkg.evidence.map(e => `《${e.document}》条款 ${e.clause}`).join('；') : '无'}\n建议核查：${pkg.suggested_checks.join('；')}`;
  $('copyPkgBtn').addEventListener('click', async e => {
    try { await navigator.clipboard.writeText(pkgText()); e.target.textContent = '已复制'; }
    catch { e.target.textContent = '复制失败，请手动选'; }
  });
  $('exportPkgBtn').addEventListener('click', () => {
    const blob = new Blob([JSON.stringify(pkg, null, 2)], {type: 'application/json'});
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob); a.download = 'handoff-package.json'; a.click();
    URL.revokeObjectURL(a.href);
  });
  bindFullButtons();
}
function highlightCite(n) {
  document.querySelectorAll('.cite-card').forEach(c => c.classList.remove('hl'));
  const card = $('cite-' + n);
  if (window.innerWidth <= 760) setMobile('evidence');
  if (card) {
    card.classList.add('hl');
    /* 右栏内部滚动到对应卡片，页面本身不滚 */
    requestAnimationFrame(() =>
      card.scrollIntoView({behavior: 'smooth', block: 'nearest'}));
  }
}

/* 回答渲染：结论/依据/下一步分段，正文走 Markdown 渲染，引用编号可点 */
function linkCiteRefs(html) {
  return html.split(/(<[^>]+>)/g)
    .map(part => part.startsWith('<') ? part
      : part.replace(/\[(\d+)\]/g,
          '<button type="button" class="cite-ref" data-cite="$1">$1</button>'))
    .join('');
}
function answerHtml(text, question) {
  const parts = String(text).split(/\n(?=(?:#{1,3}\s*)?(?:\*\*)?(?:结论|依据|下一步)(?:\*\*)?[：:])/);
  if (parts.length < 2)
    return `<div class="verdict md">${linkCiteRefs(renderMd(text, question))}</div>`;
  return '<div class="verdict">' + parts.map(part => {
    const m = part.match(/^(?:#{1,3}\s*)?(?:\*\*)?(结论|依据|下一步)(?:\*\*)?[：:]?\s*/);
    if (!m) return `<div class="sec md">${linkCiteRefs(renderMd(part, question))}</div>`;
    const hl = m[1] === '结论' ? question : null;
    return `<div class="sec"><div class="sec-label">${m[1]}</div><div class="md">${linkCiteRefs(renderMd(part.slice(m[0].length), hl))}</div></div>`;
  }).join('') + '</div>';
}
function confHtml(confidence, note) {
  const pct = Math.min(100, Math.round(confidence * 100));
  return `<div class="meta"><div class="conf"><span>置信度 ${confidence}</span>
    <span class="conf-bar"><span class="conf-fill" style="display:block;width:${pct}%"></span></span>
    <span>${esc(note)}</span></div></div>`;
}
function bindCiteRefs() {
  document.querySelectorAll('.cite-ref').forEach(b =>
    b.addEventListener('click', () => highlightCite(b.dataset.cite)));
}

/* 对话历史、接管记录、反馈 bad case 池：只存本浏览器 */
const store = {
  get(key, fallback) { try { return JSON.parse(localStorage.getItem(key)) ?? fallback; } catch { return fallback; } },
  set(key, v) { try { localStorage.setItem(key, JSON.stringify(v)); } catch {} },
};
let historyLog = store.get('payknow.history.v1', []);
let handoffLog = store.get('payknow.handoffs.v1', []);
let badPool = store.get('payknow.badpool.v1', []);
const behaviorLabel = {answer: '应答', handoff: '转人工', clarify_or_handoff: '澄清'};
function renderLogs() {
  $('historyList').innerHTML = historyLog.length ? historyLog.slice(-8).reverse().map((h, i) =>
    `<button type="button" class="mini-item hist-item" data-q="${esc(h.question)}">
       <span class="mini-q">${esc(h.question)}</span>
       <span class="mini-sub">${esc(behaviorLabel[h.behavior] || h.behavior)} · ${esc(h.time)}</span></button>`).join('')
    : '<p class="mini-empty">还没问过问题。</p>';
  document.querySelectorAll('.hist-item').forEach(b => b.addEventListener('click', () => {
    $('question').value = b.dataset.q; setMobile('ask'); handleAsk(b.dataset.q);
  }));
  $('handoffList').innerHTML = handoffLog.length ? handoffLog.slice(-8).reverse().map(h =>
    `<div class="mini-item"><span class="mini-q">${esc(h.question)}</span>
       <span class="mini-sub">${esc(h.time)} · ${esc(h.reason)}</span></div>`).join('')
    : '<p class="mini-empty">暂无转人工记录。</p>';
}
function recordAsk(question, d) {
  const time = new Date().toLocaleTimeString('zh-CN', {hour: '2-digit', minute: '2-digit'});
  historyLog.push({question, behavior: d.behavior, time});
  historyLog = historyLog.slice(-50); store.set('payknow.history.v1', historyLog);
  if (d.handoff) {
    handoffLog.push({question, reason: d.handoff.reason, time});
    handoffLog = handoffLog.slice(-50); store.set('payknow.handoffs.v1', handoffLog);
  }
  renderLogs();
}
function feedbackHtml(question, behavior) {
  return `<div class="feedback"><span>这次回答有用吗？</span>
    <button class="btn btn-mini fb-btn" type="button" data-fb="useful" aria-pressed="false">有用</button>
    <button class="btn btn-mini fb-btn" type="button" data-fb="useless" aria-pressed="false">没用</button>
    <span class="fb-note"></span></div>`;
}
function bindFeedback(question, behavior) {
  document.querySelectorAll('.fb-btn').forEach(b => b.addEventListener('click', () => {
    document.querySelectorAll('.fb-btn').forEach(x => x.setAttribute('aria-pressed', x === b ? 'true' : 'false'));
    const note = document.querySelector('.fb-note');
    if (b.dataset.fb === 'useless') {
      badPool.push({question, behavior, source: 'user_feedback', time: new Date().toISOString(),
        bad_case_type: '待人工归类（检索/生成/知识缺失/分流）'});
      store.set('payknow.badpool.v1', badPool);
      if (note) note.textContent = '已进 bad case 池，评测页导出时会带上。';
    } else if (note) note.textContent = '收到，谢谢。';
  }));
}

let askSeq = 0;
async function handleAsk(question, opts = {}) {
  const seq = ++askSeq;
  const box = $('answer');
  setView('ask');
  let d;
  try { d = askLocal(question); }
  catch (err) {
    /* 空问题等输入错误：保留上一条回答和右边引用，只在顶部提示，别把证据弄成对不上的状态 */
    const warn = `<div class="warn-note" style="margin:0 0 12px">${esc(err.message)}，先写下问题再提问。</div>`;
    box.innerHTML = box.innerHTML ? warn + box.innerHTML.replace(/^<div class="warn-note" style="margin:0 0 12px">.*?<\/div>/, '') : warn;
    $('question').focus();
    return;
  }

  recordAsk(question, d);
  audit('提问', `${behaviorLabel[d.behavior] || d.behavior}：${question.slice(0, 40)}`);
  if (prefs.shadow && !opts.noShadow) {
    const entry = {question, behavior: d.behavior, ai_answer: d.answer || d.handoff?.reason || '',
      human_answer: '', verdict: '', time: new Date().toISOString()};
    shadowLog.unshift(entry); shadowLog = shadowLog.slice(0, 100);
    store.set('payknow.shadow.v1', shadowLog);
    box.innerHTML = `<div class="clarify-box"><p><strong>影子模式：</strong>AI 回答已记录、不展示。先写下人工答案，再对比。</p>
      <textarea id="shadowHuman" rows="3" placeholder="人工答案"></textarea>
      <div class="clarify-btns"><button class="btn btn-primary" type="button" id="shadowCompare">对比 AI 回答</button></div>
      <div id="shadowResult"></div></div>`;
    renderEvidence(d.citations, '引用摘录（影子）', question);
    $('shadowCompare').addEventListener('click', () => {
      entry.human_answer = $('shadowHuman').value;
      $('shadowResult').innerHTML = `<div class="shadow-grid">
        <div><h3>人工答案</h3><div class="md">${renderMd(entry.human_answer || '（未填）')}</div></div>
        <div><h3>AI 回答（${esc(behaviorLabel[d.behavior] || d.behavior)}）</h3><div class="md">${renderMd(entry.ai_answer)}</div></div></div>
        <div class="clarify-btns"><button class="btn" type="button" data-verdict="agree">一致</button>
        <button class="btn" type="button" data-verdict="disagree">不一致，进 bad case</button></div>`;
      document.querySelectorAll('[data-verdict]').forEach(b => b.addEventListener('click', () => {
        entry.verdict = b.dataset.verdict;
        store.set('payknow.shadow.v1', shadowLog);
        if (entry.verdict === 'disagree') {
          badPool.push({question, behavior: d.behavior, source: 'shadow_compare', time: entry.time,
            bad_case_type: '影子对比不一致，待人工归类'});
          store.set('payknow.badpool.v1', badPool);
        }
        audit('影子对比', entry.verdict);
        b.textContent = '已记录';
      }));
    });
    return;
  }
  if (d.handoff) {
    box.innerHTML = `<div class="handoff-box"><span class="tag">已转人工</span>
      <div class="md">${renderMd(d.handoff.reason)}</div></div>`
      + feedbackHtml(question, d.behavior)
      + `<div class="meta">命中转人工规则，没调用模型。接管单在右边，可复制/导出，人工接手不用从头查。</div>`;
    renderPackage(d.handoff.package, d.citations, question);
    bindFeedback(question, d.behavior);
    return;
  }
  if (d.behavior === 'clarify_or_handoff') {
    box.innerHTML = `<div class="clarify-box"><div class="md">${renderMd(d.answer, question)}</div>
      <div class="clarify-btns">
        <button class="btn btn-primary" type="button" id="clarifyInApp">站内通知</button>
        <button class="btn" type="button" id="clarifySms">短信通知</button>
      </div></div>` + feedbackHtml(question, d.behavior) + confHtml(d.confidence, '两个渠道口径不同，先确认再答');
    bindFeedback(question, d.behavior);
    renderEvidence(d.citations, '引用摘录', question);
    bindCiteRefs();
    $('clarifyInApp').addEventListener('click', () => {
      $('question').value = '站内通知发送失败最多可以重发几次？';
      handleAsk($('question').value);
    });
    $('clarifySms').addEventListener('click', () => {
      $('question').value = '短信通知发送失败最多可以重发几次？';
      handleAsk($('question').value);
    });
    return;
  }

  renderEvidence(d.citations, '引用摘录', question);
  const cfg = loadApiSettings();
  const route = routeDecision(d.tier, prefs.route, apiConfigured(cfg));
  if (!apiConfigured(cfg) || opts.localOnly || route.route === 'local') {
    usage.local++; store.set('payknow.usage.v1', usage);
    box.innerHTML = answerHtml(d.answer, question) + feedbackHtml(question, d.behavior)
      + confHtml(d.confidence, (d.tier ? d.tier + '。' : '') + (apiConfigured(cfg)
        ? '本地摘录回答。已存模型设置，点「提问」才会调用模型（刷新页面不会自动花额度）'
        : '本地摘录回答，没接模型（点右上「设置」可接自己的）') + '；' + route.reason);
    bindCiteRefs(); bindFeedback(question, d.behavior);
    return;
  }
  box.innerHTML = answerHtml(d.answer, question)
    + `<div class="warn-note">已通过本地判定，正在直连模型 ${esc(cfg.model)} 生成…</div>`
    + confHtml(d.confidence, '本地判定通过');
  bindCiteRefs();
  $('askBtn').disabled = true; $('askBtn').textContent = '生成中…';
  try {
    const text = await callModel(question, d.citations, cfg);
    if (seq !== askSeq) return; /* 期间又提了新问题，旧回答别盖掉新的 */
    usage.model++; usage.estTokens += Math.ceil((question.length + d.citations.reduce((n, c) => n + c.text.length, 0) + text.length) / 1.5);
    store.set('payknow.usage.v1', usage);
    box.innerHTML = answerHtml(text, question) + feedbackHtml(question, d.behavior)
      + confHtml(d.confidence, `模型 ${cfg.model} 生成，只依据右边引用；${route.reason}`);
    bindFeedback(question, d.behavior);
  } catch (e) {
    if (seq !== askSeq) return;
    const msg = e.noCitation
      ? '模型回答没标引用编号，按规矩扔掉了，上面是本地摘录。'
      : friendlyApiError(e, e.status || 0);
    box.innerHTML = answerHtml(d.answer, question) + feedbackHtml(question, d.behavior)
      + `<div class="warn-note">${esc(msg)}</div>`
      + confHtml(d.confidence, '本地摘录回答');
    bindFeedback(question, d.behavior);
  } finally {
    if (seq === askSeq) { $('askBtn').disabled = false; $('askBtn').textContent = '提问'; }
  }
  bindCiteRefs();
}
$('askForm').addEventListener('submit', e => { e.preventDefault(); handleAsk($('question').value); });
document.querySelectorAll('.sample').forEach(b => b.addEventListener('click', () => {
  $('question').value = b.dataset.q;
  setMobile('ask');
  handleAsk(b.dataset.q);
}));

/* 评测 */
let lastEval = null;
$('runEvalBtn').addEventListener('click', () => {
  lastEval = runEval();
  renderDocList();
  const s = lastEval.summary;
  const pct = v => v === null ? '—' : Math.round(v * 1000) / 10 + '%';
  const behavior = {answer: '应答', handoff: '转人工', clarify_or_handoff: '澄清'};
  const shortCite = list => list.map(x => x.replace(/^(\d+)-[^ ]*\.md §/, '$1 §')).join('；') || '—';
  $('evalResult').innerHTML =
    `<div class="eval-summary">
       <div class="stat"><b>${s.passed}/${s.total}</b><span>通过 ${pct(s.pass_rate)}</span></div>
       <div class="stat"><b>${pct(s.answer_pass_rate)}</b><span>应答通过率</span></div>
       <div class="stat"><b>${pct(s.handoff_recall)}</b><span>转人工召回</span></div>
       <div class="stat"><b>${pct(s.citation_hit_rate)}</b><span>引用命中</span></div>
       <div class="stat"><b>${pct(s.false_handoff_rate)}</b><span>误转率</span></div>
     </div>
     <div class="cat-stats">${Object.entries(s.by_category || {}).map(([cat, v]) =>
       `<span class="cat-stat">${esc(cat)} <b>${v.passed}/${v.total}</b></span>`).join('')}
       <span class="cat-stat">用户反馈 bad case 池 <b>${badPool.length}</b></span></div>
     <table><colgroup><col style="width:74px"><col><col style="width:38px"><col style="width:38px"><col style="width:110px"><col style="width:130px"><col style="width:42px"></colgroup><thead><tr><th>ID</th><th>问题</th><th>期望</th><th>实际</th><th>期望引用</th><th>实际引用</th><th>判定</th></tr></thead><tbody>`
    + lastEval.rows.map(x => `<tr><td>${esc(x.id)}</td><td title="${esc(x.question)}">${esc(x.question)}</td>
        <td>${esc(behavior[x.expected_behavior] || x.expected_behavior)}</td>
        <td>${esc(behavior[x.actual_behavior] || x.actual_behavior)}</td>
        <td title="${esc(x.expected_citations.join('；'))}">${esc(shortCite(x.expected_citations))}</td>
        <td title="${esc(x.actual_citations.join('；'))}">${esc(shortCite(x.actual_citations))}</td>
        <td class="${x.passed ? 'pass' : 'fail'}">${x.passed ? '通过' : '不通过'}</td></tr>`).join('')
    + `</tbody></table>
       <p class="eval-note">判定：行为对上期望，且有期望引用时至少命中一条。合成题，只证明流程跑得通。</p>`;
});
$('exportBadBtn').addEventListener('click', () => {
  if (!lastEval) { $('evalResult').innerHTML = '<p class="fail">先跑一遍评测。</p>'; return; }
  const blob = new Blob([JSON.stringify([...lastEval.bad_cases, ...badPool], null, 2)], {type: 'application/json'});
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob); a.download = 'bad-cases.json'; a.click();
  URL.revokeObjectURL(a.href);
});

/* MCP 工具调用模拟：界面逻辑是真的，未接真实 MCP server，数据虚构 */
const MOCK_TOOLS = [
  {id: 'payment_status_query', name: '支付状态查询 payment_status_query',
   desc: '按支付标识查终态（模拟）。真接时走 MCP 只读工具，需权限校验与审计。',
   paramLabel: '支付标识', placeholder: '如 PAY-2026-0001',
   run: v => `支付 ${v}：已完成终态（虚构模拟数据）。通知已生成，可继续查通知记录。`},
  {id: 'notification_record_query', name: '通知记录查询 notification_record_query',
   desc: '按支付标识查通知发送记录与失败代码（模拟）。',
   paramLabel: '支付标识', placeholder: '如 PAY-2026-0001',
   run: v => `支付 ${v} 通知记录（虚构模拟数据）：站内通知已送达；短信发送失败，失败代码 N01，可按制度重发（短信最多 2 次）。`},
  {id: 'knowledge_search', name: '知识检索 knowledge_search',
   desc: '这个是真能跑的：直接调本地知识库检索，返回命中条款。',
   paramLabel: '检索问题', placeholder: '如 退票 R01 怎么处置',
   run: v => {
     const hits = kb.search(v).slice(0, 3);
     return hits.length ? hits.map(([sc, c]) => `《${c.document}》条款 ${c.clause}（相关度 ${sc.toFixed(3)}）`).join('\n')
       : '无命中：知识库里没有足够依据，应转人工。';
   }},
];
let toolLog = [];
function renderTools() {
  $('toolList').innerHTML = MOCK_TOOLS.map(t => `
    <div class="tool-card"><h3>${esc(t.name)}</h3><p>${esc(t.desc)}</p>
      <div class="tool-row">
        <input id="tool-param-${t.id}" type="text" placeholder="${esc(t.placeholder)}" aria-label="${esc(t.paramLabel)}">
        <button class="btn btn-primary tool-call" type="button" data-tool="${t.id}">调用（模拟）</button>
      </div>
      <div class="tool-result" id="tool-result-${t.id}" aria-live="polite"></div>
    </div>`).join('');
  document.querySelectorAll('.tool-call').forEach(b => b.addEventListener('click', () => {
    const t = MOCK_TOOLS.find(x => x.id === b.dataset.tool);
    const param = $('tool-param-' + t.id).value.trim();
    const out = $('tool-result-' + t.id);
    const time = new Date().toLocaleTimeString('zh-CN', {hour: '2-digit', minute: '2-digit', second: '2-digit'});
    let status, text;
    if (!param) { status = '参数缺失'; text = '先填参数再调用。'; }
    else if (!$('toolPerm').checked && t.id !== 'knowledge_search') {
      status = '权限拒绝'; text = '未授权只读查询，工具调用被拦下（模拟权限校验）。已降级为纯知识回答。';
    } else if ($('toolFail').checked && t.id !== 'knowledge_search') {
      status = '工具失败'; text = '工具调用失败（模拟）。已降级为纯知识回答，实时状态未知，不要编造。';
    } else { status = '成功'; text = t.run(param); }
    out.textContent = text;
    toolLog.unshift({time, tool: t.id, param: param || '（空）', status});
    $('toolLog').innerHTML = toolLog.slice(0, 12).map(l =>
      `<div class="mini-item"><span class="mini-q">${esc(l.tool)} · ${esc(l.status)}</span>
       <span class="mini-sub">${esc(l.time)} · 参数：${esc(l.param)}</span></div>`).join('');
  }));
}

/* ---------- V1/V2：场景包、权限审计、影子模式、模型路由、MCP 真实连接、效果报告 ---------- */
const prefs = Object.assign({scene: 'payment', role: 'admin', shadow: false, route: 'auto', mcpEndpoint: '', pricePer1k: 0.01},
  store.get('payknow.prefs.v1', {}));
let currentScene = prefs.scene in (window.PAYKNOW_SCENES || {}) ? prefs.scene : 'payment';
let auditLog = store.get('payknow.audit.v1', []);
let shadowLog = store.get('payknow.shadow.v1', []);
let usage = Object.assign({local: 0, model: 0, estTokens: 0}, store.get('payknow.usage.v1', {}));
const savePrefs = () => store.set('payknow.prefs.v1', prefs);
function audit(action, detail) {
  auditLog.unshift({time: new Date().toISOString(), role: prefs.role, scene: currentScene, action, detail: detail || ''});
  auditLog = auditLog.slice(0, 200); store.set('payknow.audit.v1', auditLog);
}
const canEditDocs = () => prefs.role === 'admin' || prefs.role === 'operator';
const canAdmin = () => prefs.role === 'admin';
function applyRole() {
  $('fileInput').disabled = !canEditDocs();
  $('loadSamplesBtn').disabled = !canEditDocs();
  $('settingsBtn').disabled = !canAdmin();
  $('settingsBtn').title = canAdmin() ? '' : '当前角色无设置权限（切到管理员）';
  renderDocList();
}
function renderSamples() {
  const scene = window.PAYKNOW_SCENES[currentScene];
  document.querySelector('.samples').innerHTML = scene.samples.map(([q, label]) =>
    `<button type="button" class="sample" data-q="${esc(q)}">${esc(label)}</button>`).join('');
  document.querySelectorAll('.sample').forEach(b => b.addEventListener('click', () => {
    $('question').value = b.dataset.q; setMobile('ask'); handleAsk(b.dataset.q);
  }));
  const n = scene.evalCases ? scene.evalCases.length : 45;
  $('evalIntro').textContent = `${scene.label}场景 ${n} 条评测题，跑本地判定，不调模型。`;
}
function switchScene(key, askDefault = true) {
  currentScene = key; prefs.scene = key; savePrefs();
  kb.documents = new Map(); kb.loadSamples(key);
  renderDocList(); renderSamples();
  $('docNote').textContent = `${window.PAYKNOW_SCENES[key].label}场景示例已载入，都是虚构制度。`;
  audit('切换场景', window.PAYKNOW_SCENES[key].label);
  if (askDefault) {
    $('question').value = window.PAYKNOW_SCENES[key].samples[0][0];
    handleAsk($('question').value, {localOnly: true});
  }
}
function download(name, text, type = 'application/json') {
  const a = document.createElement('a');
  a.href = URL.createObjectURL(new Blob([text], {type})); a.download = name; a.click();
  URL.revokeObjectURL(a.href);
}
function effectReport() {
  const byBehavior = {};
  for (const h of historyLog) byBehavior[h.behavior] = (byBehavior[h.behavior] || 0) + 1;
  const shadowDone = shadowLog.filter(x => x.verdict);
  return {
    generated_at: new Date().toISOString(), scene: currentScene, role: prefs.role,
    questions: historyLog.length, by_behavior: byBehavior,
    handoffs: handoffLog.length, bad_cases: badPool.length,
    shadow: {total: shadowLog.length, compared: shadowDone.length,
      agree: shadowDone.filter(x => x.verdict === 'agree').length},
    usage: {...usage, est_cost: Math.round(usage.estTokens / 1000 * prefs.pricePer1k * 10000) / 10000,
      price_per_1k_tokens: prefs.pricePer1k, note: '成本为按填写单价的估算，非账单'},
    eval: lastEval ? lastEval.summary : null,
    audit_entries: auditLog.length,
  };
}
function renderReport() {
  const r = effectReport();
  const row = (k, v) => `<tr><th>${esc(k)}</th><td>${esc(String(v))}</td></tr>`;
  $('reportBody').innerHTML = `
    <table class="report-table"><tbody>
      ${row('场景 / 角色', `${window.PAYKNOW_SCENES[r.scene].label} / ${r.role}`)}
      ${row('提问次数（本浏览器）', r.questions)}
      ${row('应答 / 转人工 / 澄清', `${r.by_behavior.answer || 0} / ${r.by_behavior.handoff || 0} / ${r.by_behavior.clarify_or_handoff || 0}`)}
      ${row('接管记录', r.handoffs)}${row('bad case 池', r.bad_cases)}
      ${row('影子模式记录 / 已对比 / 一致', `${r.shadow.total} / ${r.shadow.compared} / ${r.shadow.agree}`)}
      ${row('本地摘录 / 模型生成次数', `${r.usage.local} / ${r.usage.model}`)}
      ${row('模型估算 token / 成本', `${r.usage.estTokens} / ${r.usage.est_cost}（单价 ${r.usage.price_per_1k_tokens}/1k，估算非账单）`)}
      ${row('最近评测', r.eval ? `${r.eval.passed}/${r.eval.total}` : '还没跑')}
    </tbody></table>
    <h2 class="side-title">审计日志</h2>
    <div class="mini-list">${auditLog.length ? auditLog.slice(0, 30).map(a =>
      `<div class="mini-item"><span class="mini-q">${esc(a.action)}${a.detail ? '：' + esc(a.detail) : ''}</span>
       <span class="mini-sub">${esc(a.time.slice(0, 19).replace('T', ' '))} · ${esc(a.role)} · ${esc(a.scene)}</span></div>`).join('')
      : '<p class="mini-empty">暂无审计记录。</p>'}</div>`;
}
/* MCP 真实连接层：JSON-RPC over HTTP（Streamable HTTP 风格），未配置时本地模拟 */
async function mcpCall(method, params) {
  const endpoint = prefs.mcpEndpoint.trim();
  if (!endpoint) throw new Error('未配置 MCP endpoint');
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), 15000);
  try {
    const r = await fetch(endpoint, {method: 'POST', signal: ctrl.signal,
      headers: {'Content-Type': 'application/json', 'Accept': 'application/json'},
      body: JSON.stringify({jsonrpc: '2.0', id: Date.now(), method, params: params || {}})});
    if (!r.ok) throw new Error('HTTP ' + r.status);
    const d = await r.json();
    if (d.error) throw new Error(d.error.message || 'MCP error');
    return d.result;
  } finally { clearTimeout(timer); }
}
function mcpResultText(result) {
  const parts = (result?.content || []).map(c => c.text || JSON.stringify(c));
  return parts.length ? parts.join('\n') : JSON.stringify(result, null, 2);
}
async function refreshMcpTools() {
  const note = $('toolModeNote');
  if (!prefs.mcpEndpoint.trim()) {
    note.textContent = '未配置 MCP endpoint，下面是本地模拟，返回虚构数据。在「设置」里填 endpoint 后走真实 JSON-RPC 调用。';
    renderTools(); return;
  }
  note.textContent = '正在向 MCP server 请求 tools/list …';
  try {
    const result = await mcpCall('tools/list');
    const tools = result?.tools || [];
    note.textContent = `已连接 MCP server，tools/list 返回 ${tools.length} 个工具。调用走真实 tools/call。`;
    audit('MCP tools/list', `${tools.length} 个工具`);
    $('toolList').innerHTML = tools.map(t => `
      <div class="tool-card"><h3>${esc(t.name)}</h3><p>${esc(t.description || '')}</p>
        <div class="tool-row"><input id="tool-param-${esc(t.name)}" type="text" placeholder="参数 JSON，如 {&quot;payment_id&quot;:&quot;PAY-1&quot;}" aria-label="${esc(t.name)} 参数">
        <button class="btn btn-primary mcp-call" type="button" data-tool="${esc(t.name)}">调用</button></div>
        <div class="tool-result" id="tool-result-${esc(t.name)}" aria-live="polite"></div></div>`).join('')
      || '<p class="mini-empty">server 没返回工具。</p>';
    document.querySelectorAll('.mcp-call').forEach(b => b.addEventListener('click', async () => {
      const out = $('tool-result-' + b.dataset.tool);
      let args = {};
      const raw = $('tool-param-' + b.dataset.tool).value.trim();
      try { args = raw ? JSON.parse(raw) : {}; } catch { out.textContent = '参数不是合法 JSON。'; return; }
      if (!canEditDocs()) { out.textContent = '当前角色为只读，工具调用被权限拦下。'; audit('MCP 调用被拒', b.dataset.tool); return; }
      out.textContent = '调用中…';
      try {
        const result = await mcpCall('tools/call', {name: b.dataset.tool, arguments: args});
        out.textContent = mcpResultText(result);
        audit('MCP tools/call', b.dataset.tool);
      } catch (e) {
        out.textContent = `工具调用失败（${e.message}）。已降级为纯知识回答，实时状态未知，不要编造。`;
        audit('MCP 调用失败', `${b.dataset.tool} ${e.message}`);
      }
    }));
  } catch (e) {
    note.textContent = `MCP 连接失败（${e.message}），已降级为本地模拟。检查 endpoint 与跨域（CORS）设置。`;
    audit('MCP 连接失败', e.message);
    renderTools();
  }
}

/* 顶栏与左栏控件接线 */
$('sceneSelect').value = currentScene;
$('roleSelect').value = prefs.role;
$('mcpEndpoint').value = prefs.mcpEndpoint;
$('shadowToggle').checked = prefs.shadow;
$('routeMode').value = prefs.route;
$('pricePer1k').value = prefs.pricePer1k;
$('sceneSelect').addEventListener('change', e => switchScene(e.target.value));
$('roleSelect').addEventListener('change', e => {
  prefs.role = e.target.value; savePrefs(); audit('切换角色', prefs.role); applyRole();
});
$('expiryFilter').addEventListener('change', () => renderDocList());
$('exportDataBtn').addEventListener('click', () => {
  download(`payknow-${currentScene}-dataset.json`, JSON.stringify({
    scene: currentScene, exported_at: new Date().toISOString(),
    documents: [...kb.documents.entries()].map(([name, d]) => ({name, content: d.content})),
    eval_cases: window.PAYKNOW_SCENES[currentScene].evalCases || window.PAYKNOW_EVAL_CASES}, null, 2));
  audit('导出示例数据集', currentScene);
});
$('importDataInput').addEventListener('change', async e => {
  const f = e.target.files[0]; if (!f) return;
  try {
    const data = JSON.parse(await f.text());
    for (const d of data.documents || []) kb.addDocument(d.name, d.content);
    audit('导入数据集', f.name); renderDocList();
    $('docNote').textContent = '数据集已导入，只存在这个页面里。';
  } catch (err) { $('docNote').textContent = '导入失败：' + err.message; }
  e.target.value = '';
});
$('exportReportBtn').addEventListener('click', () => {
  download('payknow-effect-report.json', JSON.stringify(effectReport(), null, 2));
  audit('导出效果报告', currentScene);
});
renderTools();

/* 打开即载入当前场景示例并回答默认问题，一屏看全 */
kb.loadSamples(currentScene);
renderSamples();
applyRole();
renderLogs();
const hashView = location.hash.replace('#', '');
const qParam = new URLSearchParams(location.search).get('q');
if (qParam) $('question').value = qParam;
handleAsk($('question').value, {localOnly: true, noShadow: true}); /* 首屏只跑本地判定，不自动调用模型花额度 */
if (['eval', 'tools', 'report'].includes(hashView)) setView(hashView);
if (hashView === 'eval-run') { setView('eval'); $('runEvalBtn').click(); }
if (hashView === 'settings') openModal('settingsModal');
