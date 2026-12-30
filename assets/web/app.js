/* CarLink Toolkit 前端 —— 纯原生 JS，无外部依赖，完全离线 */
'use strict';

const $ = (s, r) => (r || document).querySelector(s);
const $$ = (s, r) => Array.from((r || document).querySelectorAll(s));
const esc = s => String(s == null ? '' : s).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));

let LOGSEQ = 0;
let curJob = null, curJobTimer = null;

async function api(name, params) {
  const r = await fetch('/api/' + name, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(params || {})
  });
  return await r.json();
}
/* 用 XHR 上传：能看进度，也能在失败时拿到明确的中文原因 */
function uploadFile(file, onPct) {
  return new Promise((resolve, reject) => {
    const x = new XMLHttpRequest();
    x.open('POST', '/api/upload?name=' + encodeURIComponent(file.name), true);
    x.onprogress = e => { if (onPct && e.lengthComputable) onPct(Math.round(e.loaded / e.total * 100)); };
    x.onerror = () => reject(new Error('连不上本地服务，请确认程序窗口还在运行'));
    x.onabort = () => reject(new Error('上传被中断'));
    x.onload = () => {
      let j = null;
      try { j = JSON.parse(x.responseText); } catch (e) { }
      if (x.status >= 200 && x.status < 300 && j && j.ok) resolve(j);
      else reject(new Error((j && (j.error || j.message)) || ('服务返回 ' + x.status)));
    };
    x.send(file);
  });
}
function download(name) { window.location = '/download/' + encodeURIComponent(name); }

let toastTimer = null;
function toast(msg, kind) {
  const t = $('#toast');
  t.textContent = msg;
  t.style.background = kind === 'error' ? 'var(--danger)' : kind === 'ok' ? 'var(--ok)' : 'var(--text)';
  t.classList.add('on');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.remove('on'), 2600);
}

/* ------------------------------------------------------------ 日志面板 */
/* 三类日志：op=界面发起的操作 / res=执行返回 / sys=过程细节（可隐藏） */
const LOG_KIND = { op: '操作', res: '返回', sys: '细节' };
let logAutoscroll = true;
let logCache = [];

function renderLogAgain() {
  const box = $('#logbox');
  box.innerHTML = '';
  logCache.forEach(l => pushLog(Object.assign({ _replay: true }, l)));
  if (logAutoscroll) box.scrollTop = box.scrollHeight;
}

function fmtDur(ms) {
  ms = Number(ms || 0);
  if (ms <= 0) return '';
  if (ms < 1000) return ms + ' 毫秒';
  if (ms < 60000) return (ms / 1000).toFixed(1) + ' 秒';
  return Math.floor(ms / 60000) + ' 分 ' + Math.round((ms % 60000) / 1000) + ' 秒';
}

function pushLog(l) {
  const box = $('#logbox');
  const kind = l.k || 'sys';
  if (l._replay !== true) {
    logCache.push(l);
    if (logCache.length > 800) logCache.shift();
  }
  // 默认只看「操作 / 返回」；细节（sys）折叠起来，但警告和错误始终显示
  const lvl = l.lvl || 'info';
  const loud = (lvl === 'warn' || lvl === 'error');
  if (kind === 'sys' && !loud && !$('#ckLogDetail').checked) return;
  const d = document.createElement('div');
  d.className = 'lg lg-' + kind + ' l-' + (l.lvl || 'info');

  const t = document.createElement('span');
  t.className = 'lg-t';
  t.textContent = l.t || '';
  d.appendChild(t);

  const tag = document.createElement('span');
  tag.className = 'lg-tag lg-tag-' + kind;
  tag.textContent = LOG_KIND[kind] || '细节';
  d.appendChild(tag);

  const m = document.createElement('span');
  m.className = 'lg-m';
  m.textContent = l.m || '';
  d.appendChild(m);

  const du = fmtDur(l.d);
  if (du) {
    const s = document.createElement('span');
    s.className = 'lg-dur';
    s.textContent = du;
    d.appendChild(s);
  }
  box.appendChild(d);
  while (box.children.length > 800) box.removeChild(box.firstChild);
  if (logAutoscroll) box.scrollTop = box.scrollHeight;
}
async function pollLogs() {
  try {
    const r = await fetch('/api/logs?since=' + LOGSEQ);
    const j = await r.json();
    (j.lines || []).forEach(l => { LOGSEQ = Math.max(LOGSEQ, l.i); pushLog(l); });
  } catch (e) { }
}

/* ------------------------------------------------------------ 状态 */
async function refreshState() {
  const s = await api('state');
  $('#adbPath').value = s.adb_path || '';
  $('#adbVer').textContent = s.adb_version || (s.adb_ok ? '' : '（未找到 adb）');
  const sel = $('#selDev');
  const keep = sel.value;
  sel.innerHTML = '';
  (s.devices || []).forEach(d => {
    const o = document.createElement('option');
    o.value = d.serial;
    o.textContent = d.serial + (d.model ? '  · ' + d.model : '') + ' [' + d.state + ']';
    sel.appendChild(o);
  });
  if (s.serial) sel.value = s.serial; else if (keep) sel.value = keep;
  if (s.serial && !(s.devices || []).some(d => d.serial === s.serial)) {
    const o = document.createElement('option'); o.value = s.serial; o.textContent = s.serial + '（未连接）';
    sel.appendChild(o); sel.value = s.serial;
  }
  fillDevTable(s.devices || []);
  if ($('#inManual') && !$('#inManual').value.trim() && s.host) $('#inManual').value = s.host;
  return s;
}
function fillDevTable(devs) {
  const tb = $('#tbDev'); tb.innerHTML = '';
  if (!devs.length) { tb.innerHTML = '<tr><td colspan="3" class="empty">暂无设备</td></tr>'; return; }
  devs.forEach(d => {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td class="mono">' + esc(d.serial) + '</td><td>' +
      '<span class="pill ' + (d.state === 'device' ? 'ok' : 'warn') + '">' + esc(d.state) + '</span></td><td>' + esc(d.model || '') + '</td>';
    tr.onclick = () => selRow(tb, tr);
    tb.appendChild(tr);
  });
}
function selRow(tbody, tr) {
  $$('tr', tbody).forEach(x => x.classList.remove('sel'));
  tr.classList.add('sel');
}
const selectedIn = tb => { const t = $('tr.sel', tb); return t ? Array.from(t.children).map(td => td.textContent) : null; };

/* ------------------------------------------------------------ 导航 */
function go(page) {
  $$('#nav button').forEach(b => b.classList.toggle('on', b.dataset.p === page));
  $$('section.page').forEach(s => s.classList.toggle('on', s.id === 'p-' + page));
  if (page === 'shell') loadQuick();
  if (page === 'apps' && !$('#tbApps').children.length) loadApps();
  if (page === 'procs' && !$('#tbProcs').children.length) loadProcs();
  if (page === 'perf' && !$('#tbMem').children.length) loadPerf();
  if (page === 'boot' && !$('#tbBoot').children.length) loadBoot();
  if (page === 'install' && !$('#tbDevApk').children.length) loadDevApks();
  if (page === 'files' && !$('#tbFiles').children.length) loadFiles();
  if (page === 'device' && !$('#kvInfo').children.length) loadInfo();
}

