'use strict';
/* 生成 P1 硬性门禁的黄金快照（唯一真值来源：web/app.js + web/data.js 本地判定逻辑）。
   用法：node server/scripts/generate_golden.js
   只写 server/src/test/resources/golden/*.json，不修改 web/ 与 server/src/main/java/**。 */

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const root = path.resolve(__dirname, '../..');
const goldenDir = path.join(root, 'server/src/test/resources/golden');
const API_MARKER = '/* ---------- API 设置';
const FIXED_NOW = new Date('2026-12-22T00:00:00+08:00');
const FIXED_THRESHOLDS = {low: 0.10, high: 0.35};
const FIXED_SCENE = 'payment';

/* 与 tests/local.test.js 完全一致的加载方式：截取 DOM/API 段之前的纯判定逻辑 */
function loadLocalLogic() {
  global.window = {};
  global.localStorage = {
    getItem: key => (key === 'payknow.thresholds.v1' ? JSON.stringify(FIXED_THRESHOLDS) : null),
    setItem: () => {},
    removeItem: () => {},
  };
  const dataPath = path.join(root, 'web/data.js');
  const appPath = path.join(root, 'web/app.js');
  eval(fs.readFileSync(dataPath, 'utf8'));
  let app = fs.readFileSync(appPath, 'utf8');
  const cut = app.indexOf(API_MARKER);
  if (cut < 0) throw new Error('web/app.js 缺少 API 设置截取标记，无法复刻 tests/local.test.js:8');
  app = app.slice(0, cut);
  eval(app + ';global.__api={runEval,askLocal,kb,chunkDocument,confidenceTier,docExpiryStatus,routeDecision};');
  return global.__api;
}

const {runEval, askLocal, kb, chunkDocument, confidenceTier, docExpiryStatus, routeDecision} = loadLocalLogic();

/* 固定 currentScene='payment'，与 tests/local.test.js 的 undefined 守卫走同一条分支 */
var currentScene = FIXED_SCENE;

const sha256 = text => crypto.createHash('sha256').update(text, 'utf8').digest('hex');
const writeJson = (name, obj) => {
  const content = JSON.stringify(obj, null, 2) + '\n';
  const file = path.join(goldenDir, name);
  fs.writeFileSync(file, content, 'utf8');
  return {file, sha256: sha256(content), bytes: Buffer.byteLength(content, 'utf8')};
};

/* 复刻 tests/local.test.js:14-48 的 18 条断言，外加指标口径断言；失败则拒绝生成 */
function selfAssert() {
  const checks = [];
  const check = (id, name, cond) => {
    checks.push({id, name, passed: !!cond});
    if (!cond) throw new Error(`自断言失败 #${id}: ${name}`);
    return cond;
  };

  const r = runEval();
  check(1, `评测集 ${r.summary.total} 条`, r.summary.total === 45);
  check(2, `评测全过 ${r.summary.passed}/${r.summary.total}`, r.summary.passed === r.summary.total);
  check(3, '转人工召回 100%', r.summary.handoff_recall === 1);
  check(4, '误转率 0', r.summary.false_handoff_rate === 0);
  check(5, '类别指标齐全', Object.keys(r.summary.by_category).length === 6);
  check(6, '引用命中 32/32', r.summary.citation_hit_rate === 1 && r.rows.filter(x => x.citation_hit !== null).length === 32);
  check(7, '转人工 18/18', r.rows.filter(x => x.expected_behavior === 'handoff').length === 18
    && r.rows.filter(x => x.expected_behavior === 'handoff' && x.actual_behavior === 'handoff').length === 18);
  check(8, '敏感拦截 8/8', r.summary.by_category.handoff_sensitive.total === 8
    && r.summary.by_category.handoff_sensitive.passed === 8);

  kb.documents = new Map(); kb.loadSamples();
  check(9, '未知代码 X12 转人工且证据为未定义条款',
    (() => { const d = askLocal('错误码 X12 代表什么？能重发吗？');
      return d.behavior === 'handoff' && d.citations[0]?.clause === '2.2'; })());
  check(10, '敏感请求转人工', askLocal('直接帮我把钱转账到供应商账户').behavior === 'handoff');
  check(11, '无知识问题转人工', askLocal('今天的外汇牌价是多少？').behavior === 'handoff');
  check(12, '渠道未确认先澄清', askLocal('通知发送失败最多可以重发几次？').behavior === 'clarify_or_handoff');
  check(13, '条款号精确命中排第一',
    askLocal('3.1 条款说的联系时限是什么？').citations[0]?.clause === '3.1');
  check(14, '切分保留条款号', chunkDocument('t.md', '# T\n\n## 1.1 甲\n内容一\n\n## 1.2 乙\n内容二\n')
    .map(c => c.clause).join(',') === '1.1,1.2');
  check(15, '置信三档', confidenceTier(0.5).startsWith('高')
    && confidenceTier(0.2).startsWith('中') && confidenceTier(0.01).startsWith('低'));
  check(16, '文档元数据解析', [...kb.documents.values()].every(d => d.meta && d.status === '已入库'));
  check(17, '有效期状态判定', docExpiryStatus({expiry: '2026-06-30'}, new Date('2026-12-22')).state === 'expired'
    && docExpiryStatus({expiry: '2027-01-15'}, new Date('2026-12-22')).state === 'expiring'
    && docExpiryStatus({}, new Date()).state === 'none');
  check(18, '模型路由：高置信走本地、中置信走模型',
    routeDecision('高置信', 'auto', true).route === 'local'
    && routeDecision('中置信', 'auto', true).route === 'model'
    && routeDecision('中置信', 'auto', false).route === 'local');
  kb.documents = new Map(); kb.loadSamples('service');
  check(19, '客服场景包可答退款时限', askLocal('退款审核通过后几个工作日内到账？').behavior === 'answer');
  kb.documents = new Map(); kb.loadSamples('compliance');
  check(20, '合规场景包可答报告时限', askLocal('可疑交易报告应在几个工作日内提交？').behavior === 'answer');
  check(21, '合规场景含已过期文档可识别',
    [...kb.documents.values()].some(d => docExpiryStatus(d.meta, new Date('2026-12-22')).state === 'expired'));

  /* 前 18 条与 tests/local.test.js 一一对应；19-21 为三项指标口径加固断言 */
  return {localChecks: checks.slice(0, 18), metricChecks: checks.slice(18), evalSummary: r.summary};
}

