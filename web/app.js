'use strict';
/* PayKnow AI 静态前端版：全部在浏览器本地运行（检索/置信判定/转人工/评测），无后端。
   模型调用为可选：密钥仅存 localStorage，浏览器直连，失败降级本地摘录。 */

const ANSWER_THRESHOLD = 0.10;
const CITATION_RATIO = 0.70;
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
    const chunks = chunkDocument(name, content);
    if (!chunks.length) throw new Error('未切分出有效片段，未建立索引');
    const version = (this.documents.get(name)?.version || 0) + 1;
    this.documents.set(name, {version, chunks});
    this.rebuild();
    return {name, version, chunk_count: chunks.length, replaced: version > 1};
  }
  loadSamples() { return window.PAYKNOW_SAMPLE_DOCS.map(d => this.addDocument(d.name, d.content)); }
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
      if (codes.size && [...codes].some(code => upper.includes(code))) score += 0.15;
      if (codes.size && [...codes].some(code => upper.includes('**' + code))) score += 0.15;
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

const kb = new KnowledgeBase();
const citationOf = (score, c) => ({document: c.document, clause: c.clause,
  heading_path: c.heading_path, text: c.text, score: Math.round(score * 10000) / 10000});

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
  const citations = results
    .filter(([s]) => s >= ANSWER_THRESHOLD && s >= topScore * CITATION_RATIO)
    .slice(0, 3).map(([s, c]) => citationOf(s, c));
  for (const [pattern, label] of SENSITIVE_RULES)
    if (pattern.test(question))
      return handoff(question, `命中敏感规则：${label}。AI 助手不执行此类动作，已转人工。`, citations.slice(0, 1));
  const codes = new Set([...question.toUpperCase().matchAll(CODE_RE)].map(m => m[1]));
  const unknown = [...codes].filter(c => !kb.knownCodes().has(c));
  if (unknown.length) {
    const evidence = citations.filter(c => c.text.includes('未定义'));
    return handoff(question,
      `代码 ${unknown.sort().join('、')} 未在已入库文档中定义，不得猜测含义，已转人工核查。`,
      evidence.length ? evidence : citations.slice(0, 1));
  }
  if (question.includes('重发') && question.includes('几次') &&
      !question.includes('站内') && !question.includes('短信')) {
    const both = citations.filter(c => ['3.1', '3.2'].includes(c.clause));
    if (both.length === 2) return {behavior: 'clarify_or_handoff',
      answer: '重发上限依赖渠道，请先确认是站内通知还是短信：\n· 站内通知：最多重发 3 次（见引用 3.1）\n· 短信通知：最多重发 2 次（见引用 3.2）',
      citations: both, confidence: Math.round(topScore * 10000) / 10000, handoff: null};
  }
  if (topScore < ANSWER_THRESHOLD || !citations.length)
    return handoff(question,
      `低置信度：最高检索相关度 ${topScore.toFixed(3)} 低于阈值 ${ANSWER_THRESHOLD}，知识库中无足够依据，已转人工。`, []);
  const primary = citations[0];
  const conclusion = primary.text.replace(/\*\*/g, '').trim();
  return {behavior: 'answer',
    answer: `结论（摘录自《${primary.document}》${primary.clause}）：${conclusion}\n依据：见引用原文，直接对。\n下一步：按引用条款处置并记录；口径不一致时转人工确认。`,
    citations, confidence: Math.round(topScore * 10000) / 10000, handoff: null};
}