/* ------------------------------------------------------------ 设备页 */
async function loadInfo() {
  const kv = $('#kvInfo');
  kv.innerHTML = '<dt class="muted">读取中…</dt><dd></dd>';
  try {
    const j = await api('device.info');
    const i = j.info || {};
    const keys = [['型号', i.model], ['品牌', i.brand], ['制造商', i.manufacturer], ['平台', i.board],
    ['设备代号', i.device], ['序列号', i.serial], ['Android', i.android], ['SDK', i.sdk],
    ['Build', i.build], ['ABI', i.abi], ['分辨率', i.resolution], ['密度', i.density],
    ['IP', i.ip], ['CPU', i.cpu], ['Shell 身份', i.shell_user], ['root', i.root ? '是' : '否'],
    ['SA8155', i.is8155 ? '是' : '否'], ['指纹', i.fingerprint]];
    kv.innerHTML = keys.filter(k => k[1]).map(k =>
      '<dt>' + esc(k[0]) + '</dt><dd>' + esc(k[1]) + '</dd>').join('') || '<dt class="muted">无数据</dt>';
    kv._data = i;
  } catch (e) { kv.innerHTML = '<dt class="muted">失败</dt><dd>' + esc(e) + '</dd>'; }
}
async function loadNets() {
  const j = await api('discover.nets');
  const sel = $('#selNet'); sel.innerHTML = '';
  (j.nets || []).forEach(n => { const o = document.createElement('option'); o.value = n; o.textContent = n; sel.appendChild(o); });
}
let scanJob = null, scanTimer = null;
async function startScan() {
  const nets = [$('#selNet').value].filter(Boolean);
  const ports = $('#inPorts').value.split(/[,\s]+/).filter(Boolean).map(Number).filter(n => n > 0) || [5555];
  const workers = parseInt($('#inWorkers').value) || 256;
  $('#tbCand').innerHTML = '';
  $('#scanBar').style.width = '0';
  const j = await api('discover.scan', { nets, ports, workers });
  scanJob = j.job;
  clearInterval(scanTimer);
  scanTimer = setInterval(pollScan, 500);
}
async function pollScan() {
  if (!scanJob) return;
  const j = await api('job', { id: scanJob.id });
  if (!j.job) return;
  scanJob = j.job;
  $('#scanBar').style.width = (scanJob.pct || 0) + '%';
  $('#scanProg').textContent = (scanJob.pct || 0) + '%  发现 ' + (scanJob.found || []).length + ' 个';
  const tb = $('#tbCand'); tb.innerHTML = '';
  (scanJob.found || []).forEach(f => {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td class="mono">' + esc(f.ip) + '</td><td>' + f.port + '</td><td>' + esc(f.model || '') +
      '</td><td>' + (f.adb ? '<span class="pill ok">已连接</span>' : esc(f.msg || '端口开放')) + '</td>';
    tr.ondblclick = () => connectTo(f.ip, f.port);
    tr.onclick = () => selRow(tb, tr);
    tb.appendChild(tr);
  });
  if (scanJob.state !== 'running') { clearInterval(scanTimer); scanJob = null; refreshState(); }
}
async function connectTo(ip, port) {
  const prog = $('#scanProg');
  if (prog) prog.textContent = '正在连接 ' + ip + ':' + port + '；若车机要求配对或弹出“允许 USB 调试”，请按提示操作…';
  const j = await api('device.connect', { ip, port });
  if (j.ok) {
    toast('已连接 ' + ip + ':' + port, 'ok');
    if (prog) prog.textContent = '已连接 ' + ip + ':' + port;
    await refreshState(); loadInfo();
  } else if (j.need_pair) {
    if (prog) prog.textContent = '发现车机无线调试端口 ' + ip + ':' + port + '，需要配对码';
    toast((j.pair_hint || '该端口需要无线调试配对：请在车机打开“使用配对码配对设备”，输入 6 位配对码后点“配对并连接”'), 'error');
    const pc = $('#inPairCode');
    if (pc) { pc.focus(); try { pc.scrollIntoView({ block: 'center' }); } catch (e) {} }
  } else {
    if (prog) prog.textContent = '';
    toast('连接失败：' + (j.msg || '未知错误'), 'error');
  }
  return j;
}

let pairTimer = null;
async function startPair() {
  const code = ($('#inPairCode').value || '').trim();
  if (!/^\d{4,8}$/.test(code)) { toast('请输入车机上“使用配对码配对设备”显示的 6 位配对码', 'error'); return; }
  let raw = ($('#inManual').value || '').trim();
  let ip = '';
  let pairPort = 0;
  const pm = raw.match(/^(\d{1,3}(?:\.\d{1,3}){3})(?::(\d+))?$/);
  if (pm) {
    ip = pm[1];
    pairPort = parseInt(pm[2] || '0', 10) || 0;
  } else {
    const t = $('#tbCand tr.sel') || $('#tbCand tr');
    if (t && t.children.length) ip = t.children[0].textContent.trim();
    if (!/^\d{1,3}(\.\d{1,3}){3}$/.test(ip)) ip = '';
  }
  $('#pairState').textContent = pairPort > 0
    ? ('正在配对 ' + ip + ':' + pairPort + '（手动配对端口）…')
    : '正在搜索配对端口并配对…';
  $('#btnPair').disabled = true;
  clearInterval(pairTimer);
  let r;
  try { r = await api('device.pair', { code, ip, pair_port: pairPort }); }
  catch (e) { $('#pairState').textContent = ''; $('#btnPair').disabled = false; toast('配对请求失败：' + e, 'error'); return; }
  const job = r.job;
  if (!job) { $('#pairState').textContent = ''; $('#btnPair').disabled = false; toast(r.error || r.msg || '启动配对失败', 'error'); return; }
  const jobId = job.id;
  pairTimer = setInterval(async () => {
    let res;
    try { res = await api('job', { id: jobId }); } catch (e) { return; }
    const jb = res.job;
    if (!jb) { clearInterval(pairTimer); $('#btnPair').disabled = false; return; }
    const logs = jb.log || [];
    const last = logs.length ? logs[logs.length - 1].m : '';
    $('#pairState').textContent = last || ('配对中 ' + (jb.pct || 0) + '%');
    if (jb.state !== 'running') {
      clearInterval(pairTimer);
      $('#btnPair').disabled = false;
      if (jb.state === 'done' && !jb.error) {
        const f = (jb.found || [])[0];
        if (f && f.ip) $('#inManual').value = f.ip + ':' + f.port;
        $('#pairState').textContent = f ? ('配对并连接成功 ' + f.ip + ':' + f.port) : '配对成功';
        toast(f ? ('配对成功，已连接 ' + f.ip + ':' + f.port) : '配对成功', 'ok');
        $('#inPairCode').value = '';
        await refreshState(); loadInfo(); checkGate();
      } else {
        $('#pairState').textContent = '';
        toast(jb.error || '配对失败', 'error');
      }
    }
  }, 400);
}

/* ------------------------------------------------------------ 安装页
   与参考实现一致：电脑文件 / 车机目录 → 安装队列 → 逐个顺序安装 */
const queue = [];        // {path,name,pkg,size,kind,state,pct,msg}  state:0等待 1进行中 2完成 3失败
let queueRunning = false;

/* 安装参数固定：参考实现只有一条链路（JDWP 免确认静默安装），不给用户挑策略 */
const INSTALL_FIXED = {
  strategy: 'jdwp', replace: true, allow_test: true, allow_downgrade: true,
  grant: true, pre_settings: false, dry_run: false, keep_remote: false,
  installer: 'com.android.packageinstaller', wait_secs: 10
};

function fmtBytes(n) {
  n = Number(n) || 0;
  for (const u of ['B', 'KB', 'MB', 'GB']) {
    if (n < 1024 || u === 'GB') return (u === 'B' ? n.toFixed(0) : n.toFixed(1)) + ' ' + u;
    n /= 1024;
  }
}
function shortName(p) { return String(p || '').replace(/\\/g, '/').split('/').pop() || p; }

/* ---------- 安装队列 ---------- */
const ST_TXT = ['等待', '进行中', '完成', '失败'];
const ST_CLS = ['', 'warn', 'ok', 'bad'];
function renderQueue() {
  const tb = $('#tbQueue');
  tb.innerHTML = '';
  if (!queue.length) {
    tb.innerHTML = '<tr><td colspan="3" class="empty">队列为空：从上面两块加入 APK</td></tr>';
  } else {
    queue.forEach(j => {
      const tr = document.createElement('tr');
      const pct = Math.max(0, Math.min(100, Math.round(j.pct || 0)));
      tr.innerHTML =
        '<td class="mono">' + esc(j.name || shortName(j.path)) +
        (j.pkg ? ' <span class="muted">· ' + esc(j.pkg) + '</span>' : '') + '</td>' +
        '<td><div class="bar" style="margin:0"><i style="width:' + pct + '%"></i></div></td>' +
        '<td><span class="pill ' + ST_CLS[j.state] + '">' + ST_TXT[j.state] + '</span></td>';
      tr.title = j.path + (j.msg ? '\n' + j.msg : '');
      tb.appendChild(tr);
    });
  }
  const done = queue.filter(j => j.state === 2).length;
  $('#qSummary').textContent = '队列：' + queue.length + ' 个任务，已完成 ' + done + ' 个';
}
function setPcHint() {
  $('#pcHint').textContent = $('#inPcPath').value.trim()
    ? '已选中本地 APK' : '点这里选择手机里的 APK';
}

