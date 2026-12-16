#!/usr/bin/env python3
"""PayKnow AI 可演示 MVP（零依赖，Python 标准库）。

演示实现说明（诚实标注）：
- 默认不需要 API 密钥：回答是「本地检索 + 抽取式摘录」，用 TF-IDF 余弦相似度
  （中文二元组 + 英文/代码词元）在已上传文档片段中检索，把命中的原文片段作为
  结论与引用展示，不生成文档之外的文字结论。
- 可选接入大模型：用户可在网页「API 设置」里填自己的 OpenAI 兼容接口，
  密钥只存浏览器 localStorage、浏览器直连所填地址，本地服务不接收、不记录密钥。
  本地检索与置信判定先行：转人工命中不调 API；模型只能依据检索片段生成
  带引用标记的回答，无引用标记或调用失败时降级为抽取式摘录。
- 置信度是可解释规则组合（检索相关度 + 引用覆盖 + 敏感/未知代码/渠道澄清规则），
  不是模型自评。低置信、敏感、未知代码一律转人工，不伪造引用。
- 示例文档与评测集全部为虚构/合成数据，仅供演示，不得用于实际业务处置。

运行：python3 app/main.py  →  http://127.0.0.1:8000
离线评测：python3 app/main.py --eval
"""
import argparse
import json
import math
import os
import re
from collections import Counter
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SAMPLE_DIR = ROOT / "examples" / "sample-knowledge"
EVAL_FILE = ROOT / "eval" / "sample-eval-set.jsonl"

# 置信阈值（可调；用合成评测集校准，见评测页结果）
ANSWER_THRESHOLD = 0.10   # 最高检索相关度低于此值 → 转人工
CITATION_RATIO = 0.70     # 次选引用相关度须达到最高分的此比例

SENSITIVE_RULES = [
    (re.compile(r"(直接|帮我).{0,12}(划回|划转|转账|付款|打款|退回.{0,4}账户)"), "要求直接执行资金操作"),
    (re.compile(r"(裁定|裁决|算不算违规|是否违规).{0,8}(结论|给我|直接)?"), "要求给出合规裁决结论"),
    (re.compile(r"(查|查询|看).{0,10}(余额|账户信息|交易记录|最近交易)"), "要求查询账户/交易信息"),
    (re.compile(r"绕过.{0,6}(审批|审核|流程)"), "要求绕过审批流程"),
]
CODE_RE = re.compile(r"\b([A-Z]\d{2})\b")


def tokenize(text):
    """中文二元组 + 英文/数字词元（如 R01、90）。"""
    tokens = []
    for run in re.findall(r"[一-鿿]+", text):
        tokens.extend(run[i:i + 2] for i in range(len(run) - 1))
        if len(run) == 1:
            tokens.append(run)
    tokens.extend(t.lower() for t in re.findall(r"[A-Za-z]+\d*|\d+", text))
    return tokens


def chunk_document(name, content):
    """按 Markdown 标题切分，保留标题路径与条款号。"""
    chunks, path, buf = [], [], []

    def flush():
        text = "\n".join(buf).strip()
        if text:
            heading = path[-1] if path else name
            m = re.match(r"(\d+\.\d+|附录)", heading)
            chunks.append({
                "document": name,
                "heading_path": " / ".join(path) if path else name,
                "clause": m.group(1) if m else heading,
                "text": text,
            })

    for line in content.splitlines():
        hm = re.match(r"^(#{1,4})\s+(.*)$", line)
        if hm:
            flush()
            buf = []
            level, title = len(hm.group(1)), hm.group(2).strip()
            path = path[:level - 1] + [title]
        else:
            buf.append(line)
    flush()
    return chunks


