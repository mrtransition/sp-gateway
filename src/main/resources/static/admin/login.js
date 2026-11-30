/* 配置台登录页脚本：只做表单提交与跳转，不保存令牌（令牌在 HttpOnly Cookie 里）。 */
(function () {
  'use strict';

  var form = document.getElementById('login-form');
  var errBox = document.getElementById('login-error');
  var btn = document.getElementById('login-btn');
  var userInput = document.getElementById('username');
  var passInput = document.getElementById('password');

  function showError(msg) {
    errBox.textContent = msg || '';
  }

  // 已被拦截器重定向过来时，带 ?next= 可回跳原页面
  function nextUrl() {
    var m = /[?&]next=([^&]+)/.exec(window.location.search);
    if (!m) return '/admin/index.html';
    try {
      var v = decodeURIComponent(m[1]);
      // 只允许站内路径，避免开放重定向
      return v.charAt(0) === '/' && v.indexOf('//') !== 0 ? v : '/admin/index.html';
    } catch (e) {
      return '/admin/index.html';
    }
  }

  // 若已有有效会话，直接进配置台
  fetch('/api/admin/auth/me', { credentials: 'same-origin' })
    .then(function (r) { if (r.ok) window.location.replace(nextUrl()); })
    .catch(function () { /* 未登录，停留在本页 */ });

  form.addEventListener('submit', function (e) {
    e.preventDefault();
    showError('');
    var username = (userInput.value || '').trim();
    var password = passInput.value || '';
    if (!username || !password) {
      showError('请输入用户名和密码');
      return;
    }

    btn.disabled = true;
    btn.textContent = '登录中…';

    fetch('/api/admin/auth/login', {
      method: 'POST',
      credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: username, password: password })
    }).then(function (res) {
      return res.text().then(function (txt) {
        var payload = null;
        try { payload = txt ? JSON.parse(txt) : null; } catch (e) { /* ignore */ }
        if (!res.ok || !payload || payload.code !== 'OK') {
          var msg = (payload && (payload.message || payload.error)) || ('登录失败（HTTP ' + res.status + '）');
          throw new Error(msg);
        }
        window.location.replace(nextUrl());
      });
    }).catch(function (err) {
      showError(err.message || '登录失败');
      passInput.value = '';
      passInput.focus();
      btn.disabled = false;
      btn.textContent = '登录';
     });
  });

  // ------------------------------------------------------------------
  // 哈希计算器（忘记密码时生成可写库的 PWD_HASH / SALT）
  // ------------------------------------------------------------------

  var panel = document.getElementById('hash-panel');
  var btnHash = document.getElementById('btn-hash');
  var btnClose = document.getElementById('hash-close');
  var hashPwd = document.getElementById('hash-password');
  var hashIter = document.getElementById('hash-iterations');
  var hashUser = document.getElementById('hash-username');
  var hashSalt = document.getElementById('hash-salt');
  var btnNewSalt = document.getElementById('hash-new-salt');
  var btnRun = document.getElementById('hash-run');
  var statusEl = document.getElementById('hash-status');
  var outBox = document.getElementById('hash-out');
  var sqlEl = document.getElementById('hash-sql');
  var btnCopy = document.getElementById('hash-copy');

  function setStatus(msg, kind) {
    statusEl.textContent = msg || '';
    statusEl.className = 'hash-note' + (kind ? ' ' + kind : '');
  }

  function togglePanel(open) {
    var show = open === undefined ? panel.hidden : open;
    panel.hidden = !show;
    btnHash.setAttribute('aria-expanded', String(show));
    if (show) {
      hashUser.value = (userInput.value || 'ADMIN').trim().toUpperCase() || 'ADMIN';
      hashPwd.focus();
    }
  }

  if (btnHash && panel) {
    btnHash.addEventListener('click', function () { togglePanel(panel.hidden); });
    btnClose.addEventListener('click', function () { togglePanel(false); btnHash.focus(); });

    btnNewSalt.addEventListener('click', function () {
      hashSalt.value = window.SpPbkdf2.randomSalt(16);
      setStatus('已生成随机盐', 'ok');
    });

    // 计算过程会阻塞主线程（12 万次迭代约数百毫秒），先让 UI 更新再算
    btnRun.addEventListener('click', function () {
      var pwd = hashPwd.value || '';
      if (!pwd) {
        setStatus('请输入新密码', 'err');
        hashPwd.focus();
        return;
      }
      var iter = parseInt(hashIter.value, 10);
      if (!iter || iter < 1000) {
        setStatus('迭代次数至少 1000', 'err');
        return;
      }
      var user = (hashUser.value || 'ADMIN').trim().toUpperCase();
      if (!/^[A-Z0-9_.-]+$/.test(user)) {
        setStatus('账号只能包含字母、数字、下划线、点、连字符', 'err');
        return;
      }

      btnRun.disabled = true;
      setStatus('计算中…');
      outBox.hidden = true;

      // 让浏览器先渲染“计算中”，再执行同步计算
      setTimeout(function () {
        try {
          var lib = window.SpPbkdf2;
          if (!lib) {
            throw new Error('哈希库未加载，请刷新页面');
          }
          var saltB64 = (hashSalt.value || '').trim();
          if (saltB64) {
            // 校验用户输入的盐是否合法 Base64
            var probe = lib.b64ToBytes(saltB64);
            if (!probe.length) {
              throw new Error('盐不是合法的 Base64');
            }
          } else {
            saltB64 = lib.randomSalt(16);
            hashSalt.value = saltB64;
          }

          var t0 = Date.now();
          var dk = lib.pbkdf2(lib.utf8(pwd), lib.b64ToBytes(saltB64), iter, 32);
          var hashB64 = lib.base64(dk);
          var cost = Date.now() - t0;

          sqlEl.textContent = buildSql(user, hashB64, saltB64, iter);
          outBox.hidden = false;
          setStatus('已生成（' + cost + ' ms）', 'ok');
          btnCopy.focus();
        } catch (e) {
          setStatus(e.message || '计算失败', 'err');
        } finally {
          btnRun.disabled = false;
        }
      }, 30);
    });

    btnCopy.addEventListener('click', function () {
      var txt = sqlEl.textContent || '';
      if (!txt) return;
      if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(txt).then(function () {
          setStatus('SQL 已复制到剪贴板', 'ok');
        }, function () {
          selectSql();
        });
      } else {
        selectSql();
      }
    });
  }

  function selectSql() {
    var range = document.createRange();
    range.selectNodeContents(sqlEl);
    var sel = window.getSelection();
    sel.removeAllRanges();
    sel.addRange(range);
    setStatus('已选中，请按 Ctrl+C 复制', 'ok');
  }

  /** 生成可直接执行的 UPDATE 语句。 */
  function buildSql(user, hashB64, saltB64, iter) {
    return '-- 将 ' + user + ' 的口令重置为你在左侧输入的新密码\n'
      + '-- 生成时间：' + new Date().toLocaleString() + '\n'
      + 'UPDATE SP_ADMIN_USER\n'
      + "   SET PWD_HASH    = '" + hashB64 + "',\n"
      + "       SALT        = '" + saltB64 + "',\n"
      + "       HASH_ALGO   = 'PBKDF2WithHmacSHA256',\n"
      + '       ITERATIONS  = ' + iter + ',\n'
      + '       FAIL_COUNT  = 0,\n'
      + '       LOCKED_UNTIL = NULL,\n'
      + '       UPDATED_AT  = SYSDATE\n'
      + " WHERE USERNAME = '" + user + "';\n"
      + 'COMMIT;\n\n'
      + '-- 校验（期望 1 行）\n'
      + "SELECT USERNAME, ITERATIONS, TO_CHAR(UPDATED_AT,'YYYY-MM-DD HH24:MI:SS') AS UPDATED_AT\n"
      + '  FROM SP_ADMIN_USER WHERE USERNAME = \'' + user + '\';';
  }

  userInput.focus();
})();