/* ---------- 电脑文件 ---------- */
async function addPcToQueue() {
  const raw = $('#inPcPath').value.trim();
  if (!raw) { toast('请先选择本地 APK', 'error'); return; }
  if (!/\.apk$/i.test(raw)) { toast('不是 .apk：' + shortName(raw), 'error'); return; }
  let path = raw, size = 0, pkg = '';
  try {
    const an = await api('analyze', { files: [raw] });
    const info = (an.rows || [])[0] || {};
    if (info.temp) path = info.temp;
    size = info.size || 0;
    pkg = info.package || '';
  } catch (e) { /* 解析不出来也不影响入队，包名可以在上面手填 */ }
  queue.push({
    path: path, name: shortName(raw), pkg: $('#inPkg').value.trim() || pkg,
    size: size, kind: 'local', state: 0, pct: 0, msg: ''
  });
  renderQueue(); toast('已加入队列', 'ok');
}
/* 拖放进来的只能拿到浏览器 File，先上传再入队；大文件建议用「浏览…」直接读本机磁盘 */
async function addApkFiles(files) {
  for (const f of files) {
    if (!/\.apk$/i.test(f.name)) {
      toast(/\.apks?$|\.xapk$/i.test(f.name)
        ? '暂不支持分包 ' + f.name + '，请先合并成单个 .apk'
        : '跳过非 APK：' + f.name, 'error');
      continue;
    }
    try {
      toast('上传中 ' + f.name + ' 0%');
      const up = await uploadFile(f, pct => toast('上传中 ' + f.name + ' ' + pct + '%'));
      if (!up.ok) { toast('上传失败 ' + f.name + '：' + (up.error || '未知原因'), 'error'); continue; }
      let pkg = '';
      try { const an = await api('analyze', { files: [up.temp] }); pkg = ((an.rows || [])[0] || {}).package || ''; } catch (e) { }
      queue.push({
        path: up.temp, name: f.name, pkg: $('#inPkg').value.trim() || pkg,
        size: f.size || 0, kind: 'local', state: 0, pct: 0, msg: ''
      });
      renderQueue();
    } catch (e) {
      toast('上传 ' + f.name + ' 失败：' + (e && e.message || e) + '（大文件请用「浏览…」）', 'error');
    }
  }
}

/* ---------- 车机目录 ---------- */
async function loadDevApks() {
  const dir = ($('#inDevApkDir').value || '/sdcard/Download').trim();
  const j = await api('dev.apks', { dir });
  const tb = $('#tbDevApk'); tb.innerHTML = '';
  const rows = j.rows || [];
  rows.forEach(r => {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td class="mono">' + esc(r.name) + '</td><td class="num">' + fmtBytes(r.size) + '</td>';
    tr.onclick = () => tr.classList.toggle('sel');   // 可多选
    tr._data = r; tb.appendChild(tr);
  });
  if (!rows.length) {
    tb.innerHTML = '<tr><td colspan="2" class="empty">' + esc(j.error || '这个目录里没有 APK') + '</td></tr>';
  }
}
async function addDevToQueue() {
  const rows = $$('#tbDevApk tr.sel');
  if (!rows.length) { toast('请先在车机目录里选中文件', 'error'); return; }
  rows.forEach(tr => {
    const d = tr._data; if (!d) return;
    queue.push({
      path: d.path, name: d.name || shortName(d.path), pkg: '',
      size: d.size || 0, kind: 'device', state: 0, pct: 0, msg: ''
    });
  });
  renderQueue(); toast('已加入 ' + rows.length + ' 个任务', 'ok');
}

/* ---------- 顺序安装（一次装一个，装完再装下一个，和参考实现一致） ---------- */
function installOpts(file, pkg) {
  return Object.assign({ files: [file], package: pkg || '' }, INSTALL_FIXED);
}
/* 往安装日志区追加一行（后端日志和本地流水都走这里，谁先来谁先显示） */
function say(s) {
  const box = $('#instLog');
  box.textContent += (box.textContent ? '\n' : '') + s;
  box.scrollTop = box.scrollHeight;
}
/* 等一个后台任务跑完。后端每写一条 job.log 就追加一行，
   注意是「追加」不是「覆盖」——后端可能在第一条日志之前就失败返回，
   那时 job.log 是空的，覆盖写会把本地流水也一起抹掉。 */
function waitJob(id, job) {
  return new Promise((resolve, reject) => {
    let seen = 0;
    const t = setInterval(async () => {
      try {
        const j = await api('job', { id: id });
        if (!j.job) { clearInterval(t); reject(new Error('任务已消失')); return; }
        curJob = j.job;
        const lg = curJob.log || [];
        for (let i = seen; i < lg.length; i++) say('    [' + (lg[i].t || '') + '] ' + (lg[i].m || ''));
        seen = lg.length;
        if (job) { job.pct = curJob.pct || 0; renderQueue(); }
        if (curJob.state !== 'running') { clearInterval(t); resolve(curJob); }
      } catch (e) { clearInterval(t); reject(e); }
    }, 400);
  });
}
async function startQueue() {
  if (queueRunning) return;
  if (!queue.length) { toast('队列为空', 'error'); return; }
  queueRunning = true;
  $('#btnInstall').disabled = true;
  $('#instLog').textContent = '';
  say('▶ 开始安装：共 ' + queue.length + ' 个任务');
  let firstErr = '';
  for (let i = 0; i < queue.length; i++) {
    const job = queue[i];
    job.state = 1; job.pct = 0; job.msg = ''; renderQueue();
    say('· [' + (i + 1) + '/' + queue.length + '] ' + (job.name || shortName(job.path)));
    try {
      const j = await api('install.start', installOpts(job.path, job.pkg));
      curJob = j.job;
      say('    已下发安装任务 ' + curJob.id);
      const fin = await waitJob(curJob.id, job);
      const r = (fin.results || [])[0] || {};
      if (r.ok) {
        job.state = 2; job.pct = 100;
        job.msg = '完成（' + (r.stage || 'jdwp') + '）';
        say('    ✔ 完成（' + (r.stage || 'jdwp') + '）');
      } else {
        job.state = 3; job.msg = r.message || '失败';
        say('    ✘ 失败：' + (r.message || '未知原因'));
        if (!firstErr) firstErr = r.message || '未知原因';
      }
    } catch (e) {
      job.state = 3; job.msg = String((e && e.message) || e);
      say('    ✘ 请求失败：' + job.msg);
      if (!firstErr) firstErr = job.msg;
    }
    curJob = null;
    renderQueue();
  }
  queueRunning = false;
  $('#btnInstall').disabled = false;
  const ok = queue.filter(j => j.state === 2).length;
  say('■ 安装队列结束：' + ok + '/' + queue.length + ' 成功' + (firstErr ? '　首个错误：' + firstErr : ''));
  toast(ok === queue.length ? ('安装完成 ' + ok + '/' + queue.length)
                            : ('安装失败：' + firstErr), ok === queue.length ? 'ok' : 'error');
}
/* 从文件页直接装车机上的 APK：入队并立刻开始 */
async function runInstallJob(files) {
  if (!files || !files.length) { toast('先选一个 APK', 'error'); return; }
  go('install');
  queue.length = 0;
  files.forEach(p => queue.push({
    path: p, name: shortName(p), pkg: '', size: 0,
    kind: /^[a-zA-Z]:[\\/]/.test(p) ? 'local' : 'device',
    state: 0, pct: 0, msg: ''
  }));
  renderQueue();
  await startQueue();
}

/* ---------- 本机文件浏览：点「浏览…」直接读电脑磁盘，不经浏览器上传 ---------- */
let localPath = '';
async function openLocalPick() {
  $('#localMask').classList.add('on');
  await loadLocal('');
}
async function loadLocal(path) {
  const j = await api('local.list', { path });
  localPath = j.path || path || '';
  $('#inLocalPath').value = localPath;
  const tb = $('#tbLocal'); tb.innerHTML = '';
  const rows = j.rows || [];
  if (j.error) { tb.innerHTML = '<tr><td colspan="2" class="empty">打不开：' + esc(j.error) + '</td></tr>'; return; }
  if (!rows.length) { tb.innerHTML = '<tr><td colspan="2" class="empty">这个目录里没有子目录或 APK</td></tr>'; return; }
  rows.forEach(r => {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td>' + (r.dir ? '📁 ' : '📦 ') + esc(r.name) + '</td><td class="num">' +
      (r.dir ? '' : fmtBytes(r.size)) + '</td>';
    tr.onclick = () => selRow(tb, tr);
    tr.ondblclick = async () => {
      if (r.dir) { await loadLocal(r.path); }
      else {
        $('#inPcPath').value = r.path;
        try {
          const an = await api('analyze', { files: [r.path] });
          $('#inPkg').value = ((an.rows || [])[0] || {}).package || '';
        } catch (e) { }
        setPcHint();
        $('#localMask').classList.remove('on');
        toast('已选中：' + r.name, 'ok');
      }
    };
    tr._data = r; tb.appendChild(tr);
  });
}

/* ------------------------------------------------------------ 应用页 */
let appsCache = [];
let appJobTimer = null, appJobId = null;

/* 后台读取：点刷新立刻返回，读完一个显示一个，不挡住其它操作 */
async function loadApps() {
  if (appJobTimer) { clearInterval(appJobTimer); appJobTimer = null; }
  if (appJobId) { try { await api('job.cancel', { id: appJobId }); } catch (e) { } appJobId = null; }
  const j = await api('apps.start', {
    system: $('#ckSys').checked,
    version: $('#ckVer').checked,
    label: $('#ckLabel').checked
  });
  if (!j.job) { toast(j.error || '读取失败', 'error'); return; }
  appsCache = [];
  renderApps();
  const id = j.job.id;
  appJobId = id;
  appJobTimer = setInterval(async () => {
    let r;
    try { r = await api('job', { id }); } catch (e) { return; }
    const job = r.job;
    if (!job) { clearInterval(appJobTimer); appJobTimer = null; return; }
    appsCache = (job.results || []).slice().sort(cmpApp);
    renderApps(job.state === 'running' ? job : null);
    if (job.state !== 'running') {
      clearInterval(appJobTimer); appJobTimer = null;
      const n = (job.results || []).length;
      if (job.state === 'done') toast('应用列表读取完成，共 ' + n + ' 个', 'ok');
      else if (job.state === 'cancelled') toast('已取消，读到 ' + n + ' 个');
      else toast('读取失败：' + (job.error || ''), 'error');
    }
  }, 900);
}