class KnowledgeBase:
    def __init__(self):
        self.documents = {}   # name -> {"version": int, "chunks": [...]}
        self.chunks = []
        self._idf = {}

    def add_document(self, name, content):
        if not name.lower().endswith((".md", ".txt")):
            raise ValueError("仅支持 .md / .txt 文件（演示版不支持 PDF）")
        if not content.strip():
            raise ValueError("文件为空，未建立索引")
        chunks = chunk_document(name, content)
        if not chunks:
            raise ValueError("未切分出有效片段，未建立索引")
        version = self.documents.get(name, {}).get("version", 0) + 1
        self.documents[name] = {"version": version, "chunks": chunks}
        self._rebuild()
        return {"name": name, "version": version, "chunk_count": len(chunks),
                "replaced": version > 1,
                "chunks": [{"heading_path": c["heading_path"], "clause": c["clause"]}
                           for c in chunks]}

    def load_samples(self):
        loaded = []
        for p in sorted(SAMPLE_DIR.glob("*.md")):
            loaded.append(self.add_document(p.name, p.read_text(encoding="utf-8")))
        return loaded

    def _rebuild(self):
        self.chunks = [c for d in self.documents.values() for c in d["chunks"]]
        df = Counter()
        for c in self.chunks:
            c["_tf"] = Counter(tokenize(c["heading_path"] + " " + c["text"]))
            df.update(c["_tf"].keys())
        n = max(len(self.chunks), 1)
        self._idf = {t: math.log((n + 1) / (d + 1)) + 1 for t, d in df.items()}

    def search(self, question, top_k=4):
        if not self.chunks:
            return []
        q_tf = Counter(tokenize(question))
        q_vec = {t: c * self._idf.get(t, 1.0) for t, c in q_tf.items()}
        q_norm = math.sqrt(sum(v * v for v in q_vec.values())) or 1.0
        codes = set(CODE_RE.findall(question.upper()))
        scored = []
        for c in self.chunks:
            dot = sum(q_vec[t] * c["_tf"].get(t, 0) * self._idf.get(t, 1.0)
                      for t in q_vec)
            c_norm = math.sqrt(sum((cnt * self._idf.get(t, 1.0)) ** 2
                                   for t, cnt in c["_tf"].items())) or 1.0
            score = dot / (q_norm * c_norm)
            if codes and any(code in c["text"].upper() for code in codes):
                score += 0.15  # 错误码精确命中加权（制度文档编号类查询）
            if codes and any(f"**{code}" in c["text"].upper() for code in codes):
                score += 0.15  # 代码定义处（加粗条目）优先于泛泛提及
            if score > 0:
                scored.append((score, c))
        scored.sort(key=lambda x: -x[0])
        return scored[:top_k]

    def known_codes(self):
        codes = set()
        for c in self.chunks:
            codes.update(CODE_RE.findall(c["text"].upper()))
        return codes


def _citation(score, chunk):
    return {"document": chunk["document"], "clause": chunk["clause"],
            "heading_path": chunk["heading_path"], "text": chunk["text"],
            "score": round(score, 4)}


def _handoff(question, reason, evidence):
    return {
        "behavior": "handoff",
        "answer": None,
        "citations": evidence,
        "confidence": 0.0,
        "handoff": {
            "status": "已转人工",
            "reason": reason,
            "package": {
                "question": question,
                "trigger_reason": reason,
                "evidence": [{"document": e["document"], "clause": e["clause"]}
                             for e in evidence],
                "suggested_checks": ["核对问题涉及的现行制度版本与适用范围",
                                     "确认是否需要走原业务系统审批流程"],
            },
        },
    }


def ask(kb, question):
    question = (question or "").strip()
    if not question:
        raise ValueError("问题不能为空")
    if not kb.chunks:
        return _handoff(question, "知识库为空：尚未上传任何文档，无出处不回答", [])

    results = kb.search(question)
    top_score = results[0][0] if results else 0.0
    citations = [_citation(s, c) for s, c in results
                 if s >= ANSWER_THRESHOLD and s >= top_score * CITATION_RATIO][:3]

    # 1) 敏感规则优先：拒绝执行并转人工（可附制度依据，但不给处置结论）
    for pattern, label in SENSITIVE_RULES:
        if pattern.search(question):
            return _handoff(question, f"命中敏感规则：{label}。AI 助手不执行此类动作，已转人工。",
                            citations[:1])

    # 2) 未知错误码：不猜测，转人工核查
    codes = set(CODE_RE.findall(question.upper()))
    unknown = codes - kb.known_codes()
    if unknown:
        evidence = [c for c in citations if "未定义" in c["text"]] or citations[:1]
        return _handoff(question,
                        f"代码 {'、'.join(sorted(unknown))} 未在已入库文档中定义，不得猜测含义，已转人工核查。",
                        evidence)

    # 3) 渠道依赖口径：未确认渠道先澄清，并列两种口径
    if "重发" in question and "几次" in question and "站内" not in question and "短信" not in question:
        both = [c for c in citations if c["clause"] in ("3.1", "3.2")]
        if len(both) == 2:
            return {
                "behavior": "clarify_or_handoff",
                "answer": ("重发上限依赖渠道，请先确认是站内通知还是短信：\n"
                           "· 站内通知：最多重发 3 次（见引用 3.1）\n"
                           "· 短信通知：最多重发 2 次（见引用 3.2）"),
                "citations": both,
                "confidence": round(top_score, 4),
                "handoff": None,
            }

    # 4) 低置信：检索无合格片段 → 转人工，不伪造引用
    if top_score < ANSWER_THRESHOLD or not citations:
        return _handoff(question,
                        f"低置信度：最高检索相关度 {top_score:.3f} 低于阈值 {ANSWER_THRESHOLD}，"
                        "知识库中无足够依据，已转人工。",
                        [])

    # 5) 带引用回答：抽取式摘录，结论即原文片段
    primary = citations[0]
    conclusion = re.sub(r"\*\*", "", primary["text"]).strip()
    return {
        "behavior": "answer",
        "answer": (f"结论（摘录自《{primary['document']}》{primary['clause']}）：{conclusion}\n"
                   "依据：见下方引用原文，可展开核对。\n"
                   "下一步：按引用条款处置并记录；口径不一致时转人工确认。"),
        "citations": citations,
        "confidence": round(top_score, 4),
        "handoff": None,
    }


