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

  userInput.focus();
})();