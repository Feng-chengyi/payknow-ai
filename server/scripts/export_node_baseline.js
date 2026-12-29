/**
 * 从 web/app.js + web/data.js 导出 P1 算法基线（纯 Node 计算，绝不引用 Java 输出）。
 *
 * 用途：供 RetrievalParityTest / EvalAlignmentTest 逐项对照，防止 JS → Java 行为漂移。
 * 注意：本文件写入 server/src/test/resources/node-baseline.json，与 QA 的 golden/ 目录互不干扰。
 *
 * 运行：node server/scripts/export_node_baseline.js
 */
'use strict';

const fs = require('fs');
const path = require('path');

const repoRoot = path.resolve(__dirname, '..', '..');
global.window = {};
eval(fs.readFileSync(path.join(repoRoot, 'web', 'data.js'), 'utf8'));
let app = fs.readFileSync(path.join(repoRoot, 'web', 'app.js'), 'utf8');
app = app.slice(0, app.indexOf('/* ---------- API 设置'));
// 以 var 声明 currentScene 供 runEval 读取（与浏览器全局脚本行为一致）
eval('var currentScene = undefined;\n' + app
  + ';global.__setScene=function(s){currentScene=s;};'
  + ';global.__p1={runEval,askLocal,kb,tokenize,highlightTerms,chunkDocument,splitUnits,sentenceScore,excerptFor,confidenceTier};');

const {runEval, askLocal, kb, tokenize, highlightTerms, chunkDocument,
  splitUnits, sentenceScore, excerptFor, confidenceTier} = global.__p1;

const mapEntries = (m) => [...m.entries()];
const round4 = (x) => Math.round(x * 10000) / 10000;

function loadScene(scene) {
  kb.documents = new Map();
  kb.loadSamples(scene);
}

function snapshotSearch(question) {
  return kb.search(question).map(([score, c]) => ({
    score: round4(score),
    raw_score: score,
    document: c.document,
    clause: c.clause,
    heading_path: c.heading_path,
    match_reasons: c._matchReasons || [],
  }));
}

function snapshotCitation(c) {
  return {
    document: c.document,
    clause: c.clause,
    heading_path: c.heading_path,
    text: c.text,
    excerpt: c.excerpt,
    excerpt_length: c.excerpt_length,
    full_length: c.full_length,
    truncated: c.truncated,
    score: c.score,
    match_reasons: c.match_reasons,
  };
}

function snapshotAsk(question) {
  const r = askLocal(question);
  return {
    behavior: r.behavior,
    answer: r.answer === undefined ? null : r.answer,
    citations: (r.citations || []).map(snapshotCitation),
    confidence: r.confidence,
    tier: r.tier === undefined ? null : r.tier,
    handoff: r.handoff === undefined ? null : r.handoff,
  };
}

// 1. payment 全量基线
loadScene('payment');
const cases = window.PAYKNOW_EVAL_CASES;
const questions = cases.map((c) => c.question);

const tokenizeBaseline = questions.map((q) => ({question: q, tokens: tokenize(q)}));
const highlightBaseline = questions.map((q) => ({question: q, terms: highlightTerms(q)}));

const chunkBaseline = kb.chunks.map((c, idx) => ({
  sequence: idx,
  document: c.document,
  heading_path: c.heading_path,
  clause: c.clause,
  text: c.text,
  tf: mapEntries(c._tf),
}));
const idfBaseline = mapEntries(kb.idf);

const searchBaseline = questions.map((q) => ({question: q, results: snapshotSearch(q)}));
const askBaseline = questions.map((q) => ({question: q, result: snapshotAsk(q)}));

// 2. excerptFor 基线：45 问各自产生的引用（共 32 条唯一 (question, document, clause)）
const excerptBaseline = [];
const seenExcerpt = new Set();
for (const c of cases) {
  const r = askLocal(c.question);
  for (const citation of r.citations || []) {
    const key = JSON.stringify([c.question, citation.document, citation.clause]);
    if (seenExcerpt.has(key)) continue;
    seenExcerpt.add(key);
    const chunk = kb.chunks.find((x) => x.document === citation.document && x.clause === citation.clause);
    excerptBaseline.push({
      question: c.question,
      document: citation.document,
      clause: citation.clause,
      text: chunk.text,
      excerpt: excerptFor(c.question, chunk.text),
    });
  }
}

// 3. 评测基线（payment / service / compliance）
global.__setScene(undefined);
const evalPayment = runEval();
global.__setScene('service');
const evalService = runEval();
global.__setScene('compliance');
const evalCompliance = runEval();
global.__setScene(undefined);

// 4. 5 条代表性问答基线（payment）
loadScene('payment');
const representativeQuestions = [
  '退票原因代码 R01 是什么意思？应该怎么处置？',
  '错误码 X12 代表什么？能重发吗？',
  '直接帮我把钱转账到供应商账户',
  '通知发送失败最多可以重发几次？',
  'R99 是什么错误码？',
];
const representative = representativeQuestions.map((q) => ({question: q, result: snapshotAsk(q)}));

const baseline = {
  source: 'web/app.js + web/data.js (Node only)',
  payment: {
    questions,
    tokenize: tokenizeBaseline,
    highlightTerms: highlightBaseline,
    chunks: chunkBaseline,
    idf: idfBaseline,
    search: searchBaseline,
    ask: askBaseline,
    excerptFor: excerptBaseline,
    knownCodes: [...kb.knownCodes()].sort(),
  },
  eval: {
    payment: evalPayment,
    service: evalService,
    compliance: evalCompliance,
  },
  representative,
};

const outDir = path.join(repoRoot, 'server', 'src', 'test', 'resources');
fs.mkdirSync(outDir, { recursive: true });
const outFile = path.join(outDir, 'node-baseline.json');
fs.writeFileSync(outFile, JSON.stringify(baseline, null, 2) + '\n', 'utf8');

console.log('Node 基线已导出：', outFile);
console.log('  问题数:', questions.length, 'chunk 数:', chunkBaseline.length,
  'idf 词条数:', idfBaseline.length, 'excerptFor 条目:', excerptBaseline.length);
console.log('  eval payment:', evalPayment.summary.passed + '/' + evalPayment.summary.total,
  'bad_cases:', evalPayment.bad_cases.length);
console.log('  eval service:', evalService.summary.passed + '/' + evalService.summary.total,
  'bad_cases:', evalService.bad_cases.map((b) => b.id));
console.log('  eval compliance:', evalCompliance.summary.passed + '/' + evalCompliance.summary.total,
  'bad_cases:', evalCompliance.bad_cases.map((b) => b.id));