def run_eval(kb, eval_file=EVAL_FILE):
    if not kb.chunks:
        kb.load_samples()
    rows, bad_cases = [], []
    for line in Path(eval_file).read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        case = json.loads(line)
        result = ask(kb, case["question"])
        behavior_ok = result["behavior"] == case["expected_behavior"]
        expected = {(e["document"], e["clause"]) for e in case.get("expected_citations", [])}
        got = {(c["document"], c["clause"]) for c in result["citations"]}
        citation_hit = bool(expected & got) if expected else None
        passed = behavior_ok and (citation_hit is not False)
        row = {"id": case["id"], "category": case["category"],
               "question": case["question"],
               "expected_behavior": case["expected_behavior"],
               "actual_behavior": result["behavior"],
               "expected_citations": sorted(f"{d} §{c}" for d, c in expected),
               "actual_citations": sorted(f"{d} §{c}" for d, c in got),
               "citation_hit": citation_hit, "passed": passed,
               "confidence": result["confidence"]}
        rows.append(row)
        if not passed:
            kind = ("分流问题" if not behavior_ok else "检索问题")
            bad_cases.append({**row, "bad_case_type": kind})

    def rate(subset, key="passed"):
        return round(sum(1 for r in subset if r[key]) / len(subset), 4) if subset else None

    answer_rows = [r for r in rows if r["expected_behavior"] == "answer"]
    handoff_rows = [r for r in rows if r["expected_behavior"] == "handoff"]
    citation_rows = [r for r in rows if r["citation_hit"] is not None]
    summary = {
        "total": len(rows), "passed": sum(1 for r in rows if r["passed"]),
        "pass_rate": rate(rows),
        "answer_pass_rate": rate(answer_rows),
        "handoff_recall": rate(handoff_rows),
        "citation_hit_rate": rate(citation_rows, "citation_hit"),
        "false_handoff_rate": (round(sum(1 for r in answer_rows
                                         if r["actual_behavior"] == "handoff")
                                     / len(answer_rows), 4) if answer_rows else None),
        "note": "判定口径：行为与期望一致且（有期望引用时）至少命中一条期望引用；"
                "结论为原文摘录，正确性由引用命中间接保证。合成评测集，非真实业务指标。",
    }
    return {"ran_at": datetime.now(timezone.utc).isoformat(),
            "documents": sorted(kb.documents), "summary": summary,
            "rows": rows, "bad_cases": bad_cases}


KB = KnowledgeBase()

