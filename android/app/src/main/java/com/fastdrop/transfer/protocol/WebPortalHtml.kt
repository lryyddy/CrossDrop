package com.fastdrop.transfer.protocol

/**
 * Self-contained responsive Web UI served directly by the Android app so
 * Windows PCs, macOS, Linux, iPhones, or other Android phones without the app
 * can upload/download files and send text/links at full LAN speed using any browser.
 */
object WebPortalHtml {
    fun buildHtml(deviceName: String): String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<meta name="color-scheme" content="light dark" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>CrossDrop · 极速互传 - ${escapeHtml(deviceName)}</title>
<style>
  :root {
    color-scheme:light dark;
    --bg:#f5f7f9; --card:#fff; --primary:#235dc7; --primary-hover:#174aa6;
    --text:#18212e; --muted:#536174; --border:#dfe4ea; --ok:#137656;
    --on:#fff; --tint:#e8f0ff; --control:#758499;
  }
  @media (prefers-color-scheme:dark) {
    :root {
      --bg:#11151b; --card:#171b22; --primary:#94baff; --primary-hover:#aecaff;
      --text:#edf2fa; --muted:#abb7c8; --border:#323a46; --ok:#63d6af;
      --on:#102443; --tint:#213655; --control:#8593a8;
    }
  }
  :focus-visible { outline:3px solid var(--primary); outline-offset:3px; }
  input,textarea,button {font:inherit;color:inherit;background:var(--card);accent-color:var(--primary);}
  summary {cursor:pointer;color:var(--primary);padding:10px 0}
  .btn {min-height:44px}
  * { box-sizing: border-box; }
  body {
    margin: 0;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif;
    background: var(--bg);
    color: var(--text);
    line-height: 1.5;
  }
  .wrap { max-width: 780px; margin: 0 auto; padding: 24px 16px 48px; }
  .header { padding:4px 0 20px; overflow-wrap:anywhere; }
  .header h1 { margin: 0 0 4px; font-size: 22px; }
  .header p { margin: 0; color:var(--muted); font-size: 14px; }
  .card {
    background: var(--card);
    border-radius: 8px;
    padding: 20px;
    margin-bottom: 16px;
    border: 1px solid var(--border);
  }
  .card h2 { margin: 0 0 12px; font-size: 17px; display: flex; align-items: center; justify-content: space-between; }
  .dropzone {
    border: 2px dashed var(--control);
    border-radius: 8px;
    background: var(--tint);
    padding: 28px 16px;
    text-align: center;
    cursor: pointer;
    transition: border-color 0.15s ease;
  }
  .dropzone.dragover { background: var(--tint); border-color: var(--primary); }
  textarea {
    width: 100%;
    min-height: 76px;
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 10px 12px;
    font-size: 14px;
    font-family: inherit;
    resize: vertical;
  }
  .btn {
    display: inline-block;
    background: var(--primary);
    color: var(--on);
    border: none;
    border-radius: 8px;
    padding: 10px 18px;
    font-size: 14px;
    font-weight: 600;
    cursor: pointer;
    text-decoration: none;
  }
  .btn:hover { background: var(--primary-hover); }
  .btn-outline {
    background: var(--card);
    color: var(--primary);
    border: 1px solid var(--control);
  }
  .btn-outline:hover { background: var(--tint); }
  .file-list { list-style: none; padding: 0; margin: 0; }
  .file-item {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    padding: 12px 0;
    border-bottom: 1px solid var(--border);
  }
  .file-item:last-child { border-bottom: none; }
  .file-meta { min-width: 0; flex: 1; }
  .file-name { font-weight: 600; word-break: break-all; font-size: 14px; }
  .file-size { color: var(--muted); font-size: 12px; }
  .progress-wrap { margin-top: 14px; }
  .progress-item { margin-bottom: 10px; padding: 10px 12px; border-radius: 8px; background: var(--bg); border: 1px solid var(--border); }
  .bar-bg { height: 8px; border-radius: 99px; background: var(--border); overflow: hidden; margin-top: 6px; }
  .bar-fill { height: 100%; background: var(--primary); width: 0%; transition: width 0.1s linear; }
  .bar-fill.done { background: var(--ok); }
  .empty { color: var(--muted); text-align: center; padding: 20px 0; font-size: 14px; }
  @media (prefers-reduced-motion:reduce){.dropzone,.bar-fill{transition:none}}
  @media (max-width:480px){.wrap{padding:16px 12px}.card{padding:14px}.card h2{flex-wrap:wrap;gap:8px}textarea,input{font-size:16px}}
</style>
</head>
<body>
<div class="wrap">
  <div class="header">
    <h1>极速互传 · 网页直连</h1>
    <p>CrossDrop　·　<strong>${escapeHtml(deviceName)}</strong></p>
  </div>