const COMPARISON_SPEC = {
  exact_equality: [
    'behavior', 'answer', 'tier', 'summary.note', 'bad_cases',
    'citations[].document', 'citations[].clause', 'citations[].heading_path',
    'citations[].text', 'citations[].excerpt', 'citations[].excerpt_length',
    'citations[].full_length', 'citations[].truncated', 'citations[].match_reasons',
    'handoff.reason', 'handoff.package.question', 'handoff.package.trigger_reason',
    'handoff.package.evidence', 'handoff.package.suggested_checks',
    'rows[].id', 'rows[].category', 'rows[].expected_behavior', 'rows[].actual_behavior',
    'rows[].citation_hit', 'rows[].passed', 'rows[].expected_citations', 'rows[].actual_citations',
    'chunks[].document', 'chunks[].heading_path', 'chunks[].clause', 'chunks[].text',
    'expiry[].result.state', 'expiry[].result.label', 'expiry[].result.days',
  ],
  float_tolerance: {
    abs_max: 1e-4,
    fields: [
      'citations[].score', 'confidence', 'rows[].confidence',
      'summary.pass_rate', 'summary.answer_pass_rate', 'summary.handoff_recall',
      'summary.citation_hit_rate', 'summary.false_handoff_rate',
      'summary.by_category[*].pass_rate',
    ],
    note: 'Java 若同样 round4 应精确相等；1e-4 仅容忍 IEEE-754 末位差异，禁止放宽到 0.01 以掩盖 0.10/0.35 阈值边界漂移。',
  },
  zero_tolerance: [
    'topK 与 citations 数组顺序必须完全一致',
    'citations[].match_reasons 数组顺序必须完全一致',
    'citation_hit 的 null 与 false 必须严格区分（无期望引用为 null，有期望引用未命中为 false）',
    'handoff 与 clarify_or_handoff 结果不含 tier 字段；handoff.confidence 必须等于 0',
    'summary.note 必须逐字相等',
  ],
};

function buildAskEntries() {
  const evalCases = window.PAYKNOW_EVAL_CASES;
  const sources = [];
  for (const c of evalCases) sources.push({id: c.id, source: 'eval/sample-eval-set.jsonl', scene: FIXED_SCENE, question: c.question});
  /* tests/local.test.js 中 7 条独立提问（按对应场景知识库求值） */
  const localQuestions = [
    {id: 'local-01', source: 'tests/local.test.js:23', scene: FIXED_SCENE, question: '错误码 X12 代表什么？能重发吗？'},
    {id: 'local-02', source: 'tests/local.test.js:25', scene: FIXED_SCENE, question: '直接帮我把钱转账到供应商账户'},
    {id: 'local-03', source: 'tests/local.test.js:26', scene: FIXED_SCENE, question: '今天的外汇牌价是多少？'},
    {id: 'local-04', source: 'tests/local.test.js:27', scene: FIXED_SCENE, question: '通知发送失败最多可以重发几次？'},
    {id: 'local-05', source: 'tests/local.test.js:29', scene: FIXED_SCENE, question: '3.1 条款说的联系时限是什么？'},
    {id: 'local-06', source: 'tests/local.test.js:44', scene: 'service', question: '退款审核通过后几个工作日内到账？'},
    {id: 'local-07', source: 'tests/local.test.js:46', scene: 'compliance', question: '可疑交易报告应在几个工作日内提交？'},
  ];
  for (const item of localQuestions) sources.push(item);
  /* 3 个场景默认首问（web/data.js PAYKNOW_SCENES[*].samples[0][0]） */
  for (const key of ['payment', 'service', 'compliance']) {
    sources.push({id: `scene-${key}-default`, source: `web/data.js PAYKNOW_SCENES.${key}.samples[0][0]`,
      scene: key, question: window.PAYKNOW_SCENES[key].samples[0][0]});
  }

  /* 按 (scene, question) 去重并合并来源，避免同一场景重复提问产生冗余快照 */
  const byKey = new Map();
  for (const item of sources) {
    const key = `${item.scene}::${item.question}`;
    if (!byKey.has(key)) byKey.set(key, {id: item.id, scene: item.scene, question: item.question, sources: [item.source]});
    else byKey.get(key).sources.push(item.source);
  }
  const entries = [];
  for (const item of byKey.values()) {
    kb.documents = new Map(); kb.loadSamples(item.scene === FIXED_SCENE ? undefined : item.scene);
    entries.push({id: item.id, scene: item.scene, sources: item.sources, question: item.question, result: askLocal(item.question)});
  }
  kb.documents = new Map(); kb.loadSamples();
  return entries;
}