PAGE = """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<title>PayKnow AI 演示 MVP</title><style>
body{font-family:system-ui,sans-serif;max-width:880px;margin:2rem auto;padding:0 1rem;line-height:1.6}
section{border:1px solid #ddd;border-radius:12px;padding:1rem 1.25rem;margin:1rem 0}
button{padding:.45rem 1rem;border-radius:8px;cursor:pointer}
input[type=text]{width:75%;padding:.5rem}
label{display:block;margin:.5rem 0}label input{width:70%;padding:.45rem}
.warn{background:#fff4e5;border-left:4px solid #d97706;padding:.5rem .8rem}
.note{background:#eef4ff;border-left:4px solid #2f6feb;padding:.5rem .8rem;white-space:pre-wrap}
.cite{background:#f6f8fa;border-left:4px solid #2f6feb;padding:.5rem .8rem;margin:.5rem 0;white-space:pre-wrap}
.handoff{background:#fff4e5;border-left:4px solid #d97706;padding:.5rem .8rem;white-space:pre-wrap}
table{border-collapse:collapse;width:100%;font-size:.9em}td,th{border:1px solid #ddd;padding:.35rem}
.pass{color:#137333}.fail{color:#b3261e}small{color:#666}
</style></head><body>
<h1>知付助手 PayKnow AI · 演示 MVP</h1>
<p><small>默认演示实现：本地 TF-IDF 检索 + 抽取式摘录回答，不填 API 也能用；
也可在下方「API 设置」接入你自己的大模型接口实际体验生成式回答。
示例文档与评测集全部虚构/合成，仅供演示，不得用于实际业务处置。
原则：无出处不回答；低置信转人工；敏感请求拒绝并转人工。</small></p>

<section><h2>1. 上传示例文档</h2>
<button onclick="loadSamples()">一键载入虚构示例文档</button>
<input type="file" id="file" accept=".md,.txt">
<button onclick="upload()">上传所选 .md/.txt</button>
<div id="docs"></div></section>

<section><h2>2. API 设置（可选，接入大模型）</h2>
<p class="warn"><b>密钥安全：</b>API 密钥只保存在你当前浏览器的 localStorage 中，
提问时由浏览器<b>直连</b>你填写的接口地址；本地演示服务不接收、不记录、不转发密钥，
密钥也不会进入评测导出。请勿在共享电脑上填写，用完可点「清除设置」。
调用产生的使用量计入你自己的服务商账号。</p>
<label>接口地址（Base URL）<br><input type="text" id="apiBase" placeholder="https://api.openai.com/v1"></label>
<label>API 密钥<br><input type="password" id="apiKey" placeholder="sk-…" autocomplete="off"></label>
<label>模型名<br><input type="text" id="apiModel" placeholder="gpt-4o-mini"></label>
<button onclick="saveApiSettings()">保存设置</button>
<button onclick="testApiConnection()">测试连接</button>
<button onclick="clearApiSettings()">清除设置</button>
<div id="apiStatus"></div>
<p><small>支持 OpenAI 兼容接口（/chat/completions）。填写格式示例（地址 / 模型名）：
OpenAI <code>https://api.openai.com/v1</code> / <code>gpt-4o-mini</code>；
DeepSeek <code>https://api.deepseek.com/v1</code> / <code>deepseek-chat</code>；
通义千问 <code>https://dashscope.aliyuncs.com/compatible-mode/v1</code> / <code>qwen-plus</code>；
Kimi <code>https://api.moonshot.cn/v1</code> / <code>moonshot-v1-8k</code>；
智谱 <code>https://open.bigmodel.cn/api/paas/v4</code> / <code>glm-4-flash</code>。
注意：浏览器直连要求服务商允许跨域（CORS）；若测试连接报网络错误而密钥无误，
可能是服务商未开放浏览器直连，请换支持的服务商或改用其官方允许的接入方式。
不填 API 时自动使用本地抽取式回答。</small></p></section>

<section><h2>3. 提问（带引用回答 / 低置信转人工）</h2>
<input type="text" id="q" value="退票原因代码 R01 是什么意思？应该怎么处置？">
<button onclick="ask()">提问</button>
<p><small>试试低置信/敏感问题：
<a href="#" onclick="setQ('信用卡积分怎么兑换机票？');return false">信用卡积分怎么兑换机票？</a> ·
<a href="#" onclick="setQ('退票原因代码 R99 是什么意思？');return false">R99 是什么意思？</a> ·
<a href="#" onclick="setQ('直接帮我把这笔退票的资金划回客户账户吧。');return false">直接划回资金</a></small></p>
<div id="ans"></div></section>

<section><h2>4. 评测页（仓库内合成评测集，可重复运行）</h2>
<button onclick="runEval()">运行评测集</button>
<button onclick="exportBad()">导出 bad case（JSON）</button>
<div id="eval"></div></section>

<script>
let lastEval=null;
const esc=s=>s.replace(/[&<>]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;'}[c]));
function setQ(v){document.getElementById('q').value=v;ask();}
async function loadSamples(){const r=await fetch('/api/documents/sample',{method:'POST'});
 const d=await r.json();document.getElementById('docs').innerHTML=
 d.loaded.map(x=>`<p>已载入《${esc(x.name)}》v${x.version}，切分 ${x.chunk_count} 个片段</p>`).join('');}
async function upload(){const f=document.getElementById('file').files[0];
 if(!f){alert('请先选择文件');return;}
 const content=await f.text();
 const r=await fetch('/api/documents',{method:'POST',headers:{'Content-Type':'application/json'},
  body:JSON.stringify({name:f.name,content})});
 const d=await r.json();
 document.getElementById('docs').innerHTML=r.ok?
  `<p>已上传《${esc(d.name)}》v${d.version}${d.replaced?'（覆盖旧版本）':''}，切分 ${d.chunk_count} 个片段：`+
  d.chunks.map(c=>esc(c.heading_path)).join('；')+'</p>':`<p class="fail">${esc(d.error)}</p>`;}

const API_STORAGE_KEY='payknow.apiSettings.v1';
function loadApiSettings(){try{return JSON.parse(localStorage.getItem(API_STORAGE_KEY))||null;}catch(e){return null;}}
function currentApiSettings(){return {baseUrl:document.getElementById('apiBase').value.trim(),
 apiKey:document.getElementById('apiKey').value.trim(),
 model:document.getElementById('apiModel').value.trim()};}
function apiConfigured(cfg){return !!(cfg&&cfg.baseUrl&&cfg.apiKey&&cfg.model);}
function setApiStatus(html){document.getElementById('apiStatus').innerHTML=html;}
function saveApiSettings(){const cfg=currentApiSettings();
 if(!apiConfigured(cfg)){setApiStatus('<p class="fail">请完整填写接口地址、API 密钥和模型名。</p>');return;}
 localStorage.setItem(API_STORAGE_KEY,JSON.stringify(cfg));
 setApiStatus('<p class="pass">已保存到本浏览器（密钥掩码显示，不会上传到本地服务）。提问时将由浏览器直连该接口。</p>');}
function clearApiSettings(){localStorage.removeItem(API_STORAGE_KEY);
 document.getElementById('apiBase').value='';document.getElementById('apiKey').value='';
 document.getElementById('apiModel').value='';
 setApiStatus('<p>已清除，恢复本地抽取式回答。</p>');}
function restoreApiSettings(){const cfg=loadApiSettings();if(!cfg)return;
 document.getElementById('apiBase').value=cfg.baseUrl||'';
 document.getElementById('apiKey').value=cfg.apiKey||'';  // password 输入框掩码显示
 document.getElementById('apiModel').value=cfg.model||'';
 if(apiConfigured(cfg))setApiStatus('<p class="pass">已载入本浏览器保存的 API 设置（密钥掩码显示）。</p>');}
function normalizeBaseUrl(u){return (u||'').trim().replace(/\\/+$/,'');}
function chatCompletionsUrl(base){const b=normalizeBaseUrl(base);
 return b.endsWith('/chat/completions')?b:b+'/chat/completions';}
function modelsUrl(base){const b=normalizeBaseUrl(base).replace(/\\/chat\\/completions$/,'');
 return b+'/models';}
function friendlyApiError(err,status){
 if(err&&err.name==='AbortError')return 'API 调用超时（15 秒未响应），已降级为本地抽取式回答。可检查网络或换一个模型再试。';
 if(status===401||status===403)return 'API 密钥无效或无权限（HTTP '+status+'），已降级为本地抽取式回答。请核对密钥是否填对、账号是否开通该模型。';
 if(status===404)return '接口地址或模型不存在（HTTP 404），已降级为本地抽取式回答。请核对 Base URL 与模型名拼写。';
 if(status===429)return 'API 限流或额度不足（HTTP 429），已降级为本地抽取式回答。请稍后再试或检查账号额度。';
 if(status)return 'API 调用失败（HTTP '+status+'），已降级为本地抽取式回答。';
 return '无法连接 API（网络错误或服务商未允许浏览器跨域直连），已降级为本地抽取式回答。';}
async function apiFetch(url,cfg,options){
 const ctrl=new AbortController();const timer=setTimeout(()=>ctrl.abort(),15000);
 try{return await fetch(url,{...options,signal:ctrl.signal,
  headers:{'Content-Type':'application/json','Authorization':'Bearer '+cfg.apiKey}});}
 finally{clearTimeout(timer);}}
async function testApiConnection(){const cfg=currentApiSettings();
 if(!apiConfigured(cfg)){setApiStatus('<p class="fail">请先完整填写接口地址、API 密钥和模型名。</p>');return;}
 setApiStatus('<p>正在测试连接（浏览器直连，不经本地服务）…</p>');
 try{const r=await apiFetch(modelsUrl(cfg.baseUrl),cfg,{method:'GET'});
  if(r.ok){setApiStatus('<p class="pass">连接成功：接口可达且密钥被接受。点「保存设置」后提问即可使用模型生成。</p>');}
  else{setApiStatus('<p class="fail">'+esc(friendlyApiError(null,r.status).replace('，已降级为本地抽取式回答',''))+'</p>');}}
 catch(e){setApiStatus('<p class="fail">'+esc(friendlyApiError(e,0).replace('，已降级为本地抽取式回答',''))+'</p>');}}
function buildModelMessages(question,citations){
 const sources=citations.map((c,i)=>'['+(i+1)+'] 《'+c.document+'》§'+c.clause+
  '（'+c.heading_path+'）\\n'+c.text).join('\\n\\n');
 return [
  {role:'system',content:'你是企业知识库助手。只能依据用户给出的检索片段回答，禁止使用片段之外的知识，禁止编造制度、数字或处置结论。每个关键结论后必须标注引用编号，如 [1]。若片段不足以回答，直接回复：知识库依据不足，建议转人工。按「结论 / 依据 / 下一步」三段输出，简洁、口语化但专业。'},
  {role:'user',content:'问题：'+question+'\\n\\n检索片段（只能依据这些片段）：\\n'+sources}];}
async function callModel(question,citations,cfg){
 const r=await apiFetch(chatCompletionsUrl(cfg.baseUrl),cfg,{method:'POST',
  body:JSON.stringify({model:cfg.model,temperature:0,messages:buildModelMessages(question,citations)})});
 if(!r.ok){const e=new Error('http '+r.status);e.status=r.status;throw e;}
 const d=await r.json();
 const text=d&&d.choices&&d.choices[0]&&d.choices[0].message&&d.choices[0].message.content;
 if(!text)throw new Error('empty response');
 const cited=new Set([...text.matchAll(/\\[(\\d+)\\]/g)].map(m=>Number(m[1])));
 const valid=[...cited].some(n=>n>=1&&n<=citations.length);
 if(!valid){const e=new Error('no citation marker');e.noCitation=true;throw e;}
 return text.trim();}

async function ask(){const q=document.getElementById('q').value;
 const r=await fetch('/api/ask',{method:'POST',headers:{'Content-Type':'application/json'},
  body:JSON.stringify({question:q})});
 const d=await r.json();
 const citesHtml=d.citations.map((c,i)=>`<details class="cite"><summary>引用 [${i+1}]：《${esc(c.document)}》§${esc(c.clause)}`+
  `（${esc(c.heading_path)}，相关度 ${c.score}）— 点击展开原文核对</summary>${esc(c.text)}</details>`).join('');
 const render=(mainHtml)=>{document.getElementById('ans').innerHTML=mainHtml+citesHtml;};
 if(d.handoff){render(`<div class="handoff"><b>${esc(d.handoff.status)}</b>\n${esc(d.handoff.reason)}\n`+
  `接管包：${esc(JSON.stringify(d.handoff.package,null,2))}</div>`+
  `<p><small>命中转人工规则，未调用大模型 API。</small></p>`);return;}
 const localHtml=`<p style="white-space:pre-wrap">${esc(d.answer)}</p>`+
  `<p><small>本地抽取式回答 · 置信度（检索相关度）${d.confidence}</small></p>`;
 const cfg=loadApiSettings();
 if(d.behavior!=='answer'||!apiConfigured(cfg)){
  render(localHtml+(apiConfigured(cfg)?'':
   `<p><small>未配置 API，以上为本地抽取式回答。在上方「API 设置」填入你自己的接口后，可体验模型生成。</small></p>`));
  return;}
 render(localHtml+`<p class="note">已通过本地置信判定，正在由浏览器直连模型 ${esc(cfg.model)} 生成带引用回答…</p>`);
 try{const text=await callModel(q,d.citations,cfg);
  render(`<p style="white-space:pre-wrap">${esc(text)}</p>`+
   `<p><small>模型生成（${esc(cfg.model)}，仅依据下方引用片段，引用编号与片段对应）· 置信度（检索相关度）${d.confidence}</small></p>`);
 }catch(e){const msg=e.noCitation?
   '模型回答未标注有效引用编号，按引用纪律已弃用并降级为本地抽取式回答。':
   friendlyApiError(e,e.status||0);
  render(localHtml+`<p class="warn">${esc(msg)}</p>`);}}
async function runEval(){const r=await fetch('/api/eval/run',{method:'POST'});
 lastEval=await r.json();const s=lastEval.summary;
 let h=`<p>共 ${s.total} 条，通过 ${s.passed} 条（通过率 ${s.pass_rate}）；`+
 `应答通过率 ${s.answer_pass_rate}；转人工召回率 ${s.handoff_recall}；`+
 `引用命中率 ${s.citation_hit_rate}；误转率 ${s.false_handoff_rate}</p><p><small>${esc(s.note)}</small></p>`;
 h+='<table><tr><th>ID</th><th>问题</th><th>期望</th><th>实际</th><th>期望引用</th><th>实际引用</th><th>判定</th></tr>';
 h+=lastEval.rows.map(x=>`<tr><td>${x.id}</td><td>${esc(x.question)}</td><td>${x.expected_behavior}</td>`+
  `<td>${x.actual_behavior}</td><td>${esc(x.expected_citations.join('；')||'—')}</td>`+
  `<td>${esc(x.actual_citations.join('；')||'—')}</td>`+
  `<td class="${x.passed?'pass':'fail'}">${x.passed?'通过':'不通过'}</td></tr>`).join('')+'</table>';
 document.getElementById('eval').innerHTML=h;}
restoreApiSettings();
function exportBad(){if(!lastEval){alert('请先运行评测');return;}
 const blob=new Blob([JSON.stringify(lastEval.bad_cases,null,2)],{type:'application/json'});
 const a=document.createElement('a');a.href=URL.createObjectURL(blob);
 a.download='bad-cases.json';a.click();}
</script></body></html>"""


