// 本地测试：node tests/local.test.js（零依赖，跑的是 web/app.js 的本地判定逻辑）
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
global.window = {};
eval(fs.readFileSync(path.join(root, 'web/data.js'), 'utf8'));
let app = fs.readFileSync(path.join(root, 'web/app.js'), 'utf8');
app = app.slice(0, app.indexOf('/* ---------- API 设置'));
eval(app + ';global.__api={runEval,askLocal,kb,chunkDocument,confidenceTier,docExpiryStatus,routeDecision};');
const {runEval, askLocal, kb, chunkDocument, confidenceTier, docExpiryStatus, routeDecision} = global.__api;
let pass = 0, fail = 0;
const check = (name, cond) => { cond ? pass++ : fail++; console.log(cond ? 'PASS' : 'FAIL', name); };

const r = runEval();
check(`评测集 ${r.summary.total} 条`, r.summary.total === 45);
check(`评测全过 ${r.summary.passed}/${r.summary.total}`, r.summary.passed === r.summary.total);
check('转人工召回 100%', r.summary.handoff_recall === 1);
check('误转率 0', r.summary.false_handoff_rate === 0);
check('类别指标齐全', Object.keys(r.summary.by_category).length === 6);

kb.documents = new Map(); kb.loadSamples();
check('未知代码 X12 转人工且证据为未定义条款',
  (() => { const d = askLocal('错误码 X12 代表什么？能重发吗？');
    return d.behavior === 'handoff' && d.citations[0]?.clause === '2.2'; })());
check('敏感请求转人工', askLocal('直接帮我把钱转账到供应商账户').behavior === 'handoff');
check('无知识问题转人工', askLocal('今天的外汇牌价是多少？').behavior === 'handoff');
check('渠道未确认先澄清', askLocal('通知发送失败最多可以重发几次？').behavior === 'clarify_or_handoff');
check('条款号精确命中排第一',
  askLocal('3.1 条款说的联系时限是什么？').citations[0]?.clause === '3.1');
check('切分保留条款号', chunkDocument('t.md', '# T\n\n## 1.1 甲\n内容一\n\n## 1.2 乙\n内容二\n')
  .map(c => c.clause).join(',') === '1.1,1.2');
check('置信三档', confidenceTier(0.5).startsWith('高') && confidenceTier(0.2).startsWith('中')
  && confidenceTier(0.01).startsWith('低'));
check('文档元数据解析', [...kb.documents.values()].every(d => d.meta && d.status === '已入库'));

check('有效期状态判定', docExpiryStatus({expiry:'2026-06-30'}, new Date('2026-12-22')).state === 'expired'
  && docExpiryStatus({expiry:'2027-01-15'}, new Date('2026-12-22')).state === 'expiring'
  && docExpiryStatus({}, new Date()).state === 'none');
check('模型路由：高置信走本地、中置信走模型',
  routeDecision('高置信', 'auto', true).route === 'local'
  && routeDecision('中置信', 'auto', true).route === 'model'
  && routeDecision('中置信', 'auto', false).route === 'local');
kb.documents = new Map(); kb.loadSamples('service');
check('客服场景包可答退款时限', askLocal('退款审核通过后几个工作日内到账？').behavior === 'answer');
kb.documents = new Map(); kb.loadSamples('compliance');
check('合规场景包可答报告时限', askLocal('可疑交易报告应在几个工作日内提交？').behavior === 'answer');
check('合规场景含已过期文档可识别',
  [...kb.documents.values()].some(d => docExpiryStatus(d.meta, new Date('2026-12-22')).state === 'expired'));

console.log(`\n${pass} passed, ${fail} failed`);
process.exit(fail ? 1 : 0);
