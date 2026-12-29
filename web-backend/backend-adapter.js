/*
 * PayKnow AI 可选后端对接适配器（P4）。
 *
 * 设计约束：
 * 1. 仅在 ?backend=1 且 GET /api/health 成功时启用；否则完全不改动 web/app.js 的静态演示行为。
 * 2. web/ 零字节改动：本文件与 ../web/app.js 同处全局词法作用域，直接复用其渲染函数
 *    （renderDocList / renderEvidence / renderPackage / answerHtml / confHtml / recordAsk 等），
 *    通过 cloneNode 替换 DOM 节点来剥离 app.js 的静态事件监听器，再绑定后端请求。
 * 3. JWT 只存 sessionStorage（关闭标签页即失效），角色从 /api/auth/me 读取，不信任前端角色选择。
 * 4. 后端未启动或请求失败时只更新页面提示，不抛未捕获异常、不输出 console.error。
 */
(function () {
  'use strict';

  const query = new URLSearchParams(location.search);
  if (query.get('backend') !== '1') {
    return;
  }

  const BASE_URL = (query.get('api') || 'http://127.0.0.1:8080').replace(/\/+$/, '');
  const TOKEN_KEY = 'payknow.backend.token';
  let token = '';
  let currentRole = '';
  let currentUsername = '';
  let currentVisibleScopes = [];
  let askSequence = 0;

  const bar = document.getElementById('backendBar');
  const info = document.getElementById('backendInfo');
  const errorBox = document.getElementById('backendError');
  const loginForm = document.getElementById('backendLoginForm');
  const loginBtn = document.getElementById('backendLoginBtn');
  const logoutBtn = document.getElementById('backendLogoutBtn');
  const userInput = document.getElementById('backendUser');
  const passInput = document.getElementById('backendPass');
  const modeBadge = document.getElementById('modeBadge');

  /** 统一 API 请求：自动带 Bearer Token，错误统一转为带 code/message 的异常。 */
  async function api(path, options) {
    const opts = Object.assign({method: 'GET'}, options || {});
    const headers = {Accept: 'application/json'};
    if (token) {
      headers.Authorization = 'Bearer ' + token;
    }
    let body = opts.body;
    if (body !== undefined && typeof body !== 'string') {
      headers['Content-Type'] = 'application/json';
      body = JSON.stringify(body);
    }
    const response = await fetch(BASE_URL + path, {method: opts.method, headers: headers, body: body});
    let payload = null;
    try {
      payload = await response.json();
    } catch (_) {
      payload = null;
    }
    if (!response.ok || !payload || payload.code !== 0) {
      const error = new Error(payload && payload.message ? payload.message : 'HTTP ' + response.status);
      error.code = payload && payload.code ? payload.code : response.status;
      throw error;
    }
    return payload.data;
  }

  function showError(message) {
    if (errorBox) {
      errorBox.textContent = message || '';
    }
  }

  /** cloneNode 会剥离 addEventListener 绑定，从而安全替换 app.js 的静态事件处理。 */
  function detach(id) {
    const node = document.getElementById(id);
    if (!node || !node.parentNode) {
      return null;
    }
    const clone = node.cloneNode(true);
    node.parentNode.replaceChild(clone, node);
    return clone;
  }

  function updateAuthUi() {
    if (token) {
      const scopeText = currentVisibleScopes.length ? currentVisibleScopes.join('/') : '—';
      info.textContent = '已登录：' + currentUsername + ' · ' + currentRole + ' · 可见 ' + scopeText;
      if (loginBtn) {
        loginBtn.hidden = true;
      }
      if (logoutBtn) {
        logoutBtn.hidden = false;
      }
      if (userInput) {
        userInput.value = currentUsername;
      }
      if (passInput) {
        passInput.value = '';
      }
    } else {
      info.textContent = '未登录 · 角色由服务端 JWT 决定';
      if (loginBtn) {
        loginBtn.hidden = false;
      }
      if (logoutBtn) {
        logoutBtn.hidden = true;
      }
    }
    // 静态角色下拉在后端模式下只读，防止产生「前端切角色即可提权」的错觉
    prefs.role = currentRole ? currentRole.toLowerCase() : 'readonly';
    applyRole();
    const settings = document.getElementById('settingsBtn');
    if (settings) {
      settings.disabled = true;
      settings.title = '后端模式下模型配置由服务端环境变量控制，禁止浏览器直连 API';
    }
    const roleSelect = document.getElementById('roleSelect');
    if (roleSelect) {
      roleSelect.value = prefs.role;
      roleSelect.disabled = true;
      roleSelect.title = '后端角色由 JWT 决定，前端切换无效';
    }
    const badge = document.getElementById('modeBadge');
    if (badge) {
      badge.textContent = token ? ('后端 · ' + currentRole) : '后端 · 未登录';
      badge.classList.add('on');
    }
    rebindDocButtons();
    rebindSamples();
    rebindHistory();
  }

  /** 从 /api/documents + /api/documents/{id}/chunks 装配 kb.documents，复用 renderDocList。 */
  async function refreshDocs() {
    if (!token) {
      kb.documents = new Map();
      kb.chunks = [];
      kb.idf = new Map();
      renderDocList();
      rebindDocButtons();
      document.getElementById('docNote').textContent = '后端模式：请先在上方登录，登录后可提问、上传与评测。';
      return;
    }
    try {
      const docs = await api('/api/documents');
      const map = new Map();
      for (const doc of docs) {
        let chunks = [];
        try {
          chunks = await api('/api/documents/' + doc.id + '/chunks');
        } catch (_) {
          chunks = [];
        }
        const meta = {};
        if (doc.doc_version) {
          meta.docVersion = doc.doc_version;
        }
        if (doc.effective_label) {
          meta.effective = doc.effective_label;
        }
        if (doc.scope) {
          meta.scope = doc.scope;
        }
        if (doc.expiry_date) {
          meta.expiry = doc.expiry_date;
        }
        map.set(doc.name, {
          id: doc.id,
          version: doc.version,
          chunks: chunks,
          content: '',
          meta: meta,
          status: doc.status,
          visibility: doc.visibility,
          createdBy: doc.created_by,
          updatedAt: doc.updated_at
        });
      }
      kb.documents = map;
      // 后端模式下检索、切分与分流均由 Java 计算，本地静态索引不再参与回答
      kb.chunks = [];
      kb.idf = new Map();
      renderDocList();
      rebindDocButtons();
      document.getElementById('docNote').textContent =
        '后端知识库共 ' + docs.length + ' 篇（按当前 JWT 可见范围返回）。';
      showError('');
    } catch (err) {
      showError(err.message);
      document.getElementById('docNote').textContent = '加载后端文档失败：' + err.message;
      if (err.code === 40102) {
        logout();
      }
    }
  }

  function rebindDocButtons() {
    document.querySelectorAll('#docList .doc-del, #docList .doc-chunks').forEach(function (btn) {
      const fresh = btn.cloneNode(true);
      btn.parentNode.replaceChild(fresh, btn);
      const name = fresh.dataset.doc;
      if (fresh.classList.contains('doc-chunks')) {
        fresh.addEventListener('click', function () {
          const doc = kb.documents.get(name);
          if (!doc) {
            return;
          }
          document.getElementById('clauseTitle').textContent = name + ' · 后端切分结果';
          document.getElementById('clausePath').textContent =
            '共 ' + doc.chunks.length + ' 个条款片段，引用会落到条款号上';
          document.getElementById('clauseBody').innerHTML = '<div class="chunk-list">' +
            doc.chunks.map(function (c) {
              return '<div class="cite-card"><div class="cite-head"><span class="cite-clause">条款 ' +
                esc(c.clause) + '</span></div><div class="cite-path">' +
                esc((c.heading_path || '').replace(/示例|（虚构）/g, '')) +
                '</div><div class="cite-text md">' + renderMd(c.text) + '</div></div>';
            }).join('') + '</div>';
          openModal('clauseModal');
        });
      } else {
        fresh.addEventListener('click', async function () {
          const doc = kb.documents.get(name);
          if (!doc) {
            return;
          }
          try {
            await api('/api/documents/' + doc.id, {method: 'DELETE'});
            showError('');
            await refreshDocs();
          } catch (err) {
            showError(err.message);
            if (err.code === 40102) {
              logout();
            }
          }
        });
      }
    });
  }

  function rebindSamples() {
    document.querySelectorAll('.samples .sample').forEach(function (btn) {
      const fresh = btn.cloneNode(true);
      btn.parentNode.replaceChild(fresh, btn);
      fresh.addEventListener('click', function () {
        document.getElementById('question').value = fresh.dataset.q;
        setMobile('ask');
        backendAsk(fresh.dataset.q);
      });
    });
  }

  function rebindHistory() {
    document.querySelectorAll('#historyList .hist-item').forEach(function (btn) {
      const fresh = btn.cloneNode(true);
      btn.parentNode.replaceChild(fresh, btn);
      fresh.addEventListener('click', function () {
        document.getElementById('question').value = fresh.dataset.q;
        setMobile('ask');
        backendAsk(fresh.dataset.q);
      });
    });
  }

  /** 渲染 /api/ask 响应：answer 为最终展示答案，local_answer 为黄金对齐基线。 */
  function renderBackendAnswer(question, data) {
    const box = document.getElementById('answer');
    let html = answerHtml(data.answer === null || data.answer === undefined ? '（转人工，无直接答案）' : data.answer, question);
    html += confHtml(data.confidence || 0, data.tier || (data.behavior === 'handoff' ? '已转人工' : ''));
    if (data.fallback_reason) {
      html += '<p class="eval-note">模型降级提示：' + esc(data.fallback_reason) + '</p>';
    }
    if (data.route === 'model' && data.model_status === 'SUCCESS') {
      html += '<p class="eval-note">模型生成回答已通过引用编号校验；下方保留本地摘录用于黄金对齐与排障。</p>';
      html += '<details class="eval-note"><summary>查看本地摘录（local_answer）</summary>' +
        '<div class="md">' + renderMd(data.local_answer || '') + '</div></details>';
    }
    html += feedbackHtml(question, data.behavior);
    box.innerHTML = html;
    bindCiteRefs();
    bindFeedback(question, data.behavior);

    if (data.handoff) {
      renderPackage(data.handoff.package, data.citations || [], question);
    } else {
      renderEvidence(data.citations || [], '引用摘录', question);
    }
    recordAsk(question, data);
    rebindHistory();
  }

  async function backendAsk(question) {
    const q = (question || '').trim();
    if (!q) {
      showError('问题不能为空');
      return;
    }
    if (!token) {
      showError('请先登录后端再提问');
      document.getElementById('answer').innerHTML =
        '<p class="mini-empty">后端模式：请先在上方登录，登录后可提问。</p>';
      return;
    }
    const seq = ++askSequence;
    document.getElementById('answer').innerHTML = '<p class="mini-empty">正在请求后端判定…</p>';
    try {
      const data = await api('/api/ask', {method: 'POST', body: {question: q, scene: currentScene}});
      if (seq !== askSequence) {
        return;
      }
      showError('');
      renderBackendAnswer(q, data);
    } catch (err) {
      if (seq !== askSequence) {
        return;
      }
      showError(err.message);
      document.getElementById('answer').innerHTML = '<p class="fail">' + esc(err.message) + '</p>';
      if (err.code === 40102) {
        logout();
      }
    }
  }

  /** 复用静态评测表格的展示结构，数据来自服务端 classpath 隔离快照。 */
  async function backendEval() {
    if (!token) {
      showError('请先登录后端再运行评测');
      return;
    }
    document.getElementById('evalResult').innerHTML = '<p class="mini-empty">正在请求后端评测…</p>';
    try {
      const data = await api('/api/eval/run', {method: 'POST', body: {scene: currentScene}});
      lastEval = data;
      const s = data.summary;
      const pct = v => v === null || v === undefined ? '—' : Math.round(v * 1000) / 10 + '%';
      const behavior = {answer: '应答', handoff: '转人工', clarify_or_handoff: '澄清'};
      const shortCite = list => list.map(x => x.replace(/^(\d+)-[^ ]*\.md §/, '$1 §')).join('；') || '—';
      document.getElementById('evalResult').innerHTML =
        '<div class="eval-summary">' +
        '<div class="stat"><b>' + s.passed + '/' + s.total + '</b><span>通过 ' + pct(s.pass_rate) + '</span></div>' +
        '<div class="stat"><b>' + pct(s.answer_pass_rate) + '</b><span>应答通过率</span></div>' +
        '<div class="stat"><b>' + pct(s.handoff_recall) + '</b><span>转人工召回</span></div>' +
        '<div class="stat"><b>' + pct(s.citation_hit_rate) + '</b><span>引用命中</span></div>' +
        '<div class="stat"><b>' + pct(s.false_handoff_rate) + '</b><span>误转率</span></div>' +
        '</div><div class="cat-stats">' +
        Object.entries(s.by_category || {}).map(function (entry) {
          return '<span class="cat-stat">' + esc(entry[0]) + ' <b>' + entry[1].passed + '/' + entry[1].total + '</b></span>';
        }).join('') +
        '<span class="cat-stat">用户反馈 bad case 池 <b>' + badPool.length + '</b></span></div>' +
        '<table><colgroup><col style="width:74px"><col><col style="width:38px"><col style="width:38px"><col style="width:110px"><col style="width:130px"><col style="width:42px"></colgroup>' +
        '<thead><tr><th>ID</th><th>问题</th><th>期望</th><th>实际</th><th>期望引用</th><th>实际引用</th><th>判定</th></tr></thead><tbody>' +
        data.rows.map(function (x) {
          return '<tr><td>' + esc(x.id) + '</td><td title="' + esc(x.question) + '">' + esc(x.question) + '</td>' +
            '<td>' + esc(behavior[x.expected_behavior] || x.expected_behavior) + '</td>' +
            '<td>' + esc(behavior[x.actual_behavior] || x.actual_behavior) + '</td>' +
            '<td title="' + esc((x.expected_citations || []).join('；')) + '">' + esc(shortCite(x.expected_citations || [])) + '</td>' +
            '<td title="' + esc((x.actual_citations || []).join('；')) + '">' + esc(shortCite(x.actual_citations || [])) + '</td>' +
            '<td class="' + (x.passed ? 'pass' : 'fail') + '">' + (x.passed ? '通过' : '不通过') + '</td></tr>';
        }).join('') + '</tbody></table><p class="eval-note">' + esc(s.note) + '</p>';
      showError('');
    } catch (err) {
      showError(err.message);
      document.getElementById('evalResult').innerHTML =
        '<p class="fail">评测失败：' + esc(err.message) + '</p>';
    }
  }

  /** 报告页展示服务端审计日志（仅 ADMIN 全量 / OPERATOR 自己，READONLY 40301）。 */
  async function loadBackendAudit() {
    const body = document.getElementById('reportBody');
    body.innerHTML = '<p class="mini-empty">正在读取服务端审计日志…</p>';
    if (!token) {
      body.innerHTML = '<p class="mini-empty">请先登录后端查看服务端审计日志。</p>';
      return;
    }
    try {
      const page = await api('/api/audit-logs?page=1&size=10');
      body.innerHTML = '<h3>服务端审计日志（共 ' + page.total + ' 条，显示最近 ' + page.items.length + ' 条）</h3>' +
        '<table><thead><tr><th>时间</th><th>操作者</th><th>角色</th><th>动作</th><th>结果</th><th>详情</th></tr></thead><tbody>' +
        page.items.map(function (row) {
          return '<tr><td>' + esc(row.event_time || '') + '</td><td>' + esc(row.actor) +
            '</td><td>' + esc(row.role) + '</td><td>' + esc(row.action) +
            '</td><td>' + esc(row.result) + '</td><td title="' + esc(row.detail) + '">' +
            esc(row.detail) + '</td></tr>';
        }).join('') + '</tbody></table>';
      showError('');
    } catch (err) {
      body.innerHTML = '<p class="fail">审计日志不可见：' + esc(err.message) + '</p>';
    }
  }

  async function refreshIdentity() {
    const data = await api('/api/auth/me');
    currentUsername = data.username;
    currentRole = data.role;
    currentVisibleScopes = Array.isArray(data.visible_scopes) ? data.visible_scopes : [];
    updateAuthUi();
    await refreshDocs();
  }

  async function login(username, password) {
    try {
      const data = await api('/api/auth/login', {
        method: 'POST',
        body: {username: username, password: password}
      });
      token = data.access_token;
      sessionStorage.setItem(TOKEN_KEY, token);
      await refreshIdentity();
    } catch (err) {
      token = '';
      sessionStorage.removeItem(TOKEN_KEY);
      showError('登录失败：' + err.message);
    }
  }

  function logout() {
    token = '';
    currentRole = '';
    currentUsername = '';
    currentVisibleScopes = [];
    sessionStorage.removeItem(TOKEN_KEY);
    updateAuthUi();
    refreshDocs();
    document.getElementById('answer').innerHTML =
      '<p class="mini-empty">已退出后端登录。请重新登录后提问。</p>';
  }

  /** 激活后端模式：剥离 app.js 的静态监听器并绑定服务端接口。 */
  function activate() {
    if (bar) {
      bar.hidden = false;
    }
    if (modeBadge) {
      modeBadge.textContent = '后端已连接';
      modeBadge.classList.add('on');
    }

    const askForm = detach('askForm');
    if (askForm) {
      askForm.addEventListener('submit', function (e) {
        e.preventDefault();
        backendAsk(document.getElementById('question').value);
      });
    }
    const loadSamplesBtn = detach('loadSamplesBtn');
    if (loadSamplesBtn) {
      loadSamplesBtn.addEventListener('click', async function () {
        if (!token) {
          showError('请先登录后端');
          return;
        }
        try {
          await api('/api/documents/samples', {
            method: 'POST',
            body: {mode: 'merge', scene: currentScene}
          });
          showError('');
          await refreshDocs();
        } catch (err) {
          showError(err.message);
          if (err.code === 40102) {
            logout();
          }
        }
      });
    }
    const fileInput = detach('fileInput');
    if (fileInput) {
      fileInput.addEventListener('change', async function (e) {
        const errors = [];
        for (const file of e.target.files) {
          try {
            await api('/api/documents', {
              method: 'POST',
              body: {name: file.name, content: await file.text(), visibility: 'PUBLIC'}
            });
          } catch (err) {
            errors.push(file.name + '：' + err.message);
          }
        }
        showError(errors.join('；'));
        e.target.value = '';
        await refreshDocs();
      });
    }
    const runEvalBtn = detach('runEvalBtn');
    if (runEvalBtn) {
      runEvalBtn.addEventListener('click', backendEval);
    }
    const sceneSelect = detach('sceneSelect');
    if (sceneSelect) {
      sceneSelect.addEventListener('change', function (e) {
        currentScene = e.target.value;
        prefs.scene = currentScene;
        savePrefs();
        renderSamples();
        rebindSamples();
        document.getElementById('evalIntro').textContent =
          (window.PAYKNOW_SCENES[currentScene].label || currentScene) +
          ' 场景 ' + (window.PAYKNOW_SCENES[currentScene].evalCases
            ? window.PAYKNOW_SCENES[currentScene].evalCases.length : 45) +
          ' 条评测题，在服务端隔离快照上运行。';
      });
    }
    const exportBadBtn = detach('exportBadBtn');
    if (exportBadBtn) {
      exportBadBtn.addEventListener('click', function () {
        if (!lastEval) {
          document.getElementById('evalResult').innerHTML = '<p class="fail">先跑一遍评测。</p>';
          return;
        }
        download('backend-bad-cases.json',
          JSON.stringify([].concat(lastEval.bad_cases || [], badPool), null, 2));
      });
    }
    const tabReport = detach('tabReport');
    if (tabReport) {
      tabReport.addEventListener('click', function () {
        setView('report');
        setMobile('report');
        loadBackendAudit();
      });
    }
    detach('roleSelect');
    detach('settingsBtn');

    if (loginForm) {
      loginForm.addEventListener('submit', function (e) {
        e.preventDefault();
        login((userInput.value || '').trim(), passInput.value || '');
      });
    }
    if (logoutBtn) {
      logoutBtn.addEventListener('click', logout);
    }

    // 恢复本标签页内已有的 sessionStorage Token（不写 localStorage）
    token = sessionStorage.getItem(TOKEN_KEY) || '';
    if (token) {
      refreshIdentity().catch(function () {
        logout();
      });
    } else {
      updateAuthUi();
      refreshDocs();
      document.getElementById('answer').innerHTML =
        '<p class="mini-empty">后端模式：请先在上方登录，登录后可提问、上传与评测。</p>';
    }
  }

  // 健康检查失败时完全静默，静态演示功能保持原样
  fetch(BASE_URL + '/api/health', {method: 'GET'})
    .then(function (response) {
      if (!response.ok) {
        return null;
      }
      return response.json();
    })
    .then(function (payload) {
      if (payload && payload.status === 'UP') {
        activate();
      }
    })
    .catch(function () {
      /* 后端未启动：不发起其他请求、不报错，沿用静态演示 */
    });
})();