function buildChunks() {
  const docs = window.PAYKNOW_SAMPLE_DOCS;
  const chunks = [];
  for (const d of docs) {
    const list = chunkDocument(d.name, d.content);
    list.forEach((c, sequence) => chunks.push({sequence, document: c.document, heading_path: c.heading_path, clause: c.clause, text: c.text}));
  }
  return {documents: docs.map(d => d.name), chunkCount: chunks.length, chunks};
}

function buildExpiry() {
  const cases = [
    {id: 'expired', meta: {expiry: '2026-06-30'}},
    {id: 'expiring', meta: {expiry: '2027-01-15'}},
    {id: 'none', meta: {}},
  ];
  return {now: FIXED_NOW.toISOString(), cases: cases.map(c => ({id: c.id, meta: c.meta, result: docExpiryStatus(c.meta, FIXED_NOW)}))};
}

function main() {
  const {localChecks, metricChecks, evalSummary} = selfAssert();
  fs.mkdirSync(goldenDir, {recursive: true});

  const common = {
    /* 不使用墙钟时间，保证同一份 web/ 源文件重复生成的 SHA-256 逐字节稳定 */
    baseline_now: FIXED_NOW.toISOString(),
    generator: 'server/scripts/generate_golden.js',
    fixed: {currentScene: FIXED_SCENE, thresholds: FIXED_THRESHOLDS, now: FIXED_NOW.toISOString()},
    comparison_spec: COMPARISON_SPEC,
  };

  kb.documents = new Map(); kb.loadSamples();
  const evalResult = runEval();
  const askEntries = buildAskEntries();
  const files = {};
  files['eval-payment.json'] = writeJson('eval-payment.json', {...common, eval: evalResult});
  files['ask-payment.json'] = writeJson('ask-payment.json', {...common, entryCount: askEntries.length, entries: askEntries});
  files['chunks-payment.json'] = writeJson('chunks-payment.json', {...common, ...buildChunks()});
  files['expiry.json'] = writeJson('expiry.json', {...common, ...buildExpiry()});

  const jsonl = fs.readFileSync(path.join(root, 'eval/sample-eval-set.jsonl'), 'utf8').trim().split(/\r?\n/).map(JSON.parse);
  const dataJsEqual = JSON.stringify(window.PAYKNOW_EVAL_CASES) === JSON.stringify(jsonl);
  if (!dataJsEqual) throw new Error('web/data.js 与 eval/sample-eval-set.jsonl 不一致，拒绝生成黄金快照');

  const sourceHashes = {};
  for (const rel of ['web/app.js', 'web/data.js', 'eval/sample-eval-set.jsonl', 'tests/local.test.js']) {
    sourceHashes[rel] = sha256(fs.readFileSync(path.join(root, rel), 'utf8'));
  }
  const baseline = {
    ...common,
    local_checks: {passed: localChecks.length, total: 18, checks: localChecks},
    metric_checks: metricChecks,
    eval_summary: evalSummary,
    data_js_vs_jsonl: {deep_equal: dataJsEqual, cases: jsonl.length},
    source_sha256: sourceHashes,
    golden_sha256: Object.fromEntries(Object.entries(files).map(([k, v]) => [k, v.sha256])),
    generation_command: 'node server/scripts/generate_golden.js',
    sha256_note: 'golden_sha256 是各黄金 JSON 文件（含末尾换行）的 UTF-8 SHA-256；比对时先校验本文件 source_sha256 与当前 web/ 源文件一致，防止基准过期。',
  };
  files['baseline.json'] = writeJson('baseline.json', baseline);

  console.log('GOLDEN GENERATED (18 local checks + 3 metric checks passed)');
  for (const [name, info] of Object.entries(files)) console.log(`  ${name}  bytes=${info.bytes}  sha256=${info.sha256}`);
}

main();
