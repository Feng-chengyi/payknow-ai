/**
 * 从 web/data.js 无损抽取示例文档与评测集到 server/src/main/resources。
 *
 * 设计意图：
 * 1. web/data.js 是前端唯一事实来源（单行长数据），直接由 Node 加载 window 对象后导出，
 *    避免用正则或 Python 手工解析造成字符转义偏差；
 * 2. 不读取 examples/sample-knowledge/，因为该目录存在历史乱码文件名；
 * 3. 生成 samples/manifest.json 记录每份文档正文的 SHA-256 与元信息，
 *    让 Java 测试能在不依赖 Node 的情况下断言「数据库正文 == web/data.js 原文」。
 *
 * 运行：node server/scripts/extract_samples.js
 */
'use strict';

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const repoRoot = path.resolve(__dirname, '..', '..');
const dataJsPath = path.join(repoRoot, 'web', 'data.js');
const resourcesDir = path.join(__dirname, '..', 'src', 'main', 'resources');
const samplesDir = path.join(resourcesDir, 'samples');
const evalDir = path.join(resourcesDir, 'eval');

// 以沙箱式全局 window 加载数据脚本，不改变 web/ 下任何文件
global.window = {};
require(dataJsPath);
const data = global.window;

if (!data.PAYKNOW_SAMPLE_DOCS || data.PAYKNOW_SAMPLE_DOCS.length !== 3) {
  throw new Error('web/data.js 中 PAYKNOW_SAMPLE_DOCS 应包含 3 份 payment 示例文档');
}
if (!data.PAYKNOW_EVAL_CASES || data.PAYKNOW_EVAL_CASES.length !== 45) {
  throw new Error('web/data.js 中 PAYKNOW_EVAL_CASES 应包含 45 条评测用例');
}

/** 元数据四正则，与 web/app.js:226-229 完全一致（含中文冒号、括号、竖线边界）。 */
function extractMeta(content) {
  const meta = {};
  const vm = content.match(/文档版本[:：]\s*([^｜|\n]+)/);
  if (vm) meta.docVersion = vm[1].trim();
  const em = content.match(/生效日期[:：]\s*([^（(｜|\n]+)/);
  if (em) meta.effective = em[1].trim();
  const sm = content.match(/适用范围[:：]\s*([^（(\n]+)/);
  if (sm) meta.scope = sm[1].trim();
  const xm = content.match(/(?:有效期至|失效日期)[:：]\s*(\d{4}-\d{2}-\d{2})/);
  if (xm) meta.expiry = xm[1];
  return meta;
}

/** 与 web/app.js:195-211 chunkDocument 完全一致的切分规则。 */
function chunkDocument(name, content) {
  const chunks = [];
  let headingPath = [];
  let buffer = [];
  const flush = () => {
    const text = buffer.join('\n').trim();
    if (!text) return;
    const heading = headingPath.length ? headingPath[headingPath.length - 1] : name;
    const clauseMatch = heading.match(/^(\d+\.\d+|附录)/);
    chunks.push({
      document: name,
      heading_path: headingPath.length ? headingPath.join(' / ') : name,
      clause: clauseMatch ? clauseMatch[1] : heading,
      text,
    });
  };
  for (const line of content.split('\n')) {
    const headingMatch = line.match(/^(#{1,4})\s+(.*)$/);
    if (headingMatch) {
      flush();
      buffer = [];
      headingPath = headingPath.slice(0, headingMatch[1].length - 1).concat(headingMatch[2].trim());
    } else {
      buffer.push(line);
    }
  }
  flush();
  return chunks;
}

const sceneDocs = {
  payment: data.PAYKNOW_SAMPLE_DOCS,
  service: data.PAYKNOW_SCENES.service.docs,
  compliance: data.PAYKNOW_SCENES.compliance.docs,
};
const sceneEvalCases = {
  payment: data.PAYKNOW_EVAL_CASES,
  service: data.PAYKNOW_SCENES.service.evalCases,
  compliance: data.PAYKNOW_SCENES.compliance.evalCases,
};

fs.mkdirSync(evalDir, { recursive: true });
const manifest = { generatedFrom: 'web/data.js', scenes: {} };

for (const [scene, docs] of Object.entries(sceneDocs)) {
  const sceneDir = path.join(samplesDir, scene);
  fs.mkdirSync(sceneDir, { recursive: true });
  manifest.scenes[scene] = { docs: [], chunkCount: 0, evalCaseCount: sceneEvalCases[scene].length };

  for (const doc of docs) {
    // 逐字写入 UTF-8 原文，不追加换行、不转换行尾，保证 SHA-256 与 web/data.js 一致
    fs.writeFileSync(path.join(sceneDir, doc.name), doc.content, { encoding: 'utf8', flag: 'w' });
    const chunks = chunkDocument(doc.name, doc.content);
    manifest.scenes[scene].chunkCount += chunks.length;
    manifest.scenes[scene].docs.push({
      name: doc.name,
      sha256: crypto.createHash('sha256').update(doc.content, 'utf8').digest('hex'),
      length: doc.content.length,
      meta: extractMeta(doc.content),
      chunkCount: chunks.length,
      chunks: chunks.map((chunk, sequence) => ({
        sequence,
        heading_path: chunk.heading_path,
        clause: chunk.clause,
        sha256: crypto.createHash('sha256').update(chunk.text, 'utf8').digest('hex'),
      })),
    });
  }

  const jsonl = sceneEvalCases[scene].map((item) => JSON.stringify(item)).join('\n') + '\n';
  fs.writeFileSync(path.join(evalDir, `${scene}.jsonl`), jsonl, { encoding: 'utf8', flag: 'w' });
}

fs.writeFileSync(
  path.join(samplesDir, 'manifest.json'),
  JSON.stringify(manifest, null, 2) + '\n',
  { encoding: 'utf8', flag: 'w' },
);

console.log('抽取完成：');
for (const [scene, info] of Object.entries(manifest.scenes)) {
  console.log(`  ${scene}: ${info.docs.length} 文档, ${info.chunkCount} chunks, ${info.evalCaseCount} 评测用例`);
}