  <div class="card" id="gate">
    <h2>配对手机</h2>
    <p id="hint">请核对浏览器证书指纹，点击申请后在手机上允许本机访问。</p>
    <button class="btn" id="request" type="button" onclick="ask()">请求手机授权</button>
    <details id="alternative" style="margin-top:16px"><summary>使用一次性配对码</summary>
    <input aria-label="一次性配对码" id="code" inputmode="numeric" maxlength="8" autocomplete="off" placeholder="一次性配对码" style="padding:12px;width:160px;border:1px solid var(--control);border-radius:10px">
    <button type="button" class="btn" onclick="pair()">连接</button>
    </details>
    <p id="pairResult" role="status"></p>
  </div>
  <div id="authorized" hidden>
  <div class="card">
    <h2>发送文件到手机</h2>
    <div class="dropzone" id="dropzone">
      <div style="font-size: 15px; font-weight: 600; margin-bottom: 8px;">拖拽文件到这里，或点击选择文件（支持多选）</div>
      <div style="font-size: 13px; color: var(--muted); margin-bottom: 14px;">原画质极速传输，按手机设置保存，若提示请选择接收目录</div>
      <button class="btn" type="button" id="pickBtn">选择文件发送</button>
      <input type="file" id="fileInput" multiple style="display:none" />
    </div>
    <div class="progress-wrap" id="uploadQueue"></div>
  </div>

  <div class="card">
    <h2>发送文本 / 链接到手机</h2>
    <textarea aria-label="发送到手机的文本或链接" id="textInput" placeholder="粘贴网址、文字或链接，发送到手机可直接一键复制或打开链接..."></textarea>
    <div style="margin-top: 10px; display: flex; justify-content: space-between; align-items: center;">
      <span id="textStatus" role="status" style="font-size: 13px; color: var(--muted);"></span>
      <button class="btn" type="button" onclick="sendText()">发送文本</button>
    </div>
  </div>