function cmpApp(a, b) {
  const sa = a.system ? 1 : 0, sb = b.system ? 1 : 0;
  if (sa !== sb) return sa - sb;
  return String(a.package).localeCompare(String(b.package));
}
function renderApps(progress) {
  const kw = $('#inAppFilter').value.trim().toLowerCase();
  const tb = $('#tbApps'); tb.innerHTML = '';
  const rows = appsCache.filter(r => !kw ||
    r.package.toLowerCase().includes(kw) ||
    (r.label || '').toLowerCase().includes(kw) ||
    (r.version || '').toLowerCase().includes(kw));
  rows.forEach(r => {
    const tr = document.createElement('tr');
    const name = r.label
      ? '<b>' + esc(r.label) + '</b>'
      : '<span class="muted">—</span>';
    tr.innerHTML = '<td>' + name + '</td><td class="mono">' + esc(r.package) + '</td><td>' +
      esc(r.version || '') + '</td><td>' +
      (r.system ? '系统' : '三方') + '</td><td>' + (r.disabled ? '<span class="pill bad">已禁用</span>' : '<span class="pill ok">正常</span>') +
      '</td><td class="mono muted" style="font-size:11px">' + esc(r.apk || '') + '</td>';
    tr.onclick = () => selRow(tb, tr);
    tr._data = r;
    tb.appendChild(tr);
  });
  $('#appCount').textContent = progress
    ? ('读取中 ' + (progress.done || 0) + ' / ' + (progress.total || '?') + '（已显示 ' + rows.length + ' 个）')
    : ('共 ' + rows.length + ' 个');
}

/* 需要二次确认的动作 */
const ACT_CONFIRM = {
  stop: {
    title: '强制停止应用',
    body: a => `确定强制停止 <b>${esc(a.name)}</b> 吗？<br>未保存的数据会丢失。`,
    done: '已强制停止'
  },
  clear: {
    title: '清除应用数据', danger: true,
    body: a => `确定清除 <b>${esc(a.name)}</b> 的全部数据吗？<br>` +
      `<span class="muted">登录状态、缓存、设置、本地文件都会被删除，且无法恢复。</span>`,
    done: '已清除数据'
  },
  disable: {
    title: '禁用应用',
    body: a => `确定禁用 <b>${esc(a.name)}</b> 吗？<br>` +
      `<span class="muted">图标会从桌面消失；禁用系统组件可能影响设备稳定性。</span>`,
    done: '已禁用'
  },
  enable: {
    title: '启用应用',
    body: a => `确定启用 <b>${esc(a.name)}</b> 吗？`,
    done: '已启用'
  },
  uninstall: {
    title: '卸载应用', danger: true,
    body: a => `确定卸载 <b>${esc(a.name)}</b> 吗？<br>` +
      `<span class="muted">应用及其数据会被移除，且无法恢复。</span>`,
    done: '已卸载'
  },
};

async function appAction(act) {
  const tr = $('#tbApps tr.sel');
  if (!tr) { toast('先选一个应用', 'error'); return; }
  const d = tr._data;
  const cfg = ACT_CONFIRM[act];
  if (cfg) {
    const ok = await confirmBox(cfg.title,
      cfg.body({ name: d.label || d.package }) +
      `<div class="mono muted" style="margin-top:8px;font-size:12px">${esc(d.package)}</div>`,
      cfg.danger !== false);
    if (!ok) return;
  }
  toast('执行中…');
  const j = await api('app.action', { action: act, package: d.package });
  if (j.ok) toast((cfg && cfg.done) || (act + ' 完成'), 'ok');
  else toast(act + ' 失败：' + (j.out || '未知错误'), 'error');
  if (['uninstall', 'disable', 'enable', 'clear'].includes(act)) loadApps();
}
async function exportApk() {
  const tr = $('#tbApps tr.sel');
  if (!tr) { toast('先选一个应用', 'error'); return; }
  toast('正在导出…');
  const j = await api('app.export', { package: tr._data.package, apk: tr._data.apk });
  if (j.ok && j.file) { download(j.file); toast('已导出', 'ok'); }
  else toast('导出失败：' + (j.out || j.error), 'error');
}

/* ------------------------------------------------------------ 性能页 */
let perfTimer = null;
async function loadPerf() {
  const j = await api('perf.all');
  const mem = j.mem || {};
  const tb = $('#tbMem'); tb.innerHTML = '';
  const rows = mem.rows || [];
  rows.forEach(r => {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td>' + esc(r.name) + '</td><td class="num">' + esc(r.value) +
      '</td><td class="muted">' + esc(r.note || '') + '</td>';
    tb.appendChild(tr);
  });
  if (!rows.length) {
    tb.innerHTML = '<tr><td colspan="3" class="empty">' +
      esc(mem.error || '读不到内存信息') + '</td></tr>';
  }
  $('#memSummary').textContent = mem.error ? '读取失败'
    : ('已用 ' + (mem.used_pct || 0) + '% · 共 ' + (rows[0] ? rows[0].value : ''));

  const cpu = j.cpu || {};
  const tb2 = $('#tbCpu'); tb2.innerHTML = '';
  const crows = cpu.rows || [];
  crows.forEach(r => {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td class="num">' + esc(r.load) + '</td><td class="mono">' + esc(r.proc) +
      '</td><td class="muted">' + esc(r.detail || '') + '</td>';
    tb2.appendChild(tr);
  });
  if (!crows.length) {
    tb2.innerHTML = '<tr><td colspan="3" class="empty">' +
      esc(cpu.error || '读不到 CPU 占用') + '</td></tr>';
  }
  $('#cpuSummary').textContent = crows.length ? ('共 ' + crows.length + ' 条')
    : (cpu.error ? '读取失败' : '暂无数据');
}
function perfAutoTick() {
  if ($('#ckPerfAuto').checked && $('#p-perf').classList.contains('on')) loadPerf();
}

/* ------------------------------------------------------------ 启动项页 */
let bootRows = [], bootRecent = [];
async function loadBoot() {
  const j = await api('boot.items', { system: $('#ckBootSys').checked });
  bootRows = j.rows || [];
  if (!bootRows.length && !j.supported) {
    $('#tbBoot').innerHTML = '<tr><td colspan="4" class="empty">' +
      esc(j.error || '这台设备读不到自启列表（cmd package query-intent-receivers 不可用）') +
      '</td></tr>';
    $('#bootCount').textContent = '';
    return;
  }
  renderBoot();
}
function renderBoot() {
  const kw = $('#inBootFilter').value.trim().toLowerCase();
  const tb = $('#tbBoot'); tb.innerHTML = '';
  const rows = bootRows.filter(r => !kw || r.package.toLowerCase().includes(kw) ||
    r.component.toLowerCase().includes(kw));
  rows.forEach(r => {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td class="mono">' + esc(r.package) + '</td><td class="mono">' +
      esc(r.component) + '</td><td class="muted" style="font-size:11px">' +
      esc((r.action || '').replace('android.intent.action.', '')) + '</td><td>' +
      (r.enabled ? '<span class="pill ok">启用</span>' : '<span class="pill bad">停用</span>') + '</td>';
    tr.onclick = () => selRow(tb, tr); tr._data = r; tb.appendChild(tr);
  });
  $('#bootCount').textContent = '共 ' + rows.length + ' 个';
  if (!rows.length) tb.innerHTML = '<tr><td colspan="4" class="empty">没有自启项</td></tr>';
  const tb2 = $('#tbBootRecent'); tb2.innerHTML = '';
  bootRecent.forEach((c, i) => {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td class="mono">' + esc(c) + '</td><td>' +
      '<button class="sm" data-i="' + i + '">恢复</button></td>';
    tb2.appendChild(tr);
  });
  if (!bootRecent.length) tb2.innerHTML = '<tr><td colspan="2" class="empty">还没有停用过组件</td></tr>';
  $$('#tbBootRecent button[data-i]').forEach(b => b.onclick = () => bootToggle(bootRecent[+b.dataset.i], true));
}
const bootSelComp = () => { const t = $('#tbBoot tr.sel'); return t && t._data ? t._data.component : null; };
async function bootToggle(comp, enable) {
  if (!comp) { toast('先在上面的列表里选中一项', 'error'); return; }
  toast('执行中…');
  const j = await api('boot.set', { component: comp, enable: enable });
  if (!j.ok) { toast('没有权限改动这个组件：' + (j.out || ''), 'error'); return; }
  toast(enable ? '已恢复 ' + comp : '已停用 ' + comp, 'ok');
  if (!enable && !bootRecent.includes(comp)) bootRecent.push(comp);
  loadBoot();
}