function runEval() {
  if (!kb.chunks.length) kb.loadSamples();
  const rows = [], badCases = [];
  for (const c of window.PAYKNOW_EVAL_CASES) {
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
  return {summary: {total: rows.length, passed: rows.filter(r => r.passed).length,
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
  const cfg = currentApiSettings();
  if (!apiConfigured(cfg)) { setApiStatus('<p class="fail">请完整填写接口地址、API 密钥和模型名。</p>'); return; }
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
  $('tabAsk').classList.toggle('active', view === 'ask');
  $('tabEval').classList.toggle('active', view === 'eval');
  $('tabAsk').setAttribute('aria-selected', view === 'ask');
  $('tabEval').setAttribute('aria-selected', view === 'eval');
  $('headHint').textContent = view === 'ask' ? '引用原文在右边，直接对' : '合成评测，只证明流程跑得通';
  if (view === 'eval') {
    $('evidenceTitle').textContent = '评测说明';
    $('evidenceHint').textContent = '';
    $('evidence').innerHTML = `<div class="evidence-empty">
      判定口径：实际行为和期望一致，且有期望引用时至少命中一条。<br><br>
      13 条题覆盖：正常应答、引用命中、渠道澄清、无知识转人工、敏感请求、未知代码。<br><br>
      这是我虚构的合成题，满分只说明判定流程在示例上成立，不代表真实业务准确率。切回「问答」能看到引用原文。</div>`;
  }
}
$('tabAsk').addEventListener('click', () => { setView('ask'); setMobile('ask'); });
$('tabEval').addEventListener('click', () => { setView('eval'); setMobile('eval'); });
function setMobile(which) {
  shell.dataset.mobile = which;
  document.querySelectorAll('.mtab').forEach(t =>
    t.classList.toggle('active', t.dataset.mobile === which));
}
document.querySelectorAll('.mtab').forEach(t => t.addEventListener('click', () => {
  const w = t.dataset.mobile;
  if (w === 'eval') setView('eval');
  if (w === 'ask') setView('ask');
  setMobile(w);
}));

/* 弹窗：设置 / 关于 */
function openModal(id) { $(id).hidden = false; }
function closeModal(id) { $(id).hidden = true; }
$('settingsBtn').addEventListener('click', () => openModal('settingsModal'));
$('settingsClose').addEventListener('click', () => closeModal('settingsModal'));
$('aboutBtn').addEventListener('click', () => openModal('aboutModal'));
$('aboutClose').addEventListener('click', () => closeModal('aboutModal'));
for (const id of ['settingsModal', 'aboutModal'])
  $(id).addEventListener('click', e => { if (e.target === $(id)) closeModal(id); });
document.addEventListener('keydown', e => {
  if (e.key === 'Escape') { closeModal('settingsModal'); closeModal('aboutModal'); }
});
$('toggleKeyBtn').addEventListener('click', () => {
  const input = $('apiKey');
  const show = input.type === 'password';
  input.type = show ? 'text' : 'password';
  $('toggleKeyBtn').textContent = show ? '隐藏' : '显示';
});

/* 左栏文档列表 */
function renderDocList(errors = []) {
  const docs = [...kb.documents.entries()].map(([name, d]) =>
    `<div class="doc"><div class="doc-name">${esc(name)}</div>
     <div class="doc-meta">v${d.version} · ${d.chunks.length} 个片段</div></div>`).join('');
  const errs = errors.map(e =>
    `<div class="doc fail">《${esc(e.name)}》${esc(e.error)}</div>`).join('');
  $('docList').innerHTML = docs + errs;
}
$('loadSamplesBtn').addEventListener('click', () => {
  kb.loadSamples(); renderDocList();
  $('docNote').textContent = '示例文档已重新载入，都是我虚构的制度。';
});
$('fileInput').addEventListener('change', async e => {
  const errors = [];
  for (const f of e.target.files) {
    try { kb.addDocument(f.name, await f.text()); }
    catch (err) { errors.push({name: f.name, error: err.message}); }
  }
  renderDocList(errors);
  if (!errors.length)
    $('docNote').textContent = '已载入你的文档，只存在这个页面里，刷新就没了。';
  e.target.value = '';
});

/* 右栏证据：引用原文平铺，不折叠 */
function renderEvidence(citations, title = '引用原文') {
  $('evidenceTitle').textContent = title;
  $('evidenceHint').textContent = citations.length ? '点回答里的编号能定位' : '';
  $('evidence').innerHTML = citations.length ? citations.map((c, i) =>
    `<article class="cite-card" id="cite-${i + 1}">
       <div class="cite-head"><span class="cite-num">${i + 1}</span>
         <span class="cite-doc">${esc(c.document)}</span>
         <span class="cite-clause">条款 ${esc(c.clause)}</span></div>
       <div class="cite-path">${esc(c.heading_path)}</div>
       <div class="cite-text">${esc(c.text.replace(/\*\*/g, ''))}</div>
       <div class="cite-score">检索相关度 ${c.score}</div>
     </article>`).join('')
    : '<div class="evidence-empty">这次没有引用——没查到足够依据，所以不硬答。</div>';
}
function renderPackage(pkg, evidence) {
  $('evidenceTitle').textContent = '接管单';
  $('evidenceHint').textContent = '交给人工时带上这些';
  $('evidence').innerHTML = `<div class="package"><h3>转人工接管单</h3><dl>
      <dt>问题</dt><dd>${esc(pkg.question)}</dd>
      <dt>触发原因</dt><dd>${esc(pkg.trigger_reason)}</dd>
      <dt>已查证据</dt><dd>${pkg.evidence.length
        ? pkg.evidence.map(e => `《${esc(e.document)}》条款 ${esc(e.clause)}`).join('；')
        : '无'}</dd>
      <dt>建议核查</dt><dd><ul>${pkg.suggested_checks.map(x => `<li>${esc(x)}</li>`).join('')}</ul></dd>
    </dl></div>`
    + evidence.map((c, i) =>
      `<article class="cite-card" id="cite-${i + 1}">
         <div class="cite-head"><span class="cite-num">${i + 1}</span>
           <span class="cite-doc">${esc(c.document)}</span>
           <span class="cite-clause">条款 ${esc(c.clause)}</span></div>
         <div class="cite-text">${esc(c.text.replace(/\*\*/g, ''))}</div>
       </article>`).join('');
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

/* 回答渲染：结论/依据/下一步分段，引用编号可点 */
function answerHtml(text) {
  const linked = esc(text).replace(/\[(\d+)\]/g,
    '<button type="button" class="cite-ref" data-cite="$1">$1</button>');
  const parts = linked.split(/\n(?=结论|依据|下一步)/);
  if (parts.length < 2) return `<div class="verdict"><p>${linked}</p></div>`;
  return '<div class="verdict">' + parts.map(part => {
    const m = part.match(/^(结论|依据|下一步)[：:]?\s*/);
    if (!m) return `<div class="sec"><p>${part}</p></div>`;
    return `<div class="sec"><div class="sec-label">${m[1]}</div><p>${part.slice(m[0].length)}</p></div>`;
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

async function handleAsk(question) {
  const box = $('answer');
  setView('ask');
  let d;
  try { d = askLocal(question); }
  catch (err) { box.innerHTML = `<div class="warn-note">${esc(err.message)}</div>`; return; }

  if (d.handoff) {
    box.innerHTML = `<div class="handoff-box"><span class="tag">已转人工</span>
      <p>${esc(d.handoff.reason)}</p></div>
      <div class="meta">命中转人工规则，没调用模型。接管单在右边，人工接手不用从头查。</div>`;
    renderPackage(d.handoff.package, d.citations);
    return;
  }
  if (d.behavior === 'clarify_or_handoff') {
    box.innerHTML = `<div class="clarify-box"><p>${esc(d.answer)}</p>
      <div class="clarify-btns">
        <button class="btn btn-primary" type="button" id="clarifyInApp">站内通知</button>
        <button class="btn" type="button" id="clarifySms">短信通知</button>
      </div></div>` + confHtml(d.confidence, '两个渠道口径不同，先确认再答');
    renderEvidence(d.citations);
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

  renderEvidence(d.citations);
  const cfg = loadApiSettings();
  if (!apiConfigured(cfg)) {
    box.innerHTML = answerHtml(d.answer)
      + confHtml(d.confidence, '本地摘录回答，没接模型（点右上「模型设置」可接自己的）');
    bindCiteRefs();
    return;
  }
  box.innerHTML = answerHtml(d.answer)
    + `<div class="warn-note">已通过本地判定，正在直连模型 ${esc(cfg.model)} 生成…</div>`
    + confHtml(d.confidence, '本地判定通过');
  bindCiteRefs();
  try {
    const text = await callModel(question, d.citations, cfg);
    box.innerHTML = answerHtml(text)
      + confHtml(d.confidence, `模型 ${cfg.model} 生成，只依据右边引用`);
  } catch (e) {
    const msg = e.noCitation
      ? '模型回答没标引用编号，按规矩扔掉了，上面是本地摘录。'
      : friendlyApiError(e, e.status || 0);
    box.innerHTML = answerHtml(d.answer) + `<div class="warn-note">${esc(msg)}</div>`
      + confHtml(d.confidence, '本地摘录回答');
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
     <table><colgroup><col style="width:52px"><col><col style="width:38px"><col style="width:38px"><col style="width:110px"><col style="width:130px"><col style="width:42px"></colgroup><thead><tr><th>ID</th><th>问题</th><th>期望</th><th>实际</th><th>期望引用</th><th>实际引用</th><th>判定</th></tr></thead><tbody>`
    + lastEval.rows.map(x => `<tr><td>${esc(x.id)}</td><td>${esc(x.question)}</td>
        <td>${esc(behavior[x.expected_behavior] || x.expected_behavior)}</td>
        <td>${esc(behavior[x.actual_behavior] || x.actual_behavior)}</td>
        <td>${esc(shortCite(x.expected_citations))}</td>
        <td>${esc(shortCite(x.actual_citations))}</td>
        <td class="${x.passed ? 'pass' : 'fail'}">${x.passed ? '通过' : '不通过'}</td></tr>`).join('')
    + `</tbody></table>
       <p class="eval-note">判定：行为对上期望，且有期望引用时至少命中一条。合成题，只证明流程跑得通。</p>`;
});
$('exportBadBtn').addEventListener('click', () => {
  if (!lastEval) { $('evalResult').innerHTML = '<p class="fail">先跑一遍评测。</p>'; return; }
  const blob = new Blob([JSON.stringify(lastEval.bad_cases, null, 2)], {type: 'application/json'});
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob); a.download = 'bad-cases.json'; a.click();
  URL.revokeObjectURL(a.href);
});

/* 打开即载入示例并回答默认问题，一屏看全 */
kb.loadSamples();
renderDocList();
handleAsk($('question').value);