  <div class="card">
    <h2>
      <span>从手机下载文件</span>
      <button class="btn btn-outline" type="button" onclick="loadFiles()" style="padding:6px 12px;font-size:13px;">刷新列表</button>
    </h2>
    <ul class="file-list" id="fileList">
      <li class="empty">正在加载手机共享列表...</li>
    </ul>
  </div>
  </div>
</div>

<script>
const gate = document.getElementById('gate');
const area = document.getElementById('authorized');
if(location.protocol === 'http:') {
  document.getElementById('hint').textContent = '便捷模式未加密，仅限可信网络。点击申请后请在手机上核对电脑 IP。';
  document.getElementById('alternative').hidden = true;
}
async function ask() {
  const button = document.getElementById('request');
  const status = document.getElementById('pairResult');
  button.disabled = true;
  status.textContent = '请在手机上允许本机访问，60 秒内有效';
  try {
    const res = await fetch('/api/web/request',{method:'POST',headers:{'X-FastDrop':'1'},body:''});
    if(!res.ok) throw Error(await res.text());
    status.textContent = '';
    await loadFiles();
  } catch(e) { status.textContent = e.message; }
  finally { button.disabled = false; }
}
async function pair() {
  try {
    const code = document.getElementById('code');
    const res = await fetch('/api/web/pair',{ method:'POST',body:code.value.trim() });
    code.value = '';
    if (!res.ok) throw Error(await res.text());
    await loadFiles();
  } catch(e) {
    document.getElementById('pairResult').textContent = e.message;
  }
}
function fmtBytes(b) {
  if (b < 1024) return b + ' B';
  if (b < 1048576) return (b / 1024).toFixed(1) + ' KB';
  if (b < 1073741824) return (b / 1048576).toFixed(2) + ' MB';
  return (b / 1073741824).toFixed(2) + ' GB';
}

async function sendText() {
  const input = document.getElementById('textInput');
  const status = document.getElementById('textStatus');
  const text = input.value.trim();
  if (!text) return;
  status.textContent = '发送中...';
  try {
    const res = await fetch('/api/web/text', {
      method: 'POST',
      headers: { 'X-FastDrop': '1', 'Content-Type': 'text/plain; charset=utf-8' },
      body: text
    });
    if (res.ok) {
      input.value = '';
      status.textContent = '✅ 已发送到手机「接收」页';
    } else {
      status.textContent = '❌ 发送失败 (' + res.status + ')';
    }
  } catch (e) {
    status.textContent = '❌ 网络异常';
  }
}

async function loadFiles() {
  const listEl = document.getElementById('fileList');
  try {
    const res = await fetch('/api/web/files', { cache: 'no-store' });
    if (!res.ok) {
      gate.hidden = false; area.hidden = true;
      listEl.textContent = '';
      return;
    }
    gate.hidden = true; area.hidden = false;
    const files = await res.json();
    if (!files.length) {
      listEl.innerHTML = '<li class="empty">本次没有可下载的文件。若需更换共享内容，请在手机上更新共享后刷新。</li>';
      return;
    }
    listEl.innerHTML = files.map(f =>
      '<li class="file-item">' +
        '<div class="file-meta">' +
          '<div class="file-name">' + escapeHtml((f.folder ? f.folder+'/' : '')+f.name) + '</div>' +
          '<div class="file-size">' + fmtBytes(f.size) + '</div>' +
        '</div>' +
        '<a class="btn" href="/api/web/download?id=' + encodeURIComponent(f.id) + '" download="' + escapeHtml(f.name) + '">下载</a>' +
      '</li>'
    ).join('');
  } catch (e) {
    listEl.innerHTML = '<li class="empty">连接手机失败，请确认手机已开启网页互传并处于同一局域网。</li>';
  }
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}

let queues = Promise.resolve();
function uploadFiles(input) {
  const files = Array.from(input);
  if (!files.length) return;
  const queue = document.getElementById('uploadQueue');
  const panel = document.createElement('div');
  const notice = document.createElement('div');
  const cancel = document.createElement('button');
  const retry = document.createElement('button');
  for (const b of [cancel,retry]) {
    b.type = 'button';
    b.className = 'btn btn-outline';
    b.style.padding = '5px 10px';
  }
  notice.textContent = '等待上传 · ' + files.length + ' 项';
  cancel.textContent = '取消整批';
  retry.textContent = '重试失败项';
  retry.hidden = true;
  panel.append(notice,cancel,retry);
  queue.prepend(panel);
  const list = files.map((file,i) => ({id:String(i), name:file.name, size:file.size,
    mimeType:/^[a-z0-9.+_-]+\/[a-z0-9.+_-]+$/i.test(file.type) ? file.type : 'application/octet-stream'}));
  let stopped = false, batch = '', items = [], rejected = [];
  const release = id => {
    if (batch) fetch('/api/web/cancel?batch=' + encodeURIComponent(batch) +
      (id == null ? '' : '&id=' + id), {method:'POST',headers:{'X-FastDrop':'1'}}).catch(()=>{});
  };
  cancel.onclick = () => {
    stopped = true;
    cancel.hidden = true;
    notice.textContent = '已取消未完成项';
    release(null);
    items.forEach(item => item.stop(false));
  };
  retry.onclick = () => {
    retry.hidden = true;
    uploadFiles(rejected);
    rejected = [];
  };
  async function run() {
    if (stopped) return;
    notice.textContent = '请在手机上确认保存位置（如有提示）';
    try {
      const res = await fetch('/api/web/prepare', {method:'POST',headers:{'X-FastDrop':'1','Content-Type':'application/json'},body:JSON.stringify(list)});
      if (!res.ok) throw Error(await res.text());
      const plan = await res.json();
      batch = plan.sessionId;
      if (stopped) { release(null); return; }
      let bytes = 0, total = 0, done = 0, cancelled = 0;
      function summary() {
        if (!stopped) notice.textContent = '已完成 ' + done + '/' + items.length +
          ' · ' + fmtBytes(bytes) + ' / ' + fmtBytes(total) +
          ' · 跳过 ' + (files.length-items.length) + ' · 失败 ' + rejected.length + ' · 取消 ' + cancelled;
      }
      files.forEach((file,i) => {
        if (!Object.prototype.hasOwnProperty.call(plan.offsets,String(i))) return;
        total += file.size;
        const row = document.createElement('div');
        row.className = 'progress-item';
        row.innerHTML = '<strong style="overflow-wrap:anywhere"></strong> <span class="status"></span> ' +
          '<button type="button">取消</button><div class="bar-bg"><div class="bar-fill"></div></div>';
        row.querySelector('strong').textContent = file.name;
        const status = row.querySelector('.status'), bar = row.querySelector('.bar-fill'), btn = row.querySelector('button');
        panel.append(row);
        let xhr, finished = false, sent = 0, resolve;
        status.textContent = '等待上传';
        function progress(n) {
          bytes += n-sent;
          sent = n;
          bar.style.width = (file.size ? 100*n/file.size : 100) + '%';
          summary();
        }
        function finish(state) {
          if (finished) return;
          finished = true;
          btn.hidden = true;
          if (state === '已发送') { done++; progress(file.size); bar.classList.add('done'); }
          else { if (state === '已取消') cancelled++; else rejected.push(file); progress(0); }
          status.textContent = state;
          if (resolve) resolve();
        }
        const item = {
          file,
          stop(single) {
            if (finished) return;
            finish('已取消');
            if (xhr) xhr.abort();
            if (single) release(i);
          },
          async send() {
            if (finished || stopped) return;
            return new Promise(ok => {
              resolve = ok;
              try {
                xhr = new XMLHttpRequest();
                xhr.open('POST','/api/web/upload?name=' + encodeURIComponent(file.name) +
                  '&mime=' + encodeURIComponent(list[i].mimeType) + '&batch=' + encodeURIComponent(batch) + '&id=' + i,true);
                xhr.setRequestHeader('X-FastDrop','1');
                const start = Date.now();
                xhr.upload.onprogress = e => {
                  if (finished || !e.lengthComputable || e.total <= 0) return;
                  progress(e.loaded);
                  status.textContent = Math.round(100*e.loaded/e.total) + '% · ' +
                    fmtBytes(e.loaded*1000/Math.max(100,Date.now()-start)) + '/s';
                };
                xhr.onload = () => finish(xhr.status === 200 ? '已发送' : '失败 (' + xhr.status + ')');
                xhr.onabort = () => finish('已取消');
                xhr.onerror = () => finish('网络中断');
                status.textContent = '上传中';
                xhr.send(file);
              } catch (_) { finish('无法发送'); }
            });
          }
        };
        btn.onclick = () => item.stop(true);
        items.push(item);
      });
      summary();
      let cursor = 0;
      async function worker() {
        while (!stopped && cursor < items.length) await items[cursor++].send();
      }
      const small = items.every(item => item.file.size <= 8*1024*1024);
      await Promise.all(small ? [worker(),worker()] : [worker()]);
      release(null);
    } catch (e) {
      if (!stopped) {
        notice.textContent = e.message || '无法上传，请重新配对';
        rejected = files;
      }
    } finally {
      cancel.hidden = true;
      retry.hidden = stopped || !rejected.length;
    }
  }
  queues = queues.then(run,run);
  return queues;
}

const dropzone = document.getElementById('dropzone');
const fileInput = document.getElementById('fileInput');
document.getElementById('pickBtn').addEventListener('click', (e) => { e.stopPropagation(); fileInput.click(); });
dropzone.addEventListener('click', () => fileInput.click());
fileInput.addEventListener('change', () => { if (fileInput.files.length) uploadFiles(fileInput.files); fileInput.value = ''; });
dropzone.addEventListener('dragover', (e) => { e.preventDefault(); dropzone.classList.add('dragover'); });
dropzone.addEventListener('dragleave', () => dropzone.classList.remove('dragover'));
dropzone.addEventListener('drop', (e) => {
  e.preventDefault();
  dropzone.classList.remove('dragover');
  if (e.dataTransfer.files.length) uploadFiles(e.dataTransfer.files);
});

loadFiles();
// Refresh is explicit. Polling would keep an idle session alive.
</script>
</body>
</html>
""".trimIndent()

    private fun escapeHtml(raw: String): String {
        return raw
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