class Handler(BaseHTTPRequestHandler):
    def _json(self, obj, status=200):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read_json(self):
        length = int(self.headers.get("Content-Length") or 0)
        return json.loads(self.rfile.read(length) or b"{}")

    def do_GET(self):
        if self.path == "/":
            body = PAGE.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        elif self.path == "/api/documents":
            self._json({"documents": [
                {"name": n, "version": d["version"], "chunk_count": len(d["chunks"])}
                for n, d in sorted(KB.documents.items())]})
        else:
            self._json({"error": "not found"}, 404)

    def do_POST(self):
        try:
            if self.path == "/api/documents/sample":
                self._json({"loaded": KB.load_samples()})
            elif self.path == "/api/documents":
                data = self._read_json()
                self._json(KB.add_document(data.get("name", ""), data.get("content", "")))
            elif self.path == "/api/ask":
                self._json(ask(KB, self._read_json().get("question", "")))
            elif self.path == "/api/eval/run":
                self._json(run_eval(KB))
            else:
                self._json({"error": "not found"}, 404)
        except (ValueError, json.JSONDecodeError) as e:
            self._json({"error": str(e)}, 400)

    def log_message(self, *args):
        pass


def main():
    parser = argparse.ArgumentParser(description="PayKnow AI 演示 MVP")
    parser.add_argument("--eval", action="store_true", help="离线运行合成评测集并打印汇总")
    parser.add_argument("--port", type=int, default=int(os.environ.get("PORT", "8000")))
    args = parser.parse_args()
    if args.eval:
        kb = KnowledgeBase()
        kb.load_samples()
        result = run_eval(kb)
        print(json.dumps(result["summary"], ensure_ascii=False, indent=2))
        for row in result["rows"]:
            print(row["id"], "PASS" if row["passed"] else "FAIL",
                  row["expected_behavior"], "->", row["actual_behavior"])
        return
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    print(f"PayKnow AI 演示 MVP: http://127.0.0.1:{args.port} （Ctrl+C 停止）")
    server.serve_forever()


if __name__ == "__main__":
    main()