/* ------------------------------------------------------------ 备份 / 后台 */
async function backupSelected() {
  const tr = $('#tbApps tr.sel');
  if (!tr) { toast('先选一个应用', 'error'); return; }
  toast('正在备份…');
  const j = await api('app.backup', { package: tr._data.package });
  if (j.ok) toast('已备份到车机 ' + j.path + '（' + fmtBytes(j.size) + '）', 'ok');
  else toast('备份失败：' + (j.out || '未知原因'), 'error');
}
async function setBackground(on) {
  const tr = $('#tbApps tr.sel');
  if (!tr) { toast('先选一个应用', 'error'); return; }
  const name = tr._data.label || tr._data.package;
  const ok = await confirmBox(on ? '限制后台运行' : '恢复后台运行',
    (on ? `限制 <b>${esc(name)}</b> 在后台运行？<br><span class="muted">收到推送但不会自己启动、不会保活；部分应用可能收不到消息。</span>`
      : `恢复 <b>${esc(name)}</b> 的后台运行？`),
    on);
  if (!ok) return;
  const j = await api('app.background', { package: tr._data.package, on: on });
  toast(j.ok ? ('后台已' + (on ? '限制' : '恢复')) : ('失败：' + (j.out || '')), j.ok ? 'ok' : 'error');
}

/* ------------------------------------------------------------ 进程页 */
let procsCache = [];
async function loadProcs() {
  const j = await api('procs', { hide: $('#ckHideProc').checked });
  procsCache = j.rows || []; renderProcs();
}
function renderProcs() {
  const kw = $('#inProcFilter').value.trim().toLowerCase();
  const tb = $('#tbProcs'); tb.innerHTML = '';
  const rows = procsCache.filter(r => !kw || (r.name || '').toLowerCase().includes(kw));
  rows.forEach(r => {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td class="num">' + r.pid + '</td><td class="num">' + esc(r.ppid) + '</td><td>' + esc(r.user) +
      '</td><td class="num">' + esc(r.rss) + '</td><td class="mono">' + esc(r.name) + '</td>';
    tr.onclick = () => selRow(tb, tr); tr._data = r; tb.appendChild(tr);
  });
  $('#procCount').textContent = '共 ' + rows.length + ' 个';
}

/* ------------------------------------------------------------ 文件页 */
let fileRows = [];
async function filesGoto(p) { $('#inPath').value = p; loadFiles(); }
async function loadFiles() {
  const path = ($('#inPath').value || '/sdcard').trim();
  const j = await api('files', { path });
  fileRows = j.rows || [];
  const tb = $('#tbFiles'); tb.innerHTML = '';
  if (j.error) {
    tb.innerHTML = '<tr><td colspan="5" class="empty">读不到这个目录：' + esc(j.error) + '</td></tr>';
    $('#fileCount').textContent = '';
    return;
  }
  if (j.path && j.path !== path) $('#inPath').value = j.path;   // 后端自动换了真实路径
  fileRows.forEach(r => {
    const tr = document.createElement('tr');
    const nm = esc(r.name) + (r.target ? ' <span class="muted">→ ' + esc(r.target) + '</span>' : '');
    tr.innerHTML = '<td>' + (r.dir ? '📁' : '') + '</td><td class="mono">' + nm + '</td><td class="num">' +
      (r.dir ? '' : esc(r.size)) + '</td><td class="muted">' + esc(r.mode) + '</td><td class="muted">' + esc((r.date || '') + ' ' + (r.time || '')) + '</td>';
    tr.onclick = () => selRow(tb, tr);
    tr.ondblclick = () => { if (r.dir) filesGoto((path.replace(/\/$/, '')) + '/' + r.name); else downloadSel(); };
    tr._data = r; tb.appendChild(tr);
  });
  const nd = fileRows.filter(r => r.dir).length;
  $('#fileCount').textContent = fileRows.length ? ('共 ' + fileRows.length + ' 项（目录 ' + nd + ' / 文件 ' + (fileRows.length - nd) + '）') : '';
  if (!fileRows.length) tb.innerHTML = '<tr><td colspan="5" class="empty">空目录' + (j.raw ? '（' + esc(j.raw.slice(0, 80)) + '）' : '') + '</td></tr>';
}
function fullPath(name) { return ($('#inPath').value.replace(/\/$/, '')) + '/' + name; }
async function downloadSel() {
  const tr = $('#tbFiles tr.sel');
  if (!tr) { toast('先选一个文件', 'error'); return; }
  if (tr._data.dir) { toast('请选择文件，不支持目录下载', 'error'); return; }
  toast('拉取中…');
  const j = await api('file.download', { remote: fullPath(tr._data.name) });
  if (j.ok && j.file) { download(j.file); toast('已下载', 'ok'); }
  else toast('失败：' + (j.out || j.error), 'error');
}

/* ------------------------------------------------------------ 日志页 */
let logTimer = null, logBuf = [];
async function logStart() {
  await api('logcat.start');
  clearInterval(logTimer); logTimer = setInterval(logTail, 700);
  $('#btnLogStart').textContent = '停止';
  toast('实时日志已启动', 'ok');
}
async function logStop() {
  await api('logcat.stop'); clearInterval(logTimer); $('#btnLogStart').textContent = '开始实时';
}
async function logTail() {
  const j = await api('logcat.tail');
  const kw = $('#inLogFilter').value.trim();
  let rx = null; try { rx = kw ? new RegExp(kw) : null; } catch (e) { rx = null; }
  (j.lines || []).forEach(l => {
    if (rx && !rx.test(l)) return;
    if (kw && !rx && !l.includes(kw)) return;
    const d = document.createElement('div');
    d.className = /\sE\s/.test(l.slice(0, 30)) ? 'l-error' : /\sW\s/.test(l.slice(0, 30)) ? 'l-warn' : '';
    d.textContent = l; logBuf.push(d);
  });
  const v = $('#logView');
  while (logBuf.length > 4000) logBuf.shift();
  v.textContent = logBuf.map(d => d.textContent).join('\n');
  if ($('#ckLogScroll').checked) v.scrollTop = v.scrollHeight;
}

/* ------------------------------------------------------------ Shell 页 */
let quickOps = {};
async function loadQuick() {
  if (Object.keys(quickOps).length) return;
  const j = await api('common_ops');
  quickOps = j.ops || {};
  const sel = $('#selQuick'); sel.innerHTML = '';
  Object.keys(quickOps).forEach(k => { const o = document.createElement('option'); o.value = k; o.textContent = k; sel.appendChild(o); });
}
async function runCmd(cmd) {
  if (!cmd) return;
  const out = $('#shellOut');
  out.textContent += '$ ' + cmd + '\n';
  const j = await api('shell', { cmd });
  out.textContent += (j.out || '') + (j.err ? '\n[stderr] ' + j.err : '') + (j.rc ? '\n[exit ' + j.rc + ']' : '') + '\n';
  out.scrollTop = out.scrollHeight;
}
async function loadProps() {
  const j = await api('props', { filter: $('#inPropFilter').value });
  const tb = $('#tbProps'); tb.innerHTML = '';
  (j.rows || []).forEach(r => {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td class="mono">' + esc(r.k) + '</td><td class="mono">' + esc(r.v) + '</td>';
    tr.onclick = () => { selRow(tb, tr); $('#inPropKey').value = r.k; $('#inPropVal').value = r.v; };
    tb.appendChild(tr);
  });
}

/* ------------------------------------------------------------ 绑定 */
function bind() {
  $$('#nav button').forEach(b => b.onclick = () => go(b.dataset.p));

  $('#btnAdbSave').onclick = async () => {
    const j = await api('adb.set', { path: $('#adbPath').value.trim() });
    toast(j.ok ? 'adb 已就绪：' + j.version : '路径无效', j.ok ? 'ok' : 'error');
    refreshState();
  };
  $('#btnDevRefresh').onclick = () => refreshState();
  $('#selDev').onchange = async () => {
    await api('device.select', { serial: $('#selDev').value });
    $('#kvInfo').innerHTML = ''; gatePrompted = false; loadInfo(); checkGate();
  };
  $('#btnUnlock').onclick = () => autoUnlock(true);

  $('#btnUseDev').onclick = async () => {
    const v = selectedIn($('#tbDev')); if (!v) { toast('先选一行', 'error'); return; }
    await api('device.select', { serial: v[0] }); gatePrompted = false;
    await refreshState(); loadInfo(); checkGate();
  };
  $('#btnDisconnect').onclick = async () => {
    const v = selectedIn($('#tbDev')); if (!v) return;
    await api('device.disconnect', { serial: v[0] }); refreshState();
  };
  $('#btnWifi').onclick = async () => {
    toast('无线：点“自动找无线端口”用 mDNS 搜索车机（端口随机也能找到）；首次若提示需要配对，在车机“无线调试→使用配对码配对设备”取 6 位码填入后点“配对并连接”', 'ok');
  };
  $('#btnUsb').onclick = async () => {
    toast('正在检查 USB 车机…');
    const j = await api('device.usb');
    const box = $('#usbDiagBox');
    if (j.ok) {
      box.style.display = 'none'; box.textContent = '';
      toast('USB 已连接：' + (j.model || j.serial || '车机'), 'ok');
      refreshState(); loadInfo(); checkGate();
    } else if (j.pending) {
      box.style.display = 'none';
      toast(j.msg || '请在手机上允许 USB 访问', 'ok');
      setTimeout(() => { refreshState(); loadInfo(); checkGate(); }, 1800);
      setTimeout(() => { refreshState(); loadInfo(); checkGate(); }, 4000);
    } else {
      if (j.diag) { box.textContent = j.diag; box.style.display = 'block'; }
      toast(j.msg || 'USB 连接失败', 'error');
    }
  };

  const runAdbCtl = async (btn, action, busyText) => {
    const box = $('#adbModeBox');
    const old = btn.textContent;
    btn.disabled = true; btn.textContent = busyText;
    box.style.display = 'block';
    box.textContent = busyText + '…\n（可能需要重启车机 adbd，连接会短暂中断）';
    try {
      const j = await api('device.adbctl', { action });
      const extra = [];
      if (j.ip) extra.push('车机 IP：' + j.ip);
      if (j.service_port !== undefined) extra.push('service.adb.tcp.port：' + (j.service_port || '（空/0）'));
      if (j.persist_port !== undefined) extra.push('persist.adb.tcp.port：' + j.persist_port);
      if (j.disable_tcp !== undefined) extra.push('vendor.adbd.disable_tcp：' + j.disable_tcp);
      if (j.value !== undefined) extra.push('sys.usb.device_mode：' + j.value);
      if (j.usb_mode !== undefined) extra.push('persist.vendor.usb.mode：' + j.usb_mode);
      if (j.usb_config !== undefined) extra.push('sys.usb.config：' + j.usb_config);
      if (j.reconnected !== undefined) extra.push('已自动重连：' + (j.reconnected ? '是' : '否'));
      const msg = j.msg || (j.ok ? '完成' : '失败');
      box.textContent = msg + (extra.length ? '\n' + extra.join('\n') : '');
      toast(msg, j.ok ? 'ok' : 'error');
      refreshState(); loadInfo(); checkGate();
    } catch (e) {
      box.textContent = '调用失败：' + (e && e.message ? e.message : e);
      toast('调用失败', 'error');
    } finally {
      btn.disabled = false; btn.textContent = old;
    }
  };
  $('#btnOpen5555').onclick = () => runAdbCtl($('#btnOpen5555'), 'open5555', '正在打开 5555 端口');
  $('#btnLockUsb').onclick = () => runAdbCtl($('#btnLockUsb'), 'lockUsb', '正在锁定有线 ADB');
  $('#btnCarUsb').onclick = () => runAdbCtl($('#btnCarUsb'), 'usbMode', '正在切回 USB 模式');

  $('#btnNets').onclick = loadNets;
  $('#btnScan').onclick = startScan;
  $('#btnScanStop').onclick = async () => { if (scanJob) await api('job.cancel', { id: scanJob.id }); clearInterval(scanTimer); scanJob = null; };
  $('#tbCand').addEventListener('dblclick', () => { });
  $('#btnConnectManual').onclick = async () => {
    const t = $('#inManual').value.trim(); if (!t) return;
    const [ip, p] = t.split(':');
    await connectTo(ip, parseInt(p) || 5555);
  };
  $('#btnFindPort').onclick = async () => {
    let raw = $('#inManual').value.trim();
    let ip = raw.split(':')[0].trim();
    if (!/^\d{1,3}(\.\d{1,3}){3}$/.test(ip)) {
      const t = $('#tbCand tr.sel') || $('#tbCand tr');
      if (t && t.children.length) ip = t.children[0].textContent.trim();
    }
    // 1) 先走 mDNS 自动发现（车机若广播 _adb._tcp / _adb-tls-connect._tcp，可不用知道 IP/端口）
    $('#scanProg').textContent = '正在用 mDNS 查找无线 ADB…';
    let mfound = [];
    try {
      const mj = await api('discover.mdns');
      const mid = mj.job && mj.job.id;
      if (mid) {
        const deadline = Date.now() + 9000;
        while (Date.now() < deadline) {
          await new Promise(r => setTimeout(r, 400));
          let r; try { r = await api('job', { id: mid }); } catch (e) { break; }
          const jb = r.job;
          if (!jb) break;
          if (jb.state !== 'running') { mfound = jb.found || []; break; }
        }
      }
    } catch (e) {}
    if (mfound.length) {
      const ipOk = /^\d{1,3}(\.\d{1,3}){3}$/.test(ip);
      const f = (ipOk && mfound.find(x => x.ip === ip)) || mfound[0];
      if (f && f.ip && f.port) {
        $('#inManual').value = f.ip + ':' + f.port;
        $('#scanProg').textContent = 'mDNS 找到 ' + f.ip + ':' + f.port + '，正在连接…';
        toast('mDNS 找到无线 ADB：' + f.ip + ':' + f.port + '，正在连接…', 'ok');
        const cr = await connectTo(f.ip, f.port);
        if (cr && cr.need_pair) return;
        return;
      }
    }
    // 2) mDNS 没结果时：有 IP 扫该 IP 全端口；没 IP 就自动从邻居/局域网活跃主机找候选 IP 再扫
    const ipOk = /^\d{1,3}(\.\d{1,3}){3}$/.test(ip);
    $('#scanProg').textContent = ipOk
      ? ('mDNS 没找到，正在扫描 ' + ip + ' 全部端口找 ADB…')
      : 'mDNS 没找到，正在自动查找局域网车机 IP 并扫描端口…';
    const j = await api('discover.adbport', ipOk ? { ip } : {});
    if (!j.job) { toast(j.error || '启动扫描失败', 'error'); return; }
    const jobId = j.job.id;
    const timer = setInterval(async () => {
      let r;
      try { r = await api('job', { id: jobId }); } catch (e) { return; }
      const jb = r.job;
      if (!jb) { clearInterval(timer); return; }
      const logs = jb.log || [];
      const lastLog = logs.length ? logs[logs.length - 1].m : '';
      $('#scanProg').textContent = lastLog || ('找端口 ' + (jb.pct || 0) + '%');
      if (jb.state !== 'running') {
        clearInterval(timer);
        const f = (jb.found || [])[0];
        if (f && f.port) {
          const useIp = f.ip || ip;
          $('#inManual').value = useIp + ':' + f.port;
          $('#scanProg').textContent = '找到 ADB 端口 ' + useIp + ':' + f.port + '，正在连接…';
          toast('找到无线 ADB 端口：' + f.port + '，正在连接…', 'ok');
          await connectTo(useIp, f.port);
        } else {
          $('#scanProg').textContent = '';
          toast(jb.error || '没有找到 ADB 端口：确认车机已开无线 ADB 且和手机在同一局域网', 'error');
        }
      }
    }, 500);
  };
  $('#btnPair').onclick = startPair;
  $('#btnArp').onclick = async () => {
    const j = await api('discover.arp');
    const tb = $('#tbCand'); tb.innerHTML = '';
    (j.found || []).forEach(f => {
      const tr = document.createElement('tr');
      tr.innerHTML = '<td class="mono">' + esc(f.ip) + '</td><td>' + f.port + '</td><td></td><td>ARP 命中</td>';
      tr.ondblclick = () => connectTo(f.ip, f.port); tb.appendChild(tr);
    });
    toast('ARP 扫描完成：' + (j.found || []).length + ' 个', 'ok');
  };
  $('#btnInfo').onclick = loadInfo;
  $('#btnInfoExport').onclick = () => {
    const i = $('#kvInfo')._data; if (!i) return;
    let s = Object.keys(i).filter(k => k !== 'props' && k !== 'storage' && k !== 'memory')
      .map(k => k + '\t' + i[k]).join('\n');
    const a = document.createElement('a');
    a.href = URL.createObjectURL(new Blob([s], { type: 'text/plain' }));
    a.download = 'device_info.txt'; a.click();
  };

  // 安装
  const drop = $('#drop');
  drop.onclick = () => $('#btnPcBrowse').click();
  ['dragenter', 'dragover'].forEach(e => drop.addEventListener(e, ev => { ev.preventDefault(); drop.classList.add('hot'); }));
  ['dragleave', 'drop'].forEach(e => drop.addEventListener(e, ev => { ev.preventDefault(); drop.classList.remove('hot'); }));
  drop.addEventListener('drop', ev => { if (ev.dataTransfer.files.length) addApkFiles(Array.from(ev.dataTransfer.files)); });
  $('#inPcPath').oninput = setPcHint;
  $('#btnPcBrowse').onclick = () => $('#fileApk').click();
  $('#btnPcClear').onclick = () => { $('#inPcPath').value = ''; $('#inPkg').value = ''; setPcHint(); };
  $('#btnAddLocal').onclick = addPcToQueue;
  $('#btnLocalClose').onclick = () => $('#localMask').classList.remove('on');
  $('#btnLocalGo').onclick = () => loadLocal($('#inLocalPath').value.trim());
  $('#inLocalPath').onkeydown = e => { if (e.key === 'Enter') loadLocal($('#inLocalPath').value.trim()); };
  $('#btnLocalUp').onclick = () => {
    const p = (localPath || '').replace(/[\\/]+$/, '');
    const i = Math.max(p.lastIndexOf('\\'), p.lastIndexOf('/'));
    loadLocal(i > 0 ? p.substring(0, i) : p);
  };
  $('#fileApk').onchange = e => { addApkFiles(Array.from(e.target.files)); e.target.value = ''; };
  $('#btnDevApkRefresh').onclick = loadDevApks;
  $('#inDevApkDir').onkeydown = e => { if (e.key === 'Enter') loadDevApks(); };
  $('#btnAddDev').onclick = addDevToQueue;
  $('#btnInstall').onclick = startQueue;
  $('#btnClearQueue').onclick = () => {
    if (queueRunning) { toast('正在安装，不能清空', 'error'); return; }
    queue.length = 0; renderQueue();
  };

  // 应用
  $('#btnAppsRefresh').onclick = loadApps;
  $('#inAppFilter').oninput = renderApps;
  ['#ckSys', '#ckLabel', '#ckVer'].forEach(s => { $(s).onchange = loadApps; });
  $('#btnStart').onclick = () => appAction('start');
  $('#btnStop').onclick = () => appAction('stop');
  $('#btnClear').onclick = () => appAction('clear');
  $('#btnDisable').onclick = () => appAction('disable');
  $('#btnEnable').onclick = () => appAction('enable');
  $('#btnUninstall').onclick = () => appAction('uninstall');
  $('#btnExport').onclick = exportApk;
  $('#btnBackup').onclick = backupSelected;
  $('#btnBgLimit').onclick = () => setBackground(true);
  $('#btnBgAllow').onclick = () => setBackground(false);
  $('#btnCopyPkg').onclick = () => {
    const tr = $('#tbApps tr.sel'); if (!tr) return;
    try { if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(tr._data.package); } catch (e) { }
    toast('已复制 ' + tr._data.package, 'ok');
  };

  // 性能
  $('#btnPerfRefresh').onclick = loadPerf;
  $('#ckPerfAuto').onchange = () => {
    clearInterval(perfTimer);
    perfTimer = $('#ckPerfAuto').checked ? setInterval(perfAutoTick, 5000) : null;
  };

  // 启动项
  $('#btnBootRefresh').onclick = loadBoot;
  $('#ckBootSys').onchange = loadBoot;
  $('#inBootFilter').oninput = renderBoot;
  $('#btnBootDisable').onclick = () => bootToggle(bootSelComp(), false);
  $('#btnBootEnable').onclick = () => bootToggle(bootSelComp(), true);

  // 进程
  $('#btnProcsRefresh').onclick = loadProcs;
  $('#inProcFilter').oninput = renderProcs;
  $('#ckHideProc').onchange = loadProcs;
  $('#btnKill').onclick = async () => {
    const tr = $('#tbProcs tr.sel'); if (!tr) { toast('先选一个进程', 'error'); return; }
    if (!confirm('结束进程 ' + tr._data.name + ' (PID ' + tr._data.pid + ')？')) return;
    await api('proc.kill', { pid: tr._data.pid }); toast('已发送 kill', 'ok'); loadProcs();
  };

  // 文件
  $('#btnUp').onclick = () => {
    const p = $('#inPath').value.replace(/\/$/, '');
    $('#inPath').value = p.substring(0, p.lastIndexOf('/')) || '/'; loadFiles();
  };
  $('#btnFilesRefresh').onclick = loadFiles;
  $('#btnGo').onclick = loadFiles;
  $('#inPath').onkeydown = e => { if (e.key === 'Enter') loadFiles(); };
  $('#btnDownload').onclick = downloadSel;
  $('#btnDel').onclick = async () => {
    const tr = $('#tbFiles tr.sel'); if (!tr) return;
    if (!confirm('删除 ' + fullPath(tr._data.name) + ' ？')) return;
    await api('file.op', { op: 'rm', path: fullPath(tr._data.name) }); loadFiles();
  };
  $('#btnMkdir').onclick = async () => {
    const n = prompt('目录名：'); if (!n) return;
    await api('file.op', { op: 'mkdir', path: fullPath(n) }); loadFiles();
  };
  $('#btnRename').onclick = async () => {
    const tr = $('#tbFiles tr.sel'); if (!tr) return;
    const n = prompt('新名称：', tr._data.name); if (!n || n === tr._data.name) return;
    await api('file.op', { op: 'rename', path: fullPath(tr._data.name), arg: fullPath(n) }); loadFiles();
  };
  $('#btnUpload').onclick = () => $('#fileAny').click();
  $('#btnInstallDev').onclick = () => {
    const tr = $('#tbFiles tr.sel');
    if (!tr || !tr._data) { toast('先在下面的列表里选中一个 APK', 'error'); return; }
    if (tr._data.dir) { toast('选中的是目录，请选 APK 文件', 'error'); return; }
    const p = fullPath(tr._data.name);
    if (!/\.apk$/i.test(p)) { toast('选中的不是 APK：' + tr._data.name, 'error'); return; }
    toast('开始安装车机上的 ' + tr._data.name);
    runInstallJob([p]);
  };
  $('#fileAny').onchange = async e => {
    for (const f of Array.from(e.target.files)) {
      try {
        toast('上传中 ' + f.name + ' 0%');
        const up = await uploadFile(f, pct => toast('上传中 ' + f.name + ' ' + pct + '%'));
        const j = await api('file.upload', { temp: up.temp, name: f.name, dest: $('#inPath').value });
        toast(j.ok ? '已上传 ' + f.name : '失败：' + (j.out || j.error), j.ok ? 'ok' : 'error');
      } catch (err) {
        toast('上传 ' + f.name + ' 失败：' + (err && err.message || err), 'error');
      }
    }
    e.target.value = ''; loadFiles();
  };

  // 日志
  $('#btnLogStart').onclick = async () => {
    if ($('#btnLogStart').textContent === '停止') logStop(); else logStart();
  };
  $('#btnLogSnap').onclick = async () => {
    const j = await api('logcat.snapshot', { count: 800 });
    logBuf = (j.lines || []).map(l => { const d = document.createElement('div'); d.textContent = l; return d; });
    $('#logView').textContent = (j.lines || []).join('\n');
    toast('快照已抓取', 'ok');
  };
  $('#btnLogClear').onclick = async () => { await api('logcat.clear'); toast('设备缓冲已清空', 'ok'); };
  $('#btnLogClearWin').onclick = () => { logBuf = []; $('#logView').textContent = ''; };
  $('#btnLogSave').onclick = () => {
    const a = document.createElement('a');
    a.href = URL.createObjectURL(new Blob([$('#logView').textContent], { type: 'text/plain' }));
    a.download = 'logcat.txt'; a.click();
  };

  // Shell
  $('#btnRun').onclick = () => { runCmd($('#inCmd').value.trim()); };
  $('#inCmd').onkeydown = e => { if (e.key === 'Enter') runCmd($('#inCmd').value.trim()); };
  $('#btnCmdClear').onclick = () => { $('#shellOut').textContent = ''; };
  $('#btnQuick').onclick = () => runCmd(quickOps[$('#selQuick').value] || '');
  $('#btnShot').onclick = async () => {
    toast('截屏中…');
    const j = await api('screenshot');
    if (j.ok && j.file) { download(j.file); toast('已截屏', 'ok'); } else toast('截屏失败', 'error');
  };
  $('#btnReadPwd').onclick = async () => {
    toast('正在用 JDWP 读取设备上的 shell 密码…');
    const j = await api('gate.recover');
    if (!j.ok) {
      toast('读不到：' + ((j.steps || []).slice(-1)[0] || '设备上没有可调试进程'), 'error');
      return;
    }
    try { navigator.clipboard.writeText(j.password); } catch (e) { }
    askPassword('已从设备读到密码（已复制到剪贴板），确认后即可解锁。');
    $('#pwdInput').value = j.password;
    toast('密码已取回：' + j.password, 'ok');
  };
  $('#btnSetPwd').onclick = () => askPassword('手动指定这台设备的 shell 密码（留空并确定 = 清除已保存的密码）。');
  $('#btnPwdCand').onclick = () => openCand();
  $('#btnProps').onclick = loadProps;
  $('#inPropFilter').onkeydown = e => { if (e.key === 'Enter') loadProps(); };
  $('#btnPropSet').onclick = async () => {
    const j = await api('prop.set', { key: $('#inPropKey').value.trim(), value: $('#inPropVal').value });
    toast(j.ok ? '已写入' : '失败：' + j.out, j.ok ? 'ok' : 'error');
    if (j.ok) loadProps();
  };

  // 底部日志
  $('#btnLogToggle').onclick = () => {
    const b = $('#logbox'); b.classList.toggle('collapsed');
    $('#btnLogToggle').textContent = b.classList.contains('collapsed') ? '展开' : '折叠';
  };
  $('#btnLogClearAll').onclick = async () => {
    $('#logbox').innerHTML = '';
    try { await api('logs.clear'); } catch (e) { }
  };
  $('#btnLogTall').onclick = () => {
    const b = $('#logbox'), tall = b.classList.toggle('tall');
    $('#btnLogTall').textContent = tall ? '还原' : '加高';
    if (logAutoscroll) b.scrollTop = b.scrollHeight;
  };
  $('#ckLogScroll').onchange = e => {
    logAutoscroll = e.target.checked;
    if (logAutoscroll) $('#logbox').scrollTop = $('#logbox').scrollHeight;
  };
  $('#ckLogDetail').onchange = () => { renderLogAgain(); };
}

/* -------------------------------------------------------- 密码闸门 */
let gatePrompted = false;      // 已经弹过窗就不再自动打扰
let gateBusy = false;

const SRC_NAME = { cache: '本机缓存', candidate: '候选密码表', jdwp: 'JDWP 取回', manual: '手工输入' };

const FORM_NAME = {
  cmd: '命令形式', cmd_t: '命令形式(pty)', quoted: '命令形式(引号)', stdin: 'stdin 管道',
};

async function checkGate() {
  const j = await api('gate.probe');
  const el = $('#gateState');
  const how = j.form ? (' · ' + (FORM_NAME[j.form] || j.form)) : '';
  el.textContent = j.ready
    ? ('闸门：' + (j.locked ? '已锁' : '已开') + how)
    : '闸门：未选设备';
  el.className = 'pill ' + (j.ready ? (j.locked ? 'warn' : 'ok') : '');
  el.title = j.form ? ('这台设备吃的下发形式：' + (j.form_label || FORM_NAME[j.form] || j.form)) : '';
  // 锁着且没弹过窗 -> 自动走一遍解锁链
  if (j.ready && j.locked && !gatePrompted && !gateBusy) autoUnlock(false);
}

/* 解锁链：无密码直连 -> 缓存 -> 候选密码表 -> JDWP -> 弹窗手输 */
async function autoUnlock(manual) {
  if (gateBusy) return;
  gateBusy = true;
  try {
    if (manual) toast('正在解锁 shell 闸门…');
    const j = await api('gate.unlock');
    if (!j.locked) { toast('shell 正常，无需密码', 'ok'); gatePrompted = false; return; }
    if (j.ok) {
      const how = j.form_label || FORM_NAME[j.form] || j.form;
      toast('闸门已解锁（' + (SRC_NAME[j.source] || '未知来源')
        + (how ? ' · ' + how : '') + '）', 'ok');
      gatePrompted = false;
      return;
    }
    if (!manual && gatePrompted) return;
    gatePrompted = true;
    askPassword('自动方式（缓存 / 候选密码表 / JDWP）都没能通过校验。');
  } finally {
    gateBusy = false;
    checkGate();
  }
}

function askPassword(why) {
  $('#pwdWhy').textContent = why
    || '这台设备的 adb shell 被密码闸门拦住。工具会自动按「命令形式 → 伪终端 → 引号 → stdin」'
     + '四种下发方式挨个试，解开后会记住这台设备认哪一种。';
  $('#pwdInput').value = '';
  $('#pwdErr').textContent = '';
  $('#pwdShow').checked = false;
  $('#pwdInput').type = 'password';
  $('#pwdMask').classList.add('on');
  setTimeout(() => $('#pwdInput').focus(), 40);
}

function closePwd() { $('#pwdMask').classList.remove('on'); }

async function submitPwd() {
  const p = $('#pwdInput').value;
  if (!p) { $('#pwdErr').textContent = '密码不能为空（要清除已保存的密码请留空并直接确定）'; }
  const j = await api('gate.set_password', { password: p });
  if (j.ok) {
    if (p && $('#pwdRemember').checked) await api('gate.add_candidate', { password: p });
    closePwd();
    gatePrompted = false;
    toast(p ? '密码正确，闸门已开' : '已清除已保存的密码', 'ok');
    return;
  }
  $('#pwdErr').textContent = '密码未通过校验，请重试';
}

/* 候选密码表 */
async function openCand() {
  const j = await api('gate.candidates');
  const builtin = new Set(j.builtin || []);
  const rows = (j.all || []).map(p =>
    `<tr><td class="mono">${esc(p)}</td><td>${builtin.has(p) ? '内置' : '自定义'}</td>` +
    `<td><button class="sm" data-del="${esc(p)}">删除</button></td></tr>`).join('');
  $('#tbCand').innerHTML = rows || '<tr><td colspan="3" class="empty">还没有候选密码</td></tr>';
  $$('#tbCand button[data-del]').forEach(b => b.onclick = async () => {
    await api('gate.del_candidate', { password: b.dataset.del }); openCand();
  });
  $('#candMask').classList.add('on');
}

/* -------------------------------------------------------- 通用确认框 */
let cfResolve = null;
function confirmBox(title, htmlBody, danger) {
  return new Promise(resolve => {
    $('#cfTitle').textContent = title;
    $('#cfBody').innerHTML = htmlBody;
    $('#cfYes').className = 'sm ' + (danger === false ? 'primary' : 'danger');
    cfResolve = resolve;
    $('#cfMask').classList.add('on');
    setTimeout(() => $('#cfYes').focus(), 40);
  });
}
function cfClose(v) {
  $('#cfMask').classList.remove('on');
  const r = cfResolve; cfResolve = null;
  if (r) r(v);
}

function bindModals() {
  $('#cfYes').onclick = () => cfClose(true);
  $('#cfNo').onclick = () => cfClose(false);
  $('#pwdOk').onclick = () => submitPwd();
  $('#pwdCancel').onclick = () => closePwd();
  $('#pwdInput').onkeydown = e => { if (e.key === 'Enter') submitPwd(); };
  $('#pwdShow').onchange = e => { $('#pwdInput').type = e.target.checked ? 'text' : 'password'; };
  $('#pwdJdwp').onclick = async () => {
    $('#pwdErr').textContent = '正在用 JDWP 反射取回…';
    const j = await api('gate.unlock', { use_cache: false, use_candidates: false, use_jdwp: true });
    if (j.ok) { closePwd(); gatePrompted = false; toast('JDWP 取回成功，闸门已开', 'ok'); checkGate(); }
    else $('#pwdErr').textContent = 'JDWP 也没取到：' + ((j.steps || []).slice(-1)[0] || '未知原因');
  };
  $('#btnCandAdd').onclick = async () => {
    const v = $('#inCand').value.trim();
    if (!v) return;
    await api('gate.add_candidate', { password: v });
    $('#inCand').value = '';
    openCand();
  };
  $('#inCand').onkeydown = e => { if (e.key === 'Enter') $('#btnCandAdd').click(); };
  $('#btnCandClose').onclick = () => $('#candMask').classList.remove('on');
  $$('.mask').forEach(m => m.onclick = e => { if (e.target === m) m.classList.remove('on'); });
  document.addEventListener('keydown', e => {
    if (e.key === 'Escape') {
      if ($('#cfMask').classList.contains('on')) { cfClose(false); return; }
      $$('.mask.on').forEach(m => m.classList.remove('on'));
    } else if (e.key === 'Enter' && $('#cfMask').classList.contains('on')) {
      cfClose(true);
    }
  });
}

/* ------------------------------------------------------------ 关闭提示
   关掉窗口/标签页时给本地服务打个点，程序据此自动退出，
   不留看不见的后台进程（桌面窗口模式下必须，浏览器模式下同样有用）。 */
let byeSent = false;
function sayBye() {
  if (byeSent) return;
  byeSent = true;
  try { navigator.sendBeacon('/api/quit'); } catch (e) { /* 忽略 */ }
}
addEventListener('pagehide', sayBye);
addEventListener('beforeunload', sayBye);

/* ------------------------------------------------------------ 启动 */
(async function boot() {
  bind();
  bindModals();
  setPcHint();
  renderQueue();
  await refreshState();
  loadNets();
  checkGate();
  loadInfo();
  setInterval(pollLogs, 800);
  setInterval(refreshState, 8000);
  setInterval(checkGate, 15000);
})();
