/* sp-gateway 配置台 —— 前端交互
 * 数据模型：state.list（列表摘要） + state.current（当前方法全量配置）
 * 所有派生显示（调用签名、徽标、计数、校验提示）都从这两个模型计算，
 * 不存在第二份拷贝。
 */
(function () {
  'use strict';

  var API = '/api/admin/config';
  var PAGE_SIZE = 20;

  // ------------------------------------------------------------------
  // 基础工具
  // ------------------------------------------------------------------

  function $(sel, root) { return (root || document).querySelector(sel); }

  function el(tag, attrs, kids) {
    var node = document.createElement(tag);
    if (attrs) {
      Object.keys(attrs).forEach(function (k) {
        var v = attrs[k];
        if (v === null || v === undefined || v === false) return;
        if (k === 'class') node.className = v;
        else if (k === 'text') node.textContent = v;
        else if (k === 'html') node.innerHTML = v;
        else if (k === 'dataset') Object.assign(node.dataset, v);
        else if (k.slice(0, 2) === 'on' && typeof v === 'function') {
          node.addEventListener(k.slice(2).toLowerCase(), v);
        } else node.setAttribute(k, v === true ? '' : v);
      });
    }
    if (kids) {
      (Array.isArray(kids) ? kids : [kids]).forEach(function (c) {
        if (c === null || c === undefined || c === false) return;
        node.appendChild(typeof c === 'string' ? document.createTextNode(c) : c);
      });
    }
    return node;
  }

  function icon(paths, size) {
    var s = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" ' +
      'stroke-linecap="round" stroke-linejoin="round"' + (size ? ' style="width:' + size + 'px;height:' + size + 'px"' : '') + '>' +
      paths + '</svg>';
    var span = document.createElement('span');
    span.style.display = 'inline-flex';
    span.innerHTML = s;
    return span.firstChild;
  }

  var ICON = {
    warn: '<path d="M12 9v5"/><circle cx="12" cy="17.4" r="0.9" fill="currentColor" stroke="none"/><path d="M10.3 4.3 2.8 17.2A1.6 1.6 0 0 0 4.2 19.6h15.6a1.6 1.6 0 0 0 1.4-2.4L13.7 4.3a1.6 1.6 0 0 0-2.8 0Z"/>',
    err: '<circle cx="12" cy="12" r="9"/><path d="M12 8v4.6M12 16h.01"/>',
    ok: '<circle cx="12" cy="12" r="9"/><path d="m8 12.4 2.6 2.6L16 9.6"/>',
    info: '<circle cx="12" cy="12" r="9"/><path d="M12 11v5.2M12 8h.01"/>',
    trash: '<path d="M4 7h16M10 11v6M14 11v6"/><path d="M6 7l1 12.2A1.8 1.8 0 0 0 8.8 21h6.4a1.8 1.8 0 0 0 1.8-1.8L18 7"/><path d="M9 7V5.2A1.2 1.2 0 0 1 10.2 4h3.6A1.2 1.2 0 0 1 15 5.2V7"/>',
    up: '<path d="m6 14 6-6 6 6"/>',
    down: '<path d="m6 10 6 6 6-6"/>',
    plus: '<path d="M12 5v14M5 12h14"/>',
    rows: '<path d="M4 7h16M4 12h16M4 17h10"/>',
    db: '<ellipse cx="12" cy="6" rx="8" ry="3"/><path d="M4 6v6c0 1.7 3.6 3 8 3s8-1.3 8-3V6"/><path d="M4 12v6c0 1.7 3.6 3 8 3s8-1.3 8-3v-6"/>',
    code: '<path d="m8 8-4 4 4 4M16 8l4 4-4 4"/>',
    copy: '<rect x="9" y="9" width="11" height="11" rx="2"/><path d="M15 9V6a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v7a2 2 0 0 0 2 2h3"/>',
    save: '<path d="M5 5h11l3 3v11H5z"/><path d="M9 5v5h6V5M9 19v-5h6v5"/>',
    close: '<path d="M6 6l12 12M18 6 6 18"/>'
  };

  function debounce(fn, ms) {
    var t;
    return function () {
      var args = arguments, self = this;
      clearTimeout(t);
      t = setTimeout(function () { fn.apply(self, args); }, ms);
    };
  }

  function upper(v) { return (v || '').trim().toUpperCase(); }

  // ------------------------------------------------------------------
  // 提示
  // ------------------------------------------------------------------

  function toast(kind, msg) {
    var host = $('#toasts');
    var node = el('div', { class: 'toast ' + kind }, [icon(ICON[kind === 'err' ? 'err' : kind === 'ok' ? 'ok' : 'info']),
      el('div', { class: 'toast-msg', text: msg })]);
    host.appendChild(node);
    setTimeout(function () {
      node.style.transition = 'opacity .2s, transform .2s';
      node.style.opacity = '0';
      node.style.transform = 'translateY(4px)';
      setTimeout(function () { node.remove(); }, 220);
    }, kind === 'err' ? 5200 : 2600);
  }

  // ------------------------------------------------------------------
  // 请求
  // ------------------------------------------------------------------

  function request(path, options) {
    return requestRaw(API + path, options);
  }

  /**
   * 按完整路径发请求。
   *
   * 配置类接口共用前缀 /api/admin/config，所以上面封装了 request()；
   * 但认证（/api/admin/auth/**）和用户管理（/api/admin/users/**）不在该前缀下，
   * 必须用这个函数按绝对路径调用，否则会拼成 /api/admin/config/users 而 404。
   */
  function requestRaw(fullPath, options) {
    var opts = options || {};
    return fetch(fullPath, {
      method: opts.method || 'GET',
      // 会话在 HttpOnly Cookie 里，必须带同源凭证
      credentials: 'same-origin',
      headers: opts.body ? { 'Content-Type': 'application/json' } : undefined,
      body: opts.body ? JSON.stringify(opts.body) : undefined
    }).then(function (res) {
      // 会话过期：跳登录页，并把当前地址带回去便于回跳
      if (res.status === 401) {
        var back = encodeURIComponent(window.location.pathname + window.location.search);
        window.location.replace('/admin/login.html?next=' + back);
        throw new Error('未登录或会话已过期');
      }
      return res.text().then(function (txt) {
        var payload = null;
        try { payload = txt ? JSON.parse(txt) : null; } catch (e) { /* 非 JSON */ }
        if (!res.ok) {
          var m = (payload && (payload.message || payload.error)) || txt || ('HTTP ' + res.status);
          var err = new Error(m);
          err.status = res.status;
          err.code = payload && payload.code;
          throw err;
        }
        if (!payload) throw new Error('响应格式异常');
        if (payload.code && payload.code !== 'OK') throw new Error(payload.message || payload.code);
        return payload.data;
      });
    });
  }

  /** 管理端（非配置）接口前缀。 */
  var ADMIN_API = '/api/admin';
  function adminRequest(path, options) {
    return requestRaw(ADMIN_API + path, options);
  }

  // ------------------------------------------------------------------
  // 弹层：文本输入 / 确认
  // ------------------------------------------------------------------

  var modalHost = null;

  function openModal(card) {
    closeModal();
    modalHost = el('div', { class: 'preview open modal', role: 'dialog', 'aria-modal': 'true' }, card);
    document.body.appendChild(modalHost);
    modalHost.addEventListener('mousedown', function (e) {
      if (e.target === modalHost) closeModal();
    });
    var focusable = modalHost.querySelector('input, button.btn-primary, button');
    if (focusable) setTimeout(function () { focusable.focus(); }, 30);
    return modalHost;
  }

  function closeModal() {
    if (modalHost) { modalHost.remove(); modalHost = null; }
  }

  document.addEventListener('keydown', function (e) {
    if (e.key === 'Escape' && modalHost) { e.stopPropagation(); closeModal(); }
  });

  function askText(opt) {
    return new Promise(function (resolve) {
      var input = el('input', { class: 'input mono', type: 'text', value: opt.value || '', placeholder: opt.placeholder || '' });
      var errLine = el('div', { class: 'field-err' });
      var body = el('div', { class: 'panel-body' }, [
        el('div', { class: 'field' }, [
          el('div', { class: 'field-label', text: opt.label || '' }),
          input,
          opt.hint ? el('div', { class: 'field-hint', text: opt.hint }) : null,
          errLine
        ])
      ]);
      var okBtn = el('button', { type: 'button', class: 'btn btn-sm btn-primary', text: opt.confirmText || '确定' });
      var cancelBtn = el('button', { type: 'button', class: 'btn btn-sm', text: '取消' });
      var card = el('div', { class: 'preview-card', style: 'width:min(430px,100%)' }, [
        el('div', { class: 'preview-head' }, [el('div', { class: 'preview-title', text: opt.title || '' })]),
        body,
        el('div', { class: 'preview-foot' }, [el('span', { class: 'hint' }), cancelBtn, okBtn])
      ]);
      openModal(card);
      setTimeout(function () { input.focus(); input.select(); }, 20);

      function done(val) { closeModal(); resolve(val); }
      function submit() {
        var v = (input.value || '').trim();
        if (opt.validate) {
          var msg = opt.validate(v);
          if (msg) {
            errLine.textContent = msg;
            errLine.classList.add('show');
            input.classList.add('invalid');
            input.focus();
            return;
          }
        }
        done(v);
      }
      okBtn.addEventListener('click', submit);
      cancelBtn.addEventListener('click', function () { done(null); });
      input.addEventListener('keydown', function (e) {
        if (e.key === 'Enter') { e.preventDefault(); submit(); }
      });
    });
  }

  function confirmAction(opt) {
    return new Promise(function (resolve) {
      var okBtn = el('button', { type: 'button', class: 'btn btn-sm ' + (opt.danger ? 'btn-danger' : 'btn-primary'), text: opt.confirmText || '确定' });
      var cancelBtn = el('button', { type: 'button', class: 'btn btn-sm', text: '取消' });
      var card = el('div', { class: 'preview-card', style: 'width:min(470px,100%)' }, [
        el('div', { class: 'preview-head' }, [el('div', { class: 'preview-title', text: opt.title || '确认操作' })]),
        el('div', { class: 'panel-body' }, [
          el('div', { style: 'font-size:13px;line-height:1.65;color:var(--muted)' }, opt.body || ''),
          opt.extra || null
        ]),
        el('div', { class: 'preview-foot' }, [el('span', { class: 'hint' }), cancelBtn, okBtn])
      ]);
      openModal(card);
      setTimeout(function () { okBtn.focus(); }, 20);
      okBtn.addEventListener('click', function () { closeModal(); resolve(true); });
      cancelBtn.addEventListener('click', function () { closeModal(); resolve(false); });
    });
  }
  // ------------------------------------------------------------------
  // 状态
  // ------------------------------------------------------------------

  var state = {
    list: { items: [], total: 0, page: 1, size: PAGE_SIZE, totalPages: 0 },
    filter: { keyword: '', enabled: 'all', client: 'all' },
    clients: [],
    stats: null,
    current: null,      // 正在编辑的配置（工作副本）
    snapshot: null,     // 载入时的原始值，用于判断是否有未保存修改
    mode: 'idle',       // idle | create | edit
    selected: null,     // 列表中被选中的方法名
    saving: false,
    touched: false,     // 是否已开始编辑（未触碰前不显示红框与错误文案）
    meta: { owners: [], packages: [], procedures: [] }
  };

  var CONST = {
    bindModes: ['METADATA', 'DECLARED'],
    resultModes: ['CURSOR', 'OUT_PARAMS', 'NONE'],
    txModes: ['NONE', 'SPRING'],
    directions: ['IN', 'OUT', 'INOUT']
  };

  /**
   * 三种模式的内嵌说明。
   * 目的：配置页即可看懂选择依据，不必翻文档。
   * 每项：一句话结论 + 行为 + 适用/不适用 + 常见坑。
   */
  var MODE_DOC = {
    METADATA: {
      brief: '由 JDBC 驱动自动发现参数签名，不用逐条声明',
      behavior: '首次调用读取 Oracle 数据字典（ALL_ARGUMENTS）拿到参数名、方向、类型；' +
        'SP_PARAM_DEF 可留空，也可只写 OUT CURSOR 用于绑定结果集。',
      good: '过程签名稳定、非重载、想快速接入',
      bad: '存在重载（OVERLOAD）、或需要严格控制绑定顺序',
      pitfall: '重载过程会让驱动无法定位签名；参数读错时才需要改配置。'
    },
    DECLARED: {
      brief: '完全按 SP_PARAM_DEF 显式声明，关闭元数据访问',
      behavior: '网关只用配置表里的参数（名/方向/类型/顺序）生成调用串，' +
        '运行时不再查 ALL_ARGUMENTS。',
      good: '重载过程、需要精确控制绑定顺序、库权限受限无法查字典',
      bad: '参数没配全（会导致调用签名与过程不一致）',
      pitfall: '必须列全所有参数并按位置排好；漏一个就报"参数未绑定"。'
    },
    CURSOR: {
      brief: '主要返回游标结果集（最常用）',
      behavior: '把 OUT 的 SYS_REFCURSOR 转成 JSON 数组返回。' +
        '非游标的 OUT 参数（如 O_ERR_CODE）也会一并返回，不会被丢弃。',
      good: '查询类过程，用游标返回多行结果',
      bad: '过程只返回标量，或没有 OUT CURSOR 参数',
      pitfall: '必须至少配一个 OUT CURSOR 参数，否则保存会被拦截。'
    },
    OUT_PARAMS: {
      brief: '返回 OUT 标量参数（不处理游标）',
      behavior: '把过程回填的 OUT / INOUT 参数按名称返回，游标不会被展开。',
      good: '只返回状态码、总数、单值等标量',
      bad: '需要返回多行数据',
      pitfall: '若过程同时有游标，用 CURSOR 模式；否则调用方拿不到行数据。'
    },
    NONE: {
      brief: '不返回任何数据，只执行',
      behavior: '响应 data 为空对象，适合写入/更新类过程。',
      good: '纯写入、批处理、无返回值的同步类过程',
      bad: '需要知道过程内部是否成功（该模式看不到 OUT 参数）',
      pitfall: '过程用 O_ERR_CODE 报错时，NONE 模式无法把错误带回；需要错误可见请改用 OUT_PARAMS 或 CURSOR。'
    },
    'NONE-tx': {
      brief: '不包 Spring 事务（默认）',
      behavior: '网关只负责调用，提交/回滚由存储过程自己控制（过程内 COMMIT/ROLLBACK）。',
      good: '过程内部已自行管理事务（绝大多数存量过程）',
      bad: '需要"多次调用整体成功或整体回滚"',
      pitfall: '若过程里没有 COMMIT，连接归还时可能回滚，导致"调了但没生效"。'
    },
    SPRING: {
      brief: '由 Spring 统一管理事务',
      behavior: '网关在调用外层开启事务，异常时整体回滚；过程内不要自己 COMMIT。',
      good: '需要网关侧保证原子性的场景',
      bad: '过程内部已写 COMMIT/ROLLBACK（会与 Spring 事务冲突）',
      pitfall: '过程里若自行提交，Spring 无法回滚已提交部分，务必确认过程不写 COMMIT。'
    }
  };

  /** 渲染一组模式按钮 + 内嵌说明卡 */
  function modeSelector(options, current, onChange, docPrefix) {
    var descHost = el('div', { class: 'mode-doc' });

    function paintDoc(value) {
      var key = (docPrefix === 'tx' && value === 'NONE') ? 'NONE-tx' : value;
      var d = MODE_DOC[key];
      descHost.innerHTML = '';
      if (!d) return;
      descHost.appendChild(el('div', { class: 'mode-doc-head' }, [
        el('span', { class: 'mode-doc-title', text: value }),
        el('span', { class: 'mode-doc-brief', text: d.brief })
      ]));
      descHost.appendChild(el('div', { class: 'mode-doc-row' }, [
        el('b', { text: '做什么：' }), el('span', { text: d.behavior })
      ]));
      descHost.appendChild(el('div', { class: 'mode-doc-row' }, [
        el('b', { text: '适合：' }), el('span', { text: d.good })
      ]));
      descHost.appendChild(el('div', { class: 'mode-doc-row' }, [
        el('b', { text: '不适合：' }), el('span', { text: d.bad })
      ]));
      descHost.appendChild(el('div', { class: 'mode-doc-row mode-doc-warn' }, [
        el('b', { text: '注意：' }), el('span', { text: d.pitfall })
      ]));
    }

    var group = segmented(options, current, function (v) {
      paintDoc(v);
      onChange(v);
    });
    paintDoc(current);
    return el('div', {}, [group, descHost]);
  }

  function clone(o) { return JSON.parse(JSON.stringify(o)); }

  function normalizeParams(params) {
    return (params || []).map(function (p, i) {
      return {
        paramName: p.paramName || '',
        apiName: p.apiName || '',
        paramDirection: (p.paramDirection || 'IN').toUpperCase(),
        sqlType: p.sqlType || '',
        apiType: p.apiType || '',
        position: p.position === null || p.position === undefined ? i + 1 : p.position,
        required: p.required === undefined || p.required === null
          ? (p.paramDirection || 'IN').toUpperCase() !== 'OUT'
          : !!p.required,
        _touched: true
      };
    });
  }

  // 刚添加、还没填任何内容的空行：既不算错误，也不参与保存
  function isBlankRow(p) {
    return !p._touched && !(p.paramName || '').trim() && !(p.sqlType || '').trim()
      && !(p.apiName || '').trim() && !(p.apiType || '').trim();
  }

  function normalizeMethod(m, isNew) {
    var base = m || {};
    var fb = !!base.fallback;
    // 继承视图：展示的是公共配置的副本，但保存必须落成本调用方的专属配置，
    // 绝不能写回 '*'（否则会波及所有回退到公共配置的调用方）。
    var effectiveClient = fb
      ? (base.requestedClientCode || '*')
      : (base.clientCode || (base.requestedClientCode || '*'));
    return {
      clientCode: effectiveClient,
      originalClientCode: isNew || fb ? null : (base.clientCode || '*'),
      // 继承视图按"新建"处理：插入专属行，公共行保持不动
      creatingOverride: fb,
      fallback: fb,
      requestedClientCode: base.requestedClientCode || null,
      originalMethodName: isNew || fb ? null : base.methodName,
      methodName: base.methodName || '',
      schemaName: base.schemaName || '',
      packageName: base.packageName || '',
      procedureName: base.procedureName || '',
      bindMode: (base.bindMode || 'METADATA').toUpperCase(),
      resultMode: (base.resultMode || 'CURSOR').toUpperCase(),
      transactionMode: (base.transactionMode || 'NONE').toUpperCase(),
      enabled: base.enabled === undefined ? true : !!base.enabled,
      remark: base.remark || '',
      params: normalizeParams(base.params)
    };
  }

  function isDirty() {
    if (!state.current) return false;
    if (!state.snapshot) return false;
    return JSON.stringify(state.current) !== JSON.stringify(state.snapshot);
  }

  // 调用签名：SCHEMA.PACKAGE.PROC.PARAMS
  // 配置的唯一标识：调用方 + 方法名。
  // 两者都允许包含点号，因此内部键不能再用 '.' 拼接，否则 "A.sync.order"
  // 会被拆成 client=A.sync / method=order，打开到错误的配置。
  var REF_SEP = '\u0000';
  function refOf(m) { return (m.clientCode || '*') + REF_SEP + (m.methodName || ''); }
  function labelOf(m) { return (m.clientCode || '*') + '.' + (m.methodName || ''); }
  function refForItem(item) {
    return refOf(item.inherited
      ? { clientCode: state.filter.client, methodName: item.methodName }
      : item);
  }

  function isDefaultClient(c) { return !c || c === '*'; }

  function signatureOf(m) {
    var parts = [];
    if (m.schemaName) parts.push(m.schemaName.toUpperCase());
    if (m.packageName) parts.push(m.packageName.toUpperCase());
    parts.push((m.procedureName || '?').toUpperCase());
    return parts;
  }

  // ------------------------------------------------------------------
  // 校验（与后端 MethodConfigService.normalizeAndValidate 保持一致）
  // ------------------------------------------------------------------

  var METHOD_NAME_RE = /^[A-Za-z0-9_.-]+$/;

  function validate(m) {
    var errs = [];   // 阻断保存
    var warns = [];  // 提示但可保存

    var name = (m.methodName || '').trim();
    if (!name) {
      errs.push({ field: 'methodName', msg: '方法名不能为空' });
    } else if (name.length > 100) {
      errs.push({ field: 'methodName', msg: '方法名长度不能超过 100' });
    } else if (!METHOD_NAME_RE.test(name) || name === '*') {
      errs.push({ field: 'methodName', msg: '方法名只能包含字母、数字、下划线、点和连字符，且不能为 *' });
    }
    if (!(m.procedureName || '').trim()) {
      errs.push({ field: 'procedureName', msg: '过程名不能为空' });
    } else if (m.procedureName.trim().length > 100) {
      errs.push({ field: 'procedureName', msg: '过程名长度不能超过 100' });
    }
    if ((m.schemaName || '').length > 30) errs.push({ field: 'schemaName', msg: 'schema 长度不能超过 30' });
    if ((m.packageName || '').length > 30) errs.push({ field: 'packageName', msg: '包名长度不能超过 30' });
    if ((m.remark || '').length > 500) errs.push({ field: 'remark', msg: '备注长度不能超过 500' });

    var seen = {};
    var seenApi = {};
    var hasCursorOut = false;
    m.params.forEach(function (p, i) {
      if (isBlankRow(p)) return;   // 未填写的空行不参与校验
      var label = '第 ' + (i + 1) + ' 个参数';
      var pname = (p.paramName || '').trim();
      if (!pname) {
        errs.push({ field: 'p' + i + '.name', msg: label + '：参数名不能为空' });
      } else if (pname.length > 100) {
        errs.push({ field: 'p' + i + '.name', msg: label + '：参数名长度不能超过 100' });
      } else {
        var key = pname.toUpperCase();
        if (seen[key]) {
          errs.push({ field: 'p' + i + '.name', msg: label + '：参数名重复（' + pname + '，Oracle 参数名不区分大小写）' });
        }
        seen[key] = true;
      }
      if (!(p.sqlType || '').trim()) {
        errs.push({ field: 'p' + i + '.type', msg: label + '：SQL 类型不能为空' });
      } else if (p.sqlType.trim().length > 50) {
        errs.push({ field: 'p' + i + '.type', msg: label + '：SQL 类型长度不能超过 50' });
      }

      // 对外参数名：可留空（等价于过程名）
      var apiName = (p.apiName || '').trim();
      if (apiName.length > 100) {
        errs.push({ field: 'p' + i + '.apiName', msg: label + '：对外参数名长度不能超过 100' });
      } else if (apiName) {
        var apiKey = apiName.toUpperCase();
        if (seenApi[apiKey]) {
          errs.push({ field: 'p' + i + '.apiName', msg: label + '：对外参数名重复（' + apiName + '）' });
        }
        seenApi[apiKey] = true;
      }

      // 对外类型：可留空（等价于过程类型），但不能是游标
      var apiType = (p.apiType || '').trim();
      if (apiType.length > 50) {
        errs.push({ field: 'p' + i + '.apiType', msg: label + '：对外类型长度不能超过 50' });
      } else if (upper(apiType) === 'CURSOR' || upper(apiType) === 'SYS_REFCURSOR') {
        errs.push({ field: 'p' + i + '.apiType', msg: label + '：对外类型不能是 CURSOR（无法序列化为 JSON）' });
      }
      var isCursor = upper(p.sqlType) === 'CURSOR' || upper(p.sqlType) === 'SYS_REFCURSOR';
      if (isCursor && p.paramDirection !== 'OUT') {
        errs.push({ field: 'p' + i + '.dir', msg: label + '：CURSOR 参数的方向必须是 OUT' });
      }
      if (isCursor && p.paramDirection === 'OUT') hasCursorOut = true;
      if (p.position !== null && p.position !== '' && Number(p.position) < 1) {
        errs.push({ field: 'p' + i + '.pos', msg: label + '：位置必须大于 0' });
      }
      if (p.paramDirection === 'OUT' && p.required) {
        warns.push({ msg: label + '：OUT 参数标记为必填没有实际意义' });
      }
    });

    var effectiveParamCount = 0;
    m.params.forEach(function (p) {
      if (!isBlankRow(p)) effectiveParamCount++;
    });

    if (m.resultMode === 'CURSOR' && !hasCursorOut) {
      errs.push({ field: 'resultMode', msg: '结果模式为 CURSOR 时，必须至少有一个 OUT 且类型为 CURSOR 的参数' });
    }
    if (m.bindMode === 'DECLARED' && effectiveParamCount === 0) {
      errs.push({ field: 'bindMode', msg: 'DECLARED 模式必须列出过程的全部参数，当前参数表为空' });
    }
    if (!m.packageName && !m.schemaName) {
      warns.push({ msg: '未填写 schema 和包名，将使用数据库连接用户身份调用过程' });
    }

    return { errs: errs, warns: warns };
  }

  // 未触碰表单时不展示错误，避免新建页一打开就是一片红色
  function displayCheck(check) {
    if (state.touched) return check;
    return { errs: [], warns: check.warns };
  }

  function fieldError(errs, field) {
    for (var i = 0; i < errs.length; i++) {
      if (errs[i].field === field) return errs[i].msg;
    }
    return null;
  }

  // ------------------------------------------------------------------
  // 列表渲染
  // ------------------------------------------------------------------

  function renderList() {
    var host = $('#method-list');
    host.innerHTML = '';

    if (state.list.items.length === 0) {
      var isFiltered = state.filter.keyword || state.filter.enabled !== 'all' || state.filter.client !== 'all';
      host.appendChild(el('div', { class: 'empty' }, [
        el('div', { class: 'empty-art' }, [icon(ICON.rows)]),
        el('h3', { text: isFiltered ? '没有匹配的方法' : '还没有配置任何方法' }),
        el('p', { text: isFiltered ? '试着换个关键字，或把筛选切回「全部」。' : '新建第一个方法配置，把 Oracle 存储过程映射成 HTTP 接口。' }),
        el('div', { class: 'empty-actions' }, [
          isFiltered
            ? el('button', { type: 'button', class: 'btn btn-sm', text: '清除筛选', onclick: clearFilters })
            : el('button', { type: 'button', class: 'btn btn-sm btn-primary', text: '新建方法', onclick: startCreate })
        ])
      ]));
    } else {
      state.list.items.forEach(function (item) {
        var active = state.selected === refForItem(item) && state.mode === 'edit';
        var card = el('div', {
          class: 'mcard', role: 'button', tabindex: '0',
          'aria-current': active ? 'true' : 'false',
          onclick: function () { openItem(item); },
          onkeydown: function (e) {
            if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); openItem(item); }
          }
        }, [
          el('div', { class: 'mcard-top' }, [
            item.inherited
              ? el('span', { class: 'badge badge-warn', text: '继承' })
              : (isDefaultClient(item.clientCode)
                ? el('span', { class: 'badge', text: '*' })
                : el('span', { class: 'badge badge-accent', text: item.clientCode })),
            el('span', { class: 'mcard-name', text: item.methodName }),
            item.enabled
              ? el('span', { class: 'badge badge-ok' }, [el('span', { class: 'dot' }), 'ON'])
              : el('span', { class: 'badge' }, [el('span', { class: 'dot' }), 'OFF'])
          ]),
          el('div', { class: 'mcard-sub', text: (item.packageName ? item.packageName + '.' : '') + item.procedureName }),
          el('div', { class: 'mcard-meta' }, [
            el('span', { class: 'badge' + (item.bindMode === 'DECLARED' ? ' badge-accent' : ''), text: item.bindMode }),
            el('span', { class: 'badge', text: item.resultMode }),
            item.transactionMode === 'SPRING' ? el('span', { class: 'badge badge-warn', text: 'TX:SPRING' }) : null,
            el('span', { class: 'badge', text: item.paramCount + ' 参数' })
          ])
        ]);
        if (item.remark) card.title = item.remark;

        var ops = el('div', { class: 'mcard-ops' }, [
          el('button', {
            type: 'button',
            disabled: !!item.inherited,
            // 继承行本身不是一条独立配置，直接启停会写到 '*'，影响所有回退到公共配置的调用方
            title: item.inherited
              ? '继承自公共配置，请切换到「* 公共配置」后再启停'
              : (item.enabled ? '停用（立即生效）' : '启用（立即生效）'),
            'aria-label': (item.enabled ? '停用 ' : '启用 ') + item.methodName,
            onclick: function (e) {
              e.stopPropagation();
              if (item.inherited) return;
              toggleFromList(item);
            }
          }, [item.enabled
            ? icon('<path d="M9 6v12M15 6v12"/>')
            : icon('<path d="m7 5 11 7-11 7z"/>')])
        ]);

        host.appendChild(el('div', { class: 'mcard-wrap', role: 'listitem' }, [card, ops]));
      });
    }

    $('#cnt-all').textContent = state.stats ? state.stats.methods : state.list.total;
    $('#cnt-on').textContent = state.stats ? state.stats.enabled : '-';
    $('#cnt-off').textContent = state.stats ? state.stats.disabled : '-';

    renderPager();
  }

  function renderPager() {
    var host = $('#pager');
    var l = state.list;
    if (!l.totalPages || l.totalPages <= 1) { host.hidden = true; host.innerHTML = ''; return; }
    host.hidden = false;
    host.innerHTML = '';

    host.appendChild(el('span', { class: 'pg-info', text: l.total + ' 条 · 第 ' + l.page + '/' + l.totalPages + ' 页' }));
    var prev = el('button', { type: 'button', text: '‹', 'aria-label': '上一页', disabled: l.page <= 1 });
    prev.addEventListener('click', function () { gotoPage(l.page - 1); });
    host.appendChild(prev);

    var start = Math.max(1, l.page - 2);
    var end = Math.min(l.totalPages, start + 4);
    start = Math.max(1, end - 4);
    for (var p = start; p <= end; p++) {
      (function (page) {
        var b = el('button', { type: 'button', text: String(page), 'aria-current': page === l.page ? 'true' : 'false' });
        b.addEventListener('click', function () { gotoPage(page); });
        host.appendChild(b);
      })(p);
    }

    var next = el('button', { type: 'button', text: '›', 'aria-label': '下一页', disabled: l.page >= l.totalPages });
    next.addEventListener('click', function () { gotoPage(l.page + 1); });
    host.appendChild(next);
  }

  function gotoPage(page) {
    if (page < 1 || page > state.list.totalPages) return;
    state.list.page = page;
    loadList();
  }

  function clearFilters() {
    state.filter.keyword = '';
    state.filter.enabled = 'all';
    state.list.page = 1;
    $('#search').value = '';
    document.querySelectorAll('.chip[data-filter]').forEach(function (c) {
      c.setAttribute('aria-pressed', c.dataset.filter === 'all' ? 'true' : 'false');
    });
    loadList();
  }
  // ------------------------------------------------------------------
  // 详情渲染
  // ------------------------------------------------------------------

  function renderDetail() {
    var host = $('#detail');
    host.innerHTML = '';

    if (state.mode === 'idle') {
      host.appendChild(renderWelcome());
      return;
    }

    var m = state.current;
    var check = validate(m);
    var shown = displayCheck(check);

    host.appendChild(el('div', { class: 'detail-scroll' }, [
      renderHead(m, shown),
      m.fallback ? renderFallbackNotice(m) : null,
      renderIssues(shown),
      renderBasePanel(m, shown),
      renderParamPanel(m, shown),
      renderDraftPanel(m)
    ]));
    host.appendChild(renderSaveBar(check, shown));
  }

  function renderFallbackNotice(m) {
    return el('div', {
      style: 'display:flex;gap:9px;align-items:flex-start;padding:10px 13px;margin-bottom:12px;' +
        'border-radius:var(--radius-sm);background:var(--warn-soft);border:1px solid var(--warn-line);color:var(--warn);' +
        'font-size:12.4px;line-height:1.6'
    }, [
      icon(ICON.warn, 15),
      el('div', { style: 'flex:1;min-width:0' }, [
        el('div', {}, [
          '调用方 ', el('b', { text: m.requestedClientCode || '' }),
          ' 没有专属配置，当前展示的是公共配置 ', el('b', { style: 'font-family:var(--mono)', text: '*' }),
          '。这里的修改会先落成该调用方的专属副本。'
        ])
      ]),
      el('button', {
        type: 'button', class: 'btn btn-sm',
        onclick: function () {
          // 转成"新建专属配置"：以当前公共配置为模板
          state.current.clientCode = m.requestedClientCode;
          state.current.originalClientCode = '*';
          state.current.originalMethodName = null;
          state.current.fallback = false;
          state.mode = 'create';
          state.touched = true;
          renderDetail();
          toast('info', '正在为 ' + m.requestedClientCode + ' 创建专属配置，保存后生效');
        }
      }, ['创建专属配置'])
    ]);
  }

  function renderWelcome() {
    return el('div', { class: 'empty' }, [
      el('div', { class: 'empty-art' }, [icon(ICON.db)]),
      el('h3', { text: '选择左侧方法开始配置' }),
      el('p', { text: '这个页面把 SP_METHOD_CONFIG 与 SP_PARAM_DEF 两张表合成一次编辑：填好过程和参数，保存时事务内一起写入，并自动清理网关缓存。' }),
      el('div', { class: 'empty-actions' }, [
        el('button', { type: 'button', class: 'btn btn-sm btn-primary', text: '新建方法', onclick: startCreate }),
        state.list.items.length
          ? el('button', { type: 'button', class: 'btn btn-sm', text: '打开第一个', onclick: function () { openMethod(refForItem(state.list.items[0])); } })
          : null
      ])
    ]);
  }

  function renderHead(m, check) {
    var sig = signatureOf(m);
    var callLine = [];
    sig.forEach(function (part, i) {
      if (i > 0) callLine.push(el('span', { class: 'sep', text: '.' }));
      callLine.push(el('b', { text: part }));
    });
    callLine.push(el('span', { class: 'sep', text: '(' }));
    callLine.push(el('span', { text: m.params.map(function (p) { return (p.paramName || '?').toUpperCase(); }).join(', ') }));
    callLine.push(el('span', { class: 'sep', text: ')' }));
    callLine.push(el('span', { class: 'sep', text: '  →  ' }));
    callLine.push(el('span', { text: m.resultMode }));

    var badges = [];
    badges.push(isDefaultClient(m.clientCode)
      ? el('span', { class: 'badge', text: '公共 *' })
      : el('span', { class: 'badge badge-accent', text: m.clientCode }));
    if (m.fallback) badges.push(el('span', { class: 'badge badge-warn', text: '继承公共配置' }));
    badges.push(el('span', { class: 'badge ' + (m.enabled ? 'badge-ok' : ''), text: m.enabled ? 'ENABLED' : 'DISABLED' }));
    badges.push(el('span', { class: 'badge' + (m.bindMode === 'DECLARED' ? ' badge-accent' : ''), text: m.bindMode }));
    badges.push(el('span', { class: 'badge', text: m.resultMode }));
    badges.push(el('span', { class: 'badge' + (m.transactionMode === 'SPRING' ? ' badge-warn' : ''), text: 'TX ' + m.transactionMode }));
    if (check.errs.length) badges.push(el('span', { class: 'badge badge-danger', text: check.errs.length + ' 项待修正' }));
    else if (state.mode === 'edit') badges.push(el('span', { class: 'badge badge-ok', text: '校验通过' }));

    var actions = [];
    if (state.mode === 'edit') {
      actions.push(el('button', { type: 'button', class: 'btn btn-sm', title: '基于当前配置复制出一个新方法', onclick: copyCurrent }, [
        icon(ICON.copy, 14), '复制'
      ]));
      actions.push(el('button', { type: 'button', class: 'btn btn-sm', title: '仅刷新网关缓存，不修改配置', onclick: refreshCache }, [
        '刷新缓存'
      ]));
      if (!m.creatingOverride) {
        actions.push(el('button', { type: 'button', class: 'btn btn-sm btn-danger', onclick: deleteCurrent }, [
          icon(ICON.trash, 14), '删除'
        ]));
      }
    }

    return el('div', { class: 'd-head' }, [
      el('div', { class: 'd-title' }, [
        el('h1', { class: 'd-name' }, [
          el('span', { style: 'color:var(--muted);font-weight:600',
            text: ((m.fallback && m.requestedClientCode) ? m.requestedClientCode : (m.clientCode || '*')) + '.' }),
          el('span', { text: m.methodName || '（未命名方法）' })
        ]),
        el('div', { class: 'd-call' }, callLine),
        el('div', { class: 'd-badges' }, badges)
      ]),
      el('div', { class: 'd-actions' }, actions)
    ]);
  }

  function fieldWrap(labelText, control, opts) {
    var o = opts || {};
    return el('div', { class: 'field' }, [
      el('div', { class: 'field-label' }, [
        el('span', { text: labelText }),
        o.required ? el('span', { class: 'req', text: '*' }) : null,
        o.optional ? el('span', { class: 'opt', text: '可选' }) : null
      ]),
      control,
      o.hint ? el('div', { class: 'field-hint', text: o.hint }) : null,
      el('div', { class: 'field-err' + (o.error ? ' show' : ''), text: o.error || '' })
    ]);
  }

  function textInput(key, opts) {
    var o = opts || {};
    var input = el('input', {
      class: 'input' + (o.mono ? ' mono' : '') + (o.error ? ' invalid' : ''),
      type: 'text',
      value: state.current[key] || '',
      placeholder: o.placeholder || '',
      maxlength: o.maxlength || null,
      autocomplete: 'off'
    });
    input.addEventListener('input', function () {
      state.current[key] = input.value;
      onFieldEdited(input, key);
    });
    if (o.dataset) {
      Object.keys(o.dataset).forEach(function (k) { input.dataset[k] = o.dataset[k]; });
    }
    return input;
  }

  // 字段变化后的轻量刷新：不重建输入框，避免丢失焦点
  function onFieldEdited(input, key) {
    state.touched = true;
    var check = validate(state.current);
    var wrap = input.closest('.field');
    if (wrap) {
      var errNode = wrap.querySelector('.field-err');
      var msg = fieldError(check.errs, key);
      if (errNode) {
        errNode.textContent = msg || '';
        errNode.classList.toggle('show', !!msg);
      }
      input.classList.toggle('invalid', !!msg);
    }
    syncDerived(check);
  }

  function syncDerived(check) {
    var shown = displayCheck(check);
    updateSaveBar(check, shown);
    updateIssues(shown);
    updateBadges(shown);
    updateParamMeta();
    var nameNode = $('.d-name');
    if (nameNode) nameNode.textContent = state.current.methodName || '（未命名方法）';
    var callNode = $('.d-call');
    if (callNode) {
      callNode.innerHTML = '';
      buildCallLine().forEach(function (n) { callNode.appendChild(n); });
    }
  }

  function updateIssues(check) {
    var issuesHost = $('#issues-host');
    if (!issuesHost) return;
    issuesHost.innerHTML = '';
    var list = renderIssueList(check);
    if (list) issuesHost.appendChild(list);
    issuesHost.hidden = !list;
  }

  function updateBadges(check) {
    var host = $('.d-badges');
    if (!host) return;
    var m = state.current;
    host.innerHTML = '';
    host.appendChild(el('span', { class: 'badge ' + (m.enabled ? 'badge-ok' : ''), text: m.enabled ? 'ENABLED' : 'DISABLED' }));
    host.appendChild(el('span', { class: 'badge' + (m.bindMode === 'DECLARED' ? ' badge-accent' : ''), text: m.bindMode }));
    host.appendChild(el('span', { class: 'badge', text: m.resultMode }));
    host.appendChild(el('span', { class: 'badge' + (m.transactionMode === 'SPRING' ? ' badge-warn' : ''), text: 'TX ' + m.transactionMode }));
    if (check.errs.length) host.appendChild(el('span', { class: 'badge badge-danger', text: check.errs.length + ' 项待修正' }));
    else if (state.mode === 'edit') host.appendChild(el('span', { class: 'badge badge-ok', text: '校验通过' }));
  }

  function buildCallLine() {
    var m = state.current;
    var out = [];
    signatureOf(m).forEach(function (part, i) {
      if (i > 0) out.push(el('span', { class: 'sep', text: '.' }));
      out.push(el('b', { text: part }));
    });
    out.push(el('span', { class: 'sep', text: '(' }));
    out.push(el('span', { text: m.params.map(function (p) { return (p.paramName || '?').toUpperCase(); }).join(', ') }));
    out.push(el('span', { class: 'sep', text: ')' }));
    out.push(el('span', { class: 'sep', text: '  →  ' }));
    out.push(el('span', { text: m.resultMode }));
    return out;
  }

  function segmented(options, current, onChange) {
    var group = el('div', { class: 'segmented', role: 'group' });
    options.forEach(function (opt) {
      var b = el('button', {
        type: 'button', text: opt,
        'aria-pressed': current === opt ? 'true' : 'false'
      });
      b.addEventListener('click', function () {
        group.querySelectorAll('button').forEach(function (x) { x.setAttribute('aria-pressed', 'false'); });
        b.setAttribute('aria-pressed', 'true');
        onChange(opt);
      });
      group.appendChild(b);
    });
    return group;
  }

  function renderBasePanel(m, check) {
    var nameErr = fieldError(check.errs, 'methodName');
    var procErr = fieldError(check.errs, 'procedureName');

    var enabledToggle = el('label', { class: 'switch' }, [
      (function () {
        var cb = el('input', { type: 'checkbox' });
        cb.checked = m.enabled;
        cb.addEventListener('change', function () {
          state.current.enabled = cb.checked;
          syncDerived(validate(state.current));
        });
        return cb;
      })(),
      el('span', { class: 'switch-track' }),
      el('span', { class: 'switch-label', text: m.enabled ? '启用' : '停用' })
    ]);
    // 开关文案跟随
    var cbNode = enabledToggle.querySelector('input');
    cbNode.addEventListener('change', function () {
      enabledToggle.querySelector('.switch-label').textContent = cbNode.checked ? '启用' : '停用';
    });

    return el('section', { class: 'panel' }, [
      el('div', { class: 'panel-head' }, [
        el('div', { class: 'panel-title' }, [icon(ICON.code), '方法映射']),
        el('div', { class: 'panel-spacer', style: 'margin-left:auto' }, [enabledToggle])
      ]),
      el('div', { class: 'panel-body' }, [
        el('div', { class: 'grid-2' }, [
          fieldWrap('调用方', (function () {
            var shownClient = (m.fallback && m.requestedClientCode) ? m.requestedClientCode : (m.clientCode || '*');
            var inp = el('input', {
              class: 'input mono', type: 'text', value: shownClient,
              placeholder: '*', maxlength: 50, autocomplete: 'off'
            });
            if (m.fallback) {
              inp.readOnly = true;
              inp.title = '当前展示的是公共配置的副本，保存后会成为该调用方的专属配置';
            }
            inp.addEventListener('input', function () {
              state.current.clientCode = (inp.value || '').trim().toUpperCase() || '*';
              state.touched = true;
              syncDerived(validate(state.current));
            });
            inp.addEventListener('blur', function () {
              inp.value = state.current.clientCode || '*';
            });
            return inp;
          })(), { required: true, hint: "'*' 表示公共默认配置，所有调用方在无专属配置时都会用它" }),
          fieldWrap('方法名', textInput('methodName', {
            mono: true, placeholder: 'syncOrder', maxlength: 100, error: nameErr
          }), { required: true, error: nameErr, hint: '对外开放的逻辑方法名，也是 /api/execute/{methodName} 的路径段' })
        ]),
        el('div', { class: 'grid-2', style: 'margin-top:11px' }, [
          fieldWrap('过程名', textInput('procedureName', {
            mono: true, placeholder: 'SYNC_ORDER', maxlength: 100, error: procErr
          }), { required: true, error: procErr, hint: 'Oracle 侧过程名，通常大写' }),
          fieldWrap('说明', el('div', { style: 'font-size:11.5px;color:var(--faint);line-height:1.55;padding-top:6px' },
            ['同一方法名可在不同调用方下分别配置；调用时优先用专属配置，没有则回退到 *']))
        ]),
        el('div', { class: 'grid-2', style: 'margin-top:11px' }, [
          fieldWrap('Schema', textInput('schemaName', {
            mono: true, placeholder: 'DSIP', maxlength: 30,
            error: fieldError(check.errs, 'schemaName')
          }), { optional: true, hint: '留空则使用数据库连接用户' }),
          fieldWrap('包名', textInput('packageName', {
            mono: true, placeholder: 'PKG_ORDER', maxlength: 30,
            error: fieldError(check.errs, 'packageName')
          }), { optional: true, hint: '独立过程留空' })
        ]),
        el('div', { class: 'mode-panel', style: 'margin-top:11px' }, [
          fieldWrap('绑定模式', modeSelector(CONST.bindModes, m.bindMode, function (v) {
            state.current.bindMode = v;
            revalidateAndPatch();
          }, 'bind'), { hint: '决定参数从哪里来：驱动自动发现，还是完全按配置表声明' }),
          fieldWrap('结果模式', modeSelector(CONST.resultModes, m.resultMode, function (v) {
            state.current.resultMode = v;
            revalidateAndPatch();
          }, 'result'), { hint: '决定响应里返回什么：游标结果集、OUT 标量，还是什么都不返回' }),
          fieldWrap('事务模式', modeSelector(CONST.txModes, m.transactionMode, function (v) {
            state.current.transactionMode = v;
            revalidateAndPatch();
          }, 'tx'), { hint: '决定提交/回滚由过程负责，还是由网关（Spring）负责' })
        ]),
        el('div', { style: 'margin-top:11px' }, [
          fieldWrap('备注', (function () {
            var ta = el('textarea', {
              class: 'input' + (fieldError(check.errs, 'remark') ? ' invalid' : ''),
              placeholder: '这个方法的用途、调用注意事项…',
              maxlength: 500,
              rows: 2
            });
            ta.value = m.remark || '';
            ta.addEventListener('input', function () {
              state.current.remark = ta.value;
              onFieldEdited(ta, 'remark');
            });
            return ta;
          })(), { optional: true, error: fieldError(check.errs, 'remark') })
        ])
      ])
    ]);
  }

  function revalidateAndPatch() {
    syncDerived(validate(state.current));
  }

  // ------------------------------------------------------------------
  // 参数表
  // ------------------------------------------------------------------

  var dragIndex = null;

  function paramCountText() {
    var all = state.current ? state.current.params : [];
    var blank = all.filter(isBlankRow).length;
    return all.length + ' 个参数' + (blank ? '（含 ' + blank + ' 个空行，保存时忽略）' : '');
  }

  function updateParamMeta() {
    var countNode = $('#param-count');
    if (countNode) countNode.textContent = paramCountText();
    var badge = $('#param-blank-badge');
    if (badge) {
      var blank = state.current.params.filter(isBlankRow).length;
      badge.style.display = blank ? '' : 'none';
    }
  }

  function renderParamPanel(m, check) {
    var params = m.params;

    var rows = params.map(function (p, i) {
      return renderParamRow(p, i, check);
    });

    var table = el('table', { class: 'param-table' }, [
      el('thead', {}, [
        el('tr', {}, [
          el('th', { class: 'c-idx', text: '序' }),
          el('th', { text: '过程参数名' }),
          el('th', { text: '对外参数名' }),
          el('th', { class: 'c-dir', text: '方向' }),
          el('th', { text: '过程类型' }),
          el('th', { text: '对外类型' }),
          el('th', { class: 'c-pos', text: '位置' }),
          el('th', { class: 'c-req', text: '必填' }),
          el('th', { class: 'c-act' })
        ])
      ]),
      el('tbody', {}, rows.length ? rows : [
        el('tr', {}, [
          el('td', { colspan: 9 }, [
            el('div', { class: 'param-empty' }, [
              el('b', { text: '还没有参数定义' }),
              el('span', { text: m.bindMode === 'DECLARED' ? 'DECLARED 模式必须列全过程的全部参数。' : 'METADATA 模式下可留空，由驱动自动发现；填写则用于覆盖或校验。' })
            ])
          ])
        ])
      ])
    ]);

    var blankCount = params.filter(isBlankRow).length;
    var toolbar = el('div', { class: 'param-toolbar' }, [
      el('span', { class: 'panel-sub', id: 'param-count', text: paramCountText() }),
      el('span', { class: 'badge badge-warn', id: 'param-blank-badge', text: '待补全空行', style: blankCount ? '' : 'display:none' }),
      el('span', { style: 'margin-left:auto' }),
      el('button', { type: 'button', class: 'btn btn-sm', onclick: function () { addParam(); } }, [
        icon(ICON.plus, 13), '添加参数'
      ]),
      el('button', { type: 'button', class: 'btn btn-sm', onclick: numberPositions, title: '按当前顺序重排位置 1..n' }, [
        '重排位置'
      ])
    ]);

    return el('section', { class: 'panel', id: 'panel-params' }, [
      el('div', { class: 'panel-head' }, [
        el('div', { class: 'panel-title' }, [icon(ICON.rows), '参数定义']),
        el('span', { class: 'panel-sub', text: 'SP_PARAM_DEF' })
      ]),
      toolbar,
      el('div', { class: 'param-wrap' }, [table])
    ]);
  }

  function renderParamRow(p, i, check) {
    var nameErr = fieldError(check.errs, 'p' + i + '.name');
    var apiNameErr = fieldError(check.errs, 'p' + i + '.apiName');
    var typeErr = fieldError(check.errs, 'p' + i + '.type');
    var apiTypeErr = fieldError(check.errs, 'p' + i + '.apiType');
    var posErr = fieldError(check.errs, 'p' + i + '.pos');
    var dirErr = fieldError(check.errs, 'p' + i + '.dir');

    var nameCell = el('input', {
      type: 'text', value: p.paramName || '', placeholder: 'P_ORDER_ID',
      maxlength: 100, 'aria-label': '过程参数名',
      title: '存储过程的真实参数名，JDBC 绑定用，不在 API 上暴露',
      class: nameErr ? 'invalid' : ''
    });
    nameCell.addEventListener('input', function () {
      state.current.params[i].paramName = nameCell.value;
      state.current.params[i]._touched = true;
      onParamEdited(i, 'name', nameCell);
    });

    // 对外参数名：留空表示与过程参数名相同
    var apiNameCell = el('input', {
      type: 'text', value: p.apiName || '', placeholder: '与过程名相同',
      maxlength: 100, 'aria-label': '对外参数名',
      title: 'HTTP 请求/响应使用的字段名；留空表示与过程参数名相同',
      class: apiNameErr ? 'invalid' : ''
    });
    apiNameCell.addEventListener('input', function () {
      state.current.params[i].apiName = apiNameCell.value;
      state.current.params[i]._touched = true;
      onParamEdited(i, 'apiName', apiNameCell);
    });

    var dirSelect = el('select', { 'aria-label': '参数方向' });
    CONST.directions.forEach(function (d) {
      var o = el('option', { value: d, text: d });
      if (p.paramDirection === d) o.selected = true;
      dirSelect.appendChild(o);
    });
    dirSelect.addEventListener('change', function () {
      var v = dirSelect.value;
      state.current.params[i].paramDirection = v;
      if (v === 'OUT' && upper(state.current.params[i].sqlType) === 'CURSOR') {
        // 保持合法
      }
      if (v === 'OUT' && state.current.params[i].required) {
        state.current.params[i].required = false;
        var cb = $('#req-' + i);
        if (cb) cb.checked = false;
      }
      redrawParamsPreserving(i, 'dir');
    });

    var typeInput = el('input', {
      type: 'text', value: p.sqlType || '', placeholder: 'NUMBER',
      maxlength: 50, 'aria-label': '过程类型', list: 'sql-types',
      title: '存储过程参数类型，JDBC 声明用',
      class: typeErr ? 'invalid' : ''
    });
    typeInput.addEventListener('input', function () {
      state.current.params[i].sqlType = typeInput.value;
      state.current.params[i]._touched = true;
      onParamEdited(i, 'type', typeInput);
    });
    typeInput.addEventListener('change', function () {
      // 类型改为 CURSOR 时自动把方向切成 OUT
      if (upper(typeInput.value) === 'CURSOR' && state.current.params[i].paramDirection !== 'OUT') {
        state.current.params[i].paramDirection = 'OUT';
        state.current.params[i].required = false;
        redrawParamsPreserving(i, 'type');
      }
    });

    // 对外类型：留空表示与过程类型相同，仅用于请求值转换
    var apiTypeInput = el('input', {
      type: 'text', value: p.apiType || '', placeholder: '同过程类型',
      maxlength: 50, 'aria-label': '对外类型', list: 'sql-types',
      title: '对外声明的类型，仅用于请求值转换；留空表示与过程类型相同',
      class: apiTypeErr ? 'invalid' : ''
    });
    apiTypeInput.addEventListener('input', function () {
      state.current.params[i].apiType = apiTypeInput.value;
      state.current.params[i]._touched = true;
      onParamEdited(i, 'apiType', apiTypeInput);
    });

    var posInput = el('input', {
      type: 'number', value: p.position === null || p.position === undefined ? '' : p.position,
      min: 1, step: 1, 'aria-label': '位置', class: posErr ? 'invalid' : '',
      placeholder: String(i + 1), title: '留空则保存时按当前顺序自动编号'
    });
    posInput.addEventListener('input', function () {
      var v = posInput.value === '' ? null : Number(posInput.value);
      state.current.params[i].position = v;
      onParamEdited(i, 'pos', posInput);
    });

    var reqCb = el('input', { type: 'checkbox', id: 'req-' + i, 'aria-label': '必填' });
    reqCb.checked = !!p.required;
    reqCb.addEventListener('change', function () {
      state.current.params[i].required = reqCb.checked;
      syncDerived(validate(state.current));
    });

    var tr = el('tr', { dataset: { idx: String(i) } }, [
      el('td', { class: 'c-idx' }, [
        el('div', { style: 'display:flex;align-items:center;gap:2px' }, [
          (function () {
            var h = el('button', { type: 'button', class: 'handle', title: '拖动排序', 'aria-label': '拖动排序' });
            h.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M9 6h.01M15 6h.01M9 12h.01M15 12h.01M9 18h.01M15 18h.01"/></svg>';
            h.draggable = true;
            h.addEventListener('dragstart', function (e) {
              dragIndex = i;
              tr.classList.add('dragging');
              e.dataTransfer.effectAllowed = 'move';
              try { e.dataTransfer.setData('text/plain', String(i)); } catch (err) { }
            });
            h.addEventListener('dragend', function () {
              tr.classList.remove('dragging');
              document.querySelectorAll('.param-table tbody tr').forEach(function (r) { r.classList.remove('drop-before'); });
              dragIndex = null;
            });
            return h;
          })(),
          el('span', { text: String(i + 1) })
        ])
      ]),
      el('td', {}, [nameCell]),
      el('td', {}, [apiNameCell]),
      el('td', { class: 'c-dir' }, [
        (function () {
          var wrap = el('div', { class: 'select-cell', style: 'position:relative' }, [dirSelect]);
          return wrap;
        })()
      ]),
      el('td', {}, [typeInput]),
      el('td', {}, [apiTypeInput]),
      el('td', { class: 'c-pos' }, [posInput]),
      el('td', { class: 'c-req' }, [reqCb]),
      el('td', { class: 'c-act' }, [
        el('button', {
          type: 'button', class: 'handle', title: '删除此参数', 'aria-label': '删除第 ' + (i + 1) + ' 个参数',
          onclick: function () { removeParam(i); }
        }, [icon(ICON.trash, 12)])
      ])
    ]);

    tr.addEventListener('dragover', function (e) {
      if (dragIndex === null) return;
      e.preventDefault();
      e.dataTransfer.dropEffect = 'move';
      if (dragIndex !== i) tr.classList.add('drop-before');
    });
    tr.addEventListener('dragleave', function () { tr.classList.remove('drop-before'); });
    tr.addEventListener('drop', function (e) {
      e.preventDefault();
      tr.classList.remove('drop-before');
      if (dragIndex === null || dragIndex === i) return;
      moveParam(dragIndex, i);
      dragIndex = null;
    });

    return tr;
  }

  function onParamEdited(i, kind, input) {
    state.touched = true;
    var check = validate(state.current);
    var fieldMap = {
      name: '.name', apiName: '.apiName', type: '.type',
      apiType: '.apiType', pos: '.pos'
    };
    var field = 'p' + i + (fieldMap[kind] || '.pos');
    var msg = fieldError(check.errs, field);
    input.classList.toggle('invalid', !!msg);
    input.title = msg || '';

    // 名称重复会影响其他行，整表重绘太贵，这里只更新徽标与提示
    syncDerived(check);
    var issuesHost = $('#issues-host');
    if (issuesHost) {
      issuesHost.innerHTML = '';
      var list = renderIssueList(check);
      if (list) issuesHost.appendChild(list);
      issuesHost.hidden = !list;
    }
    // 重复名可能出现在别的行，给同行之外也标一下
    var tbody = document.querySelector('.param-table tbody');
    if (tbody && kind === 'name') {
      var dup = upper(input.value);
      Array.prototype.forEach.call(tbody.querySelectorAll('tr'), function (row, idx) {
        if (idx === i) return;
        var inp = row.querySelector('input[type="text"]');
        if (inp && dup && upper(inp.value) === dup) {
          inp.classList.add('invalid');
          inp.title = '参数名与第 ' + (i + 1) + ' 个参数重复';
        } else if (inp && inp.title.indexOf('重复') >= 0) {
          inp.classList.remove('invalid');
          inp.title = '';
        }
      });
    }
  }

  // 方向/类型联动后需要重绘该行（保留其它行 DOM 与焦点）
  function redrawParamsPreserving(focusIndex, kind) {
    var m = state.current;
    var check = validate(m);
    var tbody = document.querySelector('.param-table tbody');
    if (!tbody) { renderDetail(); return; }
    var row = tbody.querySelector('tr[data-idx="' + focusIndex + '"]');
    if (!row) { renderDetail(); return; }
    var fresh = renderParamRow(m.params[focusIndex], focusIndex, check);
    row.replaceWith(fresh);
    // 把焦点放到刚才操作的控件上
    // 用 aria-label 精确定位，避免参数表增列后索引错位
    var target;
    if (kind === 'dir') {
      target = fresh.querySelector('select');
    } else if (kind === 'type') {
      target = fresh.querySelector('input[aria-label="过程类型"]');
    } else if (kind === 'apiType') {
      target = fresh.querySelector('input[aria-label="对外类型"]');
    } else if (kind === 'apiName') {
      target = fresh.querySelector('input[aria-label="对外参数名"]');
    } else {
      target = fresh.querySelector('input[aria-label="过程参数名"]');
    }
    if (target) target.focus();
    syncDerived(check);
  }

  function addParam() {
    var params = state.current.params;
    params.push({
      paramName: '',
      apiName: '',
      paramDirection: 'IN',
      sqlType: '',
      apiType: '',
      position: null,
      required: true,
      _touched: false
    });
    renderDetail();
    // 滚到新行并聚焦
    var rows = document.querySelectorAll('.param-table tbody tr');
    var last = rows[rows.length - 1];
    if (last) {
      last.scrollIntoView({ block: 'nearest' });
      var inp = last.querySelector('input[type="text"]');
      if (inp) inp.focus();
    }
  }

  function removeParam(i) {
    state.current.params.splice(i, 1);
    renderDetail();
    var rows = document.querySelectorAll('.param-table tbody tr');
    var target = rows[Math.min(i, rows.length - 1)];
    if (target) {
      var btn = target.querySelector('.c-act .handle');
      if (btn) btn.focus();
    }
  }

  function moveParam(from, to) {
    var params = state.current.params;
    var item = params.splice(from, 1)[0];
    params.splice(to, 0, item);
    renderDetail();
    var row = document.querySelector('.param-table tbody tr[data-idx="' + to + '"]');
    if (row) row.querySelector('.handle').focus();
  }

  function numberPositions() {
    state.current.params.forEach(function (p, i) { p.position = i + 1; });
    renderDetail();
    toast('info', '已按当前顺序重排位置 1..' + state.current.params.length);
  }

  // ------------------------------------------------------------------
  // 元数据草稿
  // ------------------------------------------------------------------

  function renderDraftPanel(m) {
    var ownerInput = el('input', { class: 'input mono', type: 'text', placeholder: 'DSIP', 'aria-label': 'Owner' });
    ownerInput.value = (m.schemaName || '').toUpperCase();
    var pkgInput = el('input', { class: 'input mono', type: 'text', placeholder: 'PKG_ORDER（独立过程留空）', 'aria-label': '包名' });
    pkgInput.value = (m.packageName || '').toUpperCase();
    var procInput = el('input', { class: 'input mono', type: 'text', placeholder: 'SYNC_ORDER', 'aria-label': '过程名' });
    procInput.value = (m.procedureName || '').toUpperCase();

    var btn = el('button', { type: 'button', class: 'btn btn-sm', onclick: function () { pullDraft(ownerInput.value, pkgInput.value, procInput.value, btn); } }, [
      icon(ICON.db, 14), '从数据库读取参数'
    ]);

    return el('section', { class: 'panel' }, [
      el('div', { class: 'panel-head' }, [
        el('div', { class: 'panel-title' }, [icon(ICON.db), '从 Oracle 字典生成参数']),
        el('span', { class: 'panel-sub', text: 'ALL_ARGUMENTS' })
      ]),
      el('div', { class: 'panel-body' }, [
        el('div', { class: 'md-row' }, [
          fieldWrap('Owner', ownerInput),
          fieldWrap('包名', pkgInput),
          fieldWrap('过程名', procInput),
          el('div', { style: 'padding-bottom:1px' }, [btn])
        ]),
        el('div', { class: 'md-hint' }, [
          '读取 ALL_ARGUMENTS 生成草稿，会把 SYS_REFCURSOR 识别为 ', el('code', { text: 'CURSOR' }),
          '、IN/OUT 转成 INOUT。导入时会同时把上面的 Owner / 包名 / 过程名写入表单，',
          '同名参数保留你已填的对外名与对外类型，可撤销。'
        ])
      ])
    ]);
  }

  function pullDraft(owner, pkg, proc, btn) {
    var o = (owner || '').trim().toUpperCase();
    var p = (pkg || '').trim().toUpperCase();
    var pr = (proc || '').trim().toUpperCase();
    if (!o || !pr) { toast('err', '请至少填写 Owner 和过程名'); return; }

    var original = btn.innerHTML;
    btn.disabled = true;
    btn.textContent = '读取中…';

    var qs = '?owner=' + encodeURIComponent(o) + '&procedure=' + encodeURIComponent(pr) +
      (p ? '&packageName=' + encodeURIComponent(p) : '');

    request('/draft-params' + qs).then(function (data) {
      var draft = data.draft || [];
      if (!draft.length) {
        toast('err', '在 ALL_ARGUMENTS 中没有找到 ' + o + '.' + (p ? p + '.' : '') + pr + ' 的参数，请确认名称与权限');
        return;
      }
      var hasOverload = draft.some(function (d) { return d.overload && d.overload !== '0'; });
      var mapped = draft.map(function (d) {
        var dir = (d.paramDirection || 'IN').toUpperCase();
        if (dir === 'IN/OUT') dir = 'INOUT';
        return {
          paramName: d.paramName,
          apiName: '',
          paramDirection: dir,
          sqlType: (d.sqlType || 'VARCHAR2').toUpperCase(),
          apiType: '',
          position: d.position ? Number(d.position) : null,
          required: dir === 'IN'
        };
      }).filter(function (d) { return d.paramName && d.paramName.indexOf('$') !== 0; });

      applyDraft(mapped, hasOverload, { owner: o, packageName: p, procedureName: pr });
    }).catch(function (e) {
      toast('err', '读取失败：' + e.message);
    }).then(function () {
      btn.disabled = false;
      btn.innerHTML = original;
    });
  }

  function applyDraft(mapped, hasOverload, identity) {
    var before = clone(state.current);
    var ident = identity || {};

    // 与参数表既有行对齐：同名参数保留用户已填的 API 名/对外类型等，
    // 其余字段以数据库为准。这样"读取参数"不会覆盖手工补充的映射配置。
    var existing = (state.current.params || []).filter(function (p) { return !isBlankRow(p); });
    var byName = {};
    existing.forEach(function (p) {
      var k = (p.paramName || '').trim().toUpperCase();
      if (k) byName[k] = p;
    });

    var merged = mapped.map(function (d) {
      var k = (d.paramName || '').trim().toUpperCase();
      var prev = byName[k];
      if (!prev) return d;
      return {
        paramName: d.paramName,
        // 用户已在页面上填过的对外字段优先保留
        apiName: (prev.apiName || '').trim() || d.apiName,
        paramDirection: d.paramDirection,
        sqlType: d.sqlType,
        apiType: (prev.apiType || '').trim() || d.apiType,
        position: d.position === null || d.position === undefined ? prev.position : d.position,
        required: d.required,
        _touched: true
      };
    });

    // 数据库里没有、但页面上已存在的自定义行：默认保留在末尾，避免误删用户数据
    var mappedKeys = {};
    merged.forEach(function (d) { mappedKeys[(d.paramName || '').toUpperCase()] = true; });
    var extraRows = existing.filter(function (p) {
      return !mappedKeys[(p.paramName || '').trim().toUpperCase()];
    });

    var toApply = merged.concat(extraRows.map(function (p) {
      return {
        paramName: p.paramName, apiName: p.apiName || '', paramDirection: p.paramDirection,
        sqlType: p.sqlType, apiType: p.apiType || '',
        position: p.position, required: p.required, _touched: true
      };
    }));

    var detail = [];
    if (ident.owner) detail.push('Owner = ' + ident.owner);
    if (ident.packageName) detail.push('包名 = ' + ident.packageName);
    if (ident.procedureName) detail.push('过程名 = ' + ident.procedureName);
    if (extraRows.length) {
      detail.push('另有 ' + extraRows.length + ' 行数据库中没有，已保留在末尾（' +
        extraRows.map(function (p) { return p.paramName; }).join(', ') + '）');
    }

    var extra = [];
    if (hasOverload) {
      extra.push(el('div', { class: 'md-hint', style: 'margin-top:8px;color:var(--warn)' },
        '检测到 OVERLOAD：同一个包内存在重载过程，绑定模式必须为 DECLARED，否则驱动无法定位正确的签名。'));
    }

    confirmAction({
      title: '导入 ' + merged.length + ' 个参数',
      body: el('div', {}, [
        el('div', { text: '将用数据库定义刷新参数表：同名参数保留你已填的对外名/对外类型，' +
          'Owner/包名/过程名会一并写入表单。' }),
        detail.length ? el('div', { class: 'md-hint', style: 'margin-top:7px' },
          detail.map(function (t) { return el('div', { text: '· ' + t }); })) : null,
        el('div', { style: 'margin-top:9px;font-family:var(--mono);font-size:11.5px;line-height:1.8;color:var(--text)' },
          merged.map(function (d) {
            var prev = byName[(d.paramName || '').toUpperCase()];
            var kept = prev && (prev.apiName || '').trim() ? '  (保留对外名 ' + prev.apiName + ')' : '';
            return el('div', { text: d.paramName + '  ' + d.paramDirection + ' ' + d.sqlType +
              (d.position ? '  #' + d.position : '') + kept });
          }))
      ].concat(extra).filter(Boolean))
    }).then(function (ok) {
      if (!ok) return;
      state.current.params = toApply;
      // 需求：读取参数时同步写入 Owner / 包名 / 过程名
      if (ident.owner) state.current.schemaName = ident.owner;
      if (ident.packageName !== undefined) state.current.packageName = ident.packageName;
      if (ident.procedureName) state.current.procedureName = ident.procedureName;
      if (hasOverload) state.current.bindMode = 'DECLARED';
      renderDetail();
      toast('ok', '已导入 ' + merged.length + ' 个参数' +
        (extraRows.length ? '，保留 ' + extraRows.length + ' 行' : ''));
      // 允许撤销
      setTimeout(function () { offerUndo(before); }, 0);
    });
  }

  var undoStack = [];

  function offerUndo(snapshot) {
    undoStack.push(snapshot);
    var host = $('#toasts');
    var node = el('div', { class: 'toast info' }, [
      icon(ICON.info),
      el('div', { class: 'toast-msg' }, [
        '参数表已替换。',
        el('a', {
          href: '#', class: 'link', style: 'margin-left:4px',
          onclick: function (e) {
            e.preventDefault();
            var prev = undoStack.pop();
            if (!prev) return;
            state.current.params = prev.params;
            state.current.bindMode = prev.bindMode;
            // 导入时一并写入了 Owner/包名/过程名，撤销必须一并回滚
            state.current.schemaName = prev.schemaName;
            state.current.packageName = prev.packageName;
            state.current.procedureName = prev.procedureName;
            renderDetail();
            node.remove();
            toast('info', '已撤销');
          }
        }, '撤销')
      ])
    ]);
    host.appendChild(node);
    setTimeout(function () {
      node.style.transition = 'opacity .2s';
      node.style.opacity = '0';
      setTimeout(function () { node.remove(); }, 220);
    }, 9000);
  }

  // ------------------------------------------------------------------
  // 用户管理
  // ------------------------------------------------------------------

  function openUserAdmin() {
    var host = el('div', { class: 'user-admin' });
    var card = el('div', { class: 'preview-card', style: 'width:min(760px,100%)' }, [
      el('div', { class: 'preview-head' }, [
        el('div', { class: 'preview-title', text: '配置台用户' }),
        el('button', {
          type: 'button', class: 'btn btn-sm btn-icon btn-ghost', style: 'margin-left:auto',
          'aria-label': '关闭', title: '关闭', onclick: closeModal
        }, [icon(ICON.close, 14)])
      ]),
      el('div', { class: 'panel-body' }, [host]),
      el('div', { class: 'preview-foot' }, [
        el('span', { class: 'hint', text: '密码只保存不可逆哈希（PBKDF2），无法找回，只能重置' }),
        el('button', { type: 'button', class: 'btn btn-sm btn-primary', onclick: closeModal }, ['关闭'])
      ])
    ]);
    openModal(card);
    loadUserTable(host);
  }

  function loadUserTable(host) {
    host.innerHTML = '';
    host.appendChild(el('div', { class: 'md-hint', text: '加载中…' }));
    adminRequest('/users').then(function (rows) {
      host.innerHTML = '';
      var bar = el('div', { style: 'display:flex;justify-content:flex-end;margin-bottom:9px' }, [
        el('button', { type: 'button', class: 'btn btn-sm btn-primary', onclick: function () { createUser(host); } },
          [icon(ICON.plus, 13), '新建用户'])
      ]);
      host.appendChild(bar);

      var tbody = el('tbody', {}, (rows || []).map(function (u) {
        var enabled = String(u.ENABLED || 'N').toUpperCase() === 'Y';
        return el('tr', {}, [
          el('td', {}, [
            el('div', { class: 'mono', style: 'font-size:12px', text: u.USERNAME }),
            u.DISPLAY_NAME ? el('div', { style: 'font-size:11px;color:var(--faint)', text: u.DISPLAY_NAME }) : null
          ]),
          el('td', {}, [badge(enabled ? '启用' : '停用', enabled ? 'ok' : 'warn')]),
          el('td', { class: 'mono', style: 'font-size:11px;color:var(--muted)' }, [u.LAST_LOGIN_AT || '—']),
          el('td', { class: 'mono', style: 'font-size:11px;color:var(--muted)' }, [
            u.LOCKED_UNTIL ? ('锁定至 ' + u.LOCKED_UNTIL) : (Number(u.FAIL_COUNT) > 0 ? ('失败 ' + u.FAIL_COUNT + ' 次') : '—')
          ]),
          el('td', { style: 'text-align:right;white-space:nowrap' }, [
            el('button', {
              type: 'button', class: 'btn btn-sm btn-ghost', text: '改密',
              onclick: function () { resetUserPassword(host, u.USERNAME); }
            }),
            el('button', {
              type: 'button', class: 'btn btn-sm btn-ghost', text: enabled ? '停用' : '启用',
              onclick: function () { toggleUser(host, u.USERNAME, !enabled); }
            }),
            el('button', {
              type: 'button', class: 'btn btn-sm btn-ghost', style: 'color:var(--danger)', text: '删除',
              onclick: function () { deleteUser(host, u.USERNAME); }
            })
          ])
        ]);
      }));

      host.appendChild(el('table', { class: 'param-table', style: 'min-width:0' }, [
        el('thead', {}, [el('tr', {}, [
          el('th', { text: '用户' }),
          el('th', { style: 'width:70px', text: '状态' }),
          el('th', { style: 'width:130px', text: '最近登录' }),
          el('th', { style: 'width:130px', text: '登录失败' }),
          el('th', { style: 'width:190px', text: '' })
        ])]),
        tbody
      ]));
    }).catch(function (e) {
      host.innerHTML = '';
      host.appendChild(el('div', { class: 'md-hint', style: 'color:var(--danger)' },
        ['加载用户失败：' + e.message]));
    });
  }

  function badge(text, kind) {
    return el('span', { class: 'badge' + (kind === 'ok' ? ' badge-ok' : kind === 'warn' ? ' badge-warn' : ''), text: text });
  }

  function createUser(host) {
    var nameInput = el('input', { class: 'input mono', type: 'text', placeholder: 'app_admin', maxlength: 64 });
    var dispInput = el('input', { class: 'input', type: 'text', placeholder: '显示名（可选）', maxlength: 64 });
    var pwdInput = el('input', { class: 'input mono', type: 'password', placeholder: '至少 6 位', maxlength: 128 });
    var errLine = el('div', { class: 'field-err' });

    var card = el('div', { class: 'preview-card', style: 'width:min(440px,100%)' }, [
      el('div', { class: 'preview-head' }, [el('div', { class: 'preview-title', text: '新建用户' })]),
      el('div', { class: 'panel-body' }, [
        el('div', { class: 'field' }, [el('div', { class: 'field-label', text: '用户名' }), nameInput]),
        el('div', { class: 'field', style: 'margin-top:9px' }, [el('div', { class: 'field-label', text: '显示名' }), dispInput]),
        el('div', { class: 'field', style: 'margin-top:9px' }, [
          el('div', { class: 'field-label', text: '初始密码' }), pwdInput,
          el('div', { class: 'field-hint', text: '只允许字母、数字、下划线、点、连字符；长度 ≥ 6' }),
          errLine
        ])
      ]),
      el('div', { class: 'preview-foot' }, [
        el('span', { class: 'hint' }),
        el('button', { type: 'button', class: 'btn btn-sm', text: '取消', onclick: closeModal }),
        el('button', {
          type: 'button', class: 'btn btn-sm btn-primary', text: '创建',
          onclick: function () {
            var body = {
              username: (nameInput.value || '').trim(),
              displayName: (dispInput.value || '').trim() || null,
              password: pwdInput.value || ''
            };
            if (!/^[A-Za-z0-9_.-]+$/.test(body.username)) {
              errLine.textContent = '用户名只能包含字母、数字、下划线、点、连字符';
              errLine.classList.add('show');
              return;
            }
            if (body.password.length < 6) {
              errLine.textContent = '密码长度至少 6 位';
              errLine.classList.add('show');
              return;
            }
            adminRequest('/users', { method: 'POST', body: body }).then(function () {
              closeModal();
              toast('ok', '用户 ' + body.username.toUpperCase() + ' 已创建');
              loadUserTable(host);
            }).catch(function (e) {
              errLine.textContent = e.message;
              errLine.classList.add('show');
            });
          }
        })
      ])
    ]);
    openModal(card);
    setTimeout(function () { nameInput.focus(); }, 30);
  }

  function resetUserPassword(host, username) {
    askText({
      title: '重置 ' + username + ' 的密码',
      label: '新密码',
      placeholder: '至少 6 位',
      confirmText: '重置',
      hint: '重置后该用户现有登录会话会立即失效',
      validate: function (v) { return v.length < 6 ? '密码长度至少 6 位' : null; }
    }).then(function (pwd) {
      if (pwd == null) return;
      adminRequest('/users/' + encodeURIComponent(username) + '/password', {
        method: 'POST', body: { password: pwd }
      }).then(function () {
        toast('ok', '密码已重置');
        loadUserTable(host);
      }).catch(function (e) { toast('err', e.message); });
    });
  }

  function toggleUser(host, username, enabled) {
    confirmAction({
      title: (enabled ? '启用 ' : '停用 ') + username + '？',
      body: enabled ? '启用后该账号可重新登录配置台。' : '停用后该账号无法登录，现有会话会立即失效。',
      confirmText: enabled ? '启用' : '停用',
      danger: !enabled
    }).then(function (ok) {
      if (!ok) return;
      adminRequest('/users/' + encodeURIComponent(username) + '/enabled', {
        method: 'POST', body: { enabled: enabled }
      }).then(function () {
        toast('ok', enabled ? '已启用' : '已停用');
        loadUserTable(host);
      }).catch(function (e) { toast('err', e.message); });
    });
  }

  function deleteUser(host, username) {
    confirmAction({
      title: '删除用户 ' + username + '？',
      body: '删除后不可恢复。系统禁止删除最后一个启用状态的账号。',
      confirmText: '删除', danger: true
    }).then(function (ok) {
      if (!ok) return;
      adminRequest('/users/' + encodeURIComponent(username), { method: 'DELETE' })
        .then(function () {
          toast('ok', '用户已删除');
          loadUserTable(host);
        }).catch(function (e) { toast('err', e.message); });
    });
  }

  // ------------------------------------------------------------------
  // 校验问题列表 / 保存条
  // ------------------------------------------------------------------

  function renderIssueList(check) {
    var items = check.errs.map(function (e) {
      return el('li', { class: 'err' }, [icon(ICON.err, 14), el('span', { text: e.msg })]);
    }).concat(check.warns.map(function (w) {
      return el('li', {}, [icon(ICON.warn, 14), el('span', { text: w.msg })]);
    }));
    if (!items.length) return null;
    return el('ul', { class: 'issues' }, items);
  }

  function renderIssues(check) {
    return el('div', { id: 'issues-host', style: 'margin-bottom:14px' }, [
      renderIssueList(check) || ''
    ]);
  }

  function saveStateText(check, dirty) {
    if (state.mode === 'create' && !dirty) return '填写必填项后创建';
    if (dirty) {
      if (check.errs.length) {
        return state.touched ? '有 ' + check.errs.length + ' 项校验未通过' : '填写必填项后可保存';
      }
      return '有未保存的修改';
    }
    return '已是最新（与数据库一致）';
  }

  function renderSaveBar(check, shown) {
    var dirty = isDirty();
    var blocked = check.errs.length > 0;
    var visible = shown || check;

    var stateNode = el('div', { class: 'save-state ' + (dirty ? 'dirty' : (state.mode === 'edit' ? 'saved' : '')) });
    stateNode.appendChild(el('span', { class: 'dot' }));
    stateNode.appendChild(el('span', { text: saveStateText(check, dirty) }));

    var saveBtn = el('button', {
      type: 'button', class: 'btn btn-sm btn-primary', dataset: { act: 'save' },
      disabled: blocked || state.saving,
      onclick: saveCurrent
    }, [icon(ICON.save, 14), (state.current && state.current.creatingOverride) ? '保存为专属配置' : (state.mode === 'create' ? '创建方法' : '保存')]);

    var revertBtn = el('button', {
      type: 'button', class: 'btn btn-sm', dataset: { act: 'revert' },
      disabled: !dirty || state.saving,
      onclick: revert
    }, ['放弃修改']);

    var previewBtn = el('button', {
      type: 'button', class: 'btn btn-sm', dataset: { act: 'preview' }, disabled: blocked,
      title: '查看这次保存将执行的 SQL',
      onclick: showPreview
    }, [icon(ICON.code, 14), '预览 SQL']);

    var actions = el('div', { class: 'save-actions' });
    if (state.mode === 'create') {
      actions.appendChild(el('button', { type: 'button', class: 'btn btn-sm', onclick: cancelCreate }, ['取消']));
    }
    actions.appendChild(previewBtn);
    actions.appendChild(revertBtn);
    actions.appendChild(saveBtn);

    return el('div', { class: 'save-bar' }, [stateNode, actions]);
  }

  function updateSaveBar(check, shown) {
    var bar = $('.save-bar');
    if (!bar) return;
    var dirty = isDirty();
    var blocked = check.errs.length > 0;
    var visible = shown || check;

    var stateNode = bar.querySelector('.save-state');
    stateNode.className = 'save-state ' + (dirty ? 'dirty' : (state.mode === 'edit' ? 'saved' : ''));
    stateNode.querySelector('span:last-child').textContent = saveStateText(check, dirty);

    var saveBtn = bar.querySelector('[data-act="save"]');
    if (saveBtn) {
      saveBtn.disabled = blocked || state.saving;
      if (!state.saving) {
        saveBtn.textContent = '';
        saveBtn.appendChild(icon(ICON.save, 14));
        saveBtn.appendChild(document.createTextNode(
          state.current && state.current.creatingOverride ? '保存为专属配置'
            : (state.mode === 'create' ? '创建方法' : '保存')));
      }
    }
    var revertBtn = bar.querySelector('[data-act="revert"]');
    if (revertBtn) revertBtn.disabled = !dirty || state.saving;
    var previewBtn = bar.querySelector('[data-act="preview"]');
    if (previewBtn) previewBtn.disabled = blocked || state.saving;
  }

  // ------------------------------------------------------------------
  // SQL 预览
  // ------------------------------------------------------------------

  function toPayload(m) {
    return {
      clientCode: m.clientCode || '*',
      originalClientCode: m.originalClientCode || null,
      originalMethodName: state.mode === 'edit' ? (m.originalMethodName || null) : null,
      methodName: (m.methodName || '').trim(),
      schemaName: (m.schemaName || '').trim() || null,
      packageName: (m.packageName || '').trim() || null,
      procedureName: (m.procedureName || '').trim(),
      bindMode: m.bindMode,
      resultMode: m.resultMode,
      transactionMode: m.transactionMode,
      enabled: m.enabled,
      remark: (m.remark || '').trim() || null,
      params: m.params.filter(function (p) { return !isBlankRow(p); }).map(function (p) {
        return {
          paramName: (p.paramName || '').trim(),
          // 留空即不配置，交由服务端按"与过程名相同"处理
          apiName: (p.apiName || '').trim() || null,
          paramDirection: p.paramDirection,
          sqlType: (p.sqlType || '').trim(),
          apiType: (p.apiType || '').trim() || null,
          position: p.position === null || p.position === undefined || p.position === '' ? null : Number(p.position),
          required: !!p.required
        };
      })
    };
  }

  function showPreview() {
    var payload = toPayload(state.current);
    var box = $('#preview');
    var code = $('#preview-code');
    code.textContent = '生成中…';
    box.classList.add('open');
    $('#preview-title').textContent = '将要执行的 SQL';

    fetch(API + '/preview-sql', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload)
    }).then(function (r) {
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.text();
    }).then(function (txt) {
      code.textContent = txt;
    }).catch(function (e) {
      code.textContent = '-- 生成失败: ' + e.message;
    });
  }

  // ------------------------------------------------------------------
  // 操作：载入 / 保存 / 删除 / 复制 / 切换
  // ------------------------------------------------------------------

  function guardDirty(action) {
    if (!isDirty()) { action(); return; }
    confirmAction({
      title: '放弃未保存的修改？',
      body: '当前方法有未保存的修改，继续操作会丢失这些内容。',
      confirmText: '放弃并继续',
      danger: true
    }).then(function (ok) { if (ok) action(); });
  }

  /**
   * 打开列表项。
   * 继承行（inherited）按"当前筛选的调用方"打开，这样详情会返回 fallback=true，
   * 顶部才能提示"这是继承来的公共配置"。
   */
  function openItem(item) {
    var ref = item.inherited
      ? refOf({ clientCode: state.filter.client, methodName: item.methodName })
      : refOf(item);
    openMethod(ref);
  }

  function openMethod(ref) {
    if (state.mode === 'edit' && state.selected === ref && !isDirty()) return;
    guardDirty(function () { loadMethod(ref); });
  }

  function loadMethod(ref) {
    var host = $('#detail');
    host.innerHTML = '';
    host.appendChild(el('div', { class: 'loading' }, [el('div', { class: 'spin' }), '载入中…']));

    var parts = String(ref).split(REF_SEP);
    var client = parts.length > 1 ? parts[0] : '*';
    var name = parts.length > 1 ? parts.slice(1).join(REF_SEP) : String(ref);

    request('/methods/' + encodeURIComponent(name) + '?clientCode=' + encodeURIComponent(client)).then(function (data) {
      state.current = normalizeMethod(data, false);
      state.snapshot = clone(state.current);
      state.mode = 'edit';
      state.selected = refOf({
        clientCode: state.current.clientCode,
        methodName: state.current.methodName
      });
      state.touched = false;
      renderDetail();
      renderList();
    }).catch(function (e) {
      host.innerHTML = '';
      host.appendChild(el('div', { class: 'empty' }, [
        el('div', { class: 'empty-art' }, [icon(ICON.err)]),
        el('h3', { text: '载入失败' }),
        el('p', { text: e.message }),
        el('div', { class: 'empty-actions' }, [
          el('button', { type: 'button', class: 'btn btn-sm', text: '重试', onclick: function () { loadMethod(ref); } })
        ])
      ]));
    });
  }

  function startCreate() {
    guardDirty(function () {
      state.current = normalizeMethod({
        methodName: '', schemaName: '', packageName: '', procedureName: '',
        bindMode: 'METADATA', resultMode: 'CURSOR', transactionMode: 'NONE',
        enabled: true, remark: '', params: []
      }, true);
      state.mode = 'create';
      state.selected = null;
      state.touched = false;
      // 以空白模板为基线，只有真正输入过才算"有未保存修改"
      state.snapshot = clone(state.current);
      renderDetail();
      renderList();
      var inp = $('.d-head input');
      if (inp) inp.focus();
    });
  }

  function cancelCreate() {
    if (isDirty()) {
      confirmAction({ title: '放弃新建？', body: '尚未保存的新方法将被丢弃。', confirmText: '丢弃', danger: true })
        .then(function (ok) { if (ok) resetToIdle(); });
    } else {
      resetToIdle();
    }
  }

  function resetToIdle() {
    state.current = null;
    state.snapshot = null;
    state.mode = 'idle';
    state.selected = null;
    renderDetail();
    renderList();
    if (state.list.items.length === 0) loadList();
  }

  function revert() {
    if (!state.snapshot) return;
    confirmAction({ title: '放弃修改？', body: '将恢复到上次从数据库读取的内容。', confirmText: '放弃修改', danger: true })
      .then(function (ok) {
        if (!ok) return;
        state.current = clone(state.snapshot);
        renderDetail();
        toast('info', '已恢复到载入时的配置');
      });
  }

  function saveCurrent() {
    var check = validate(state.current);
    if (check.errs.length) {
      state.touched = true;
      renderDetail();
      toast('err', '还有 ' + check.errs.length + ' 项校验未通过');
      return;
    }
    if (state.saving) return;
    state.saving = true;
    updateSaveBar(check);
    var saveBtn = $('.save-bar [data-act="save"]');
    if (saveBtn) { saveBtn.disabled = true; saveBtn.textContent = '保存中…'; }

    var payload = toPayload(state.current);
    var isCreate = state.mode === 'create' || !!state.current.creatingOverride;
    var origClient = state.current.originalClientCode || state.current.clientCode || '*';
    var path = isCreate
      ? '/methods'
      : '/methods/' + encodeURIComponent(state.current.originalMethodName || state.current.methodName)
        + '?clientCode=' + encodeURIComponent(origClient);
    var method = isCreate ? 'POST' : 'PUT';

    request(path, { method: method, body: payload }).then(function (data) {
      state.current = normalizeMethod(data, false);
      state.snapshot = clone(state.current);
      state.mode = 'edit';
      state.selected = refOf({ clientCode: data.clientCode, methodName: data.methodName });
      state.saving = false;
      state.touched = false;
      renderDetail();
      toast('ok', isCreate ? '已创建并刷新网关缓存' : '已保存并刷新网关缓存');
      loadList(true);
      loadStats();
      loadClients();
    }).catch(function (e) {
      state.saving = false;
      updateSaveBar(validate(state.current));
      toast('err', '保存失败：' + e.message);
      renderDetail();
    });
  }

  function deleteCurrent() {
    var name = state.current.originalMethodName || state.current.methodName;
    var client = state.current.originalClientCode || state.current.clientCode || '*';
    confirmAction({
      title: '删除方法配置',
      body: el('div', {}, [
        '将删除 ', el('b', { style: 'font-family:var(--mono)', text: client + '.' + name }),
        ' 及其全部参数定义（SP_METHOD_CONFIG + SP_PARAM_DEF），并清理网关缓存。此操作不可撤销。',
        el('div', { style: 'margin-top:9px;font-size:12px;color:var(--warn)' }, '如果只是希望临时下线，建议改用「停用」。')
      ]),
      confirmText: '删除',
      danger: true
    }).then(function (ok) {
      if (!ok) return;
      request('/methods/' + encodeURIComponent(name) + '?clientCode=' + encodeURIComponent(client),
        { method: 'DELETE' }).then(function () {
        toast('ok', '已删除 ' + client + '.' + name);
        resetToIdle();
        loadList(true);
        loadStats();
        loadClients();
      }).catch(function (e) { toast('err', '删除失败：' + e.message); });
    });
  }

  function copyCurrent() {
    var base = state.current.methodName;
    var srcClient = state.current.clientCode || '*';
    var isDefault = isDefaultClient(srcClient);

    var clientInput = el('input', { class: 'input mono', type: 'text', placeholder: 'APP_A', 'aria-label': '目标调用方' });
    clientInput.value = isDefault ? '' : srcClient;
    // 备注：el() 的属性处理会把非字符串值走 setAttribute（true -> ""），
    // 这里统一成字符串，避免出现 "NaN" 之类的占位文本
    var clientHintText = isDefault
      ? '从公共配置复制出一份专属覆盖，例如填 APP_A。留空则与源调用方相同（即 *）。'
      : '留空则与源调用方相同（即 ' + srcClient + '）。';
    var nameInput = el('input', { class: 'input mono', type: 'text', 'aria-label': '新方法名' });
    nameInput.value = base;
    var errLine = el('div', { class: 'field-err' });

    var body = el('div', { class: 'panel-body' }, [
      el('div', { class: 'field' }, [
        el('div', { class: 'field-label' }, [el('span', { text: '目标调用方' }), el('span', { class: 'req', text: '*' })]),
        clientInput,
        el('div', { class: 'field-hint', text: clientHintText })
      ]),
      el('div', { class: 'field', style: 'margin-top:10px' }, [
        el('div', { class: 'field-label' }, [el('span', { text: '方法名' }), el('span', { class: 'req', text: '*' })]),
        nameInput,
        el('div', { class: 'field-hint', text: '同名即覆盖该调用方的接口；改成新名字则新增一个方法。' })
      ]),
      errLine
    ]);

    var okBtn = el('button', { type: 'button', class: 'btn btn-sm btn-primary', text: '复制' });
    var cancelBtn = el('button', { type: 'button', class: 'btn btn-sm', text: '取消' });
    var card = el('div', { class: 'preview-card', style: 'width:min(460px,100%)' }, [
      el('div', { class: 'preview-head' }, [el('div', { class: 'preview-title', text: '复制配置' })]),
      body,
      el('div', { class: 'preview-foot' }, [el('span', { class: 'hint' }), cancelBtn, okBtn])
    ]);
    openModal(card);
    setTimeout(function () { clientInput.focus(); }, 20);

    function fail(msg) {
      errLine.textContent = msg;
      errLine.classList.add('show');
    }

    function submit() {
      errLine.classList.remove('show');
      var targetClient = (clientInput.value || '').trim().toUpperCase() || srcClient;
      var newName = (nameInput.value || '').trim();
      if (!newName) return fail('方法名不能为空');
      if (!METHOD_NAME_RE.test(newName) || newName === '*') return fail('只能包含字母、数字、下划线、点和连字符');
      if (targetClient === srcClient && newName === base) {
        return fail('目标调用方与方法名都与源配置相同，无需复制');
      }
      closeModal();
      request('/methods/' + encodeURIComponent(base) + '/copy?clientCode=' + encodeURIComponent(srcClient), {
        method: 'POST', body: { newMethodName: newName, targetClientCode: targetClient }
      }).then(function (data) {
        toast('ok', '已复制为 ' + labelOf(data));
        loadStats();
        loadList(true).then(function () { loadMethod(refOf(data)); });
      }).catch(function (e) { toast('err', '复制失败：' + e.message); });
    }

    okBtn.addEventListener('click', submit);
    cancelBtn.addEventListener('click', closeModal);
    nameInput.addEventListener('keydown', function (e) { if (e.key === 'Enter') submit(); });
  }

  function refreshCache() {
    var name = state.current.originalMethodName || state.current.methodName;
    request('/methods/' + encodeURIComponent(name) + '/refresh', { method: 'POST' })
      .then(function () { toast('ok', '已刷新 ' + name + ' 的执行计划缓存'); })
      .catch(function (e) { toast('err', '刷新失败：' + e.message); });
  }

  function toggleFromList(item) {
    if (item.inherited) {
      toast('info', '继承自公共配置，请切换到「* 公共配置」后再启停');
      return;
    }
    request('/methods/' + encodeURIComponent(item.methodName) + '/toggle?clientCode=' + encodeURIComponent(item.clientCode || '*'), {
      method: 'POST', body: { enabled: !item.enabled }
    }).then(function (data) {
      toast('ok', data.enabled ? '已启用 ' + data.methodName : '已停用 ' + data.methodName);
      if (state.mode === 'edit' && state.selected === refOf(data) && !isDirty()) {
        state.current = normalizeMethod(data, false);
        state.snapshot = clone(state.current);
        renderDetail();
      }
      loadList(true);
      loadStats();
    }).catch(function (e) { toast('err', e.message); });
  }
  // ------------------------------------------------------------------
  // 列表 / 统计加载
  // ------------------------------------------------------------------

  function loadList(silent) {
    var q = [];
    if (state.filter.keyword) q.push('keyword=' + encodeURIComponent(state.filter.keyword));
    if (state.filter.enabled !== 'all') q.push('enabled=' + (state.filter.enabled === 'on'));
    if (state.filter.client !== 'all') {
      q.push('clientCode=' + encodeURIComponent(state.filter.client));
      // 选定调用方时，展示"实际生效"的配置（含继承公共配置的部分）
      q.push('effective=true');
    }
    q.push('page=' + state.list.page);
    q.push('size=' + state.list.size);

    return request('/methods?' + q.join('&')).then(function (data) {
      state.list = data;
      if (data.totalPages > 0 && data.page > data.totalPages) {
        state.list.page = data.totalPages;
        return loadList(silent);
      }
      renderList();
      if (!silent && state.mode === 'idle' && data.items.length) {
        // 首次进入自动打开第一个，减少一次点击；继承行必须带当前筛选的调用方
        loadMethod(refForItem(data.items[0]));
      }
    }).catch(function (e) {
      var host = $('#method-list');
      host.innerHTML = '';
      host.appendChild(el('div', { class: 'empty' }, [
        el('div', { class: 'empty-art' }, [icon(ICON.err)]),
        el('h3', { text: '无法加载列表' }),
        el('p', { text: e.message }),
        el('div', { class: 'empty-actions' }, [
          el('button', { type: 'button', class: 'btn btn-sm', text: '重试', onclick: function () { loadList(); } })
        ])
      ]));
    });
  }

  function loadClients() {
    return request('/clients').then(function (list) {
      state.clients = list || [];
      renderClientFilter();
    }).catch(function () { /* 忽略 */ });
  }

  function renderClientFilter() {
    var host = $('#client-filter');
    if (!host) return;

    // 当前筛选值可能已失效（例如该调用方的配置被删除，或只是回退到公共配置），
    // 此时必须回落到"全部"，否则 select 会渲染成空白框。
    var known = state.clients.slice();
    if (state.filter.client !== 'all' && known.indexOf(state.filter.client) === -1) {
      state.filter.client = 'all';
    }

    host.innerHTML = '';
    host.appendChild(el('option', { value: 'all', text: '全部调用方' }));
    known.forEach(function (c) {
      host.appendChild(el('option', {
        value: c,
        text: c === '*' ? '* 公共配置' : c
      }));
    });
    host.value = state.filter.client;
  }

  function loadStats() {
    var q = (state.filter.client && state.filter.client !== 'all')
      ? '?clientCode=' + encodeURIComponent(state.filter.client) : '';
    return request('/stats' + q).then(function (data) {
      state.stats = data;
      $('#cnt-all').textContent = data.methods;
      $('#cnt-on').textContent = data.enabled;
      $('#cnt-off').textContent = data.disabled;
    }).catch(function () { /* 统计失败不影响主流程 */ });
  }

  // ------------------------------------------------------------------
  // 导出
  // ------------------------------------------------------------------

  function exportAll() {
    triggerDownload(API + '/export-sql');
  }

  function triggerDownload(url) {
    var a = document.createElement('a');
    a.href = url;
    a.download = 'sp-config.sql';
    document.body.appendChild(a);
    a.click();
    a.remove();
    toast('ok', '已开始下载配置脚本');
  }

  // ------------------------------------------------------------------
  // 主题
  // ------------------------------------------------------------------

  function initTheme() {
    var saved = null;
    try { saved = window.localStorage.getItem('spgw-admin-theme'); } catch (e) { }
    var prefersDark = window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches;
    var theme = saved || (prefersDark ? 'dark' : 'light');
    document.documentElement.setAttribute('data-theme', theme);
  }

  function toggleTheme() {
    var now = document.documentElement.getAttribute('data-theme') === 'dark' ? 'light' : 'dark';
    document.documentElement.setAttribute('data-theme', now);
    try { window.localStorage.setItem('spgw-admin-theme', now); } catch (e) { }
  }

  // ------------------------------------------------------------------
  // 事件绑定 / 启动
  // ------------------------------------------------------------------

  function bindEvents() {
    $('#search').addEventListener('input', debounce(function (e) {
      state.filter.keyword = e.target.value.trim();
      state.list.page = 1;
      loadList(true);
    }, 260));

    document.querySelectorAll('.chip[data-filter]').forEach(function (chip) {
      chip.addEventListener('click', function () {
        document.querySelectorAll('.chip[data-filter]').forEach(function (c) {
          c.setAttribute('aria-pressed', c === chip ? 'true' : 'false');
        });
        state.filter.enabled = chip.dataset.filter;
        state.list.page = 1;
        loadList(true);
      });
    });

    var cf = $('#client-filter');
    if (cf) {
      cf.addEventListener('change', function () {
        state.filter.client = cf.value;
        state.list.page = 1;
        loadList(true);
        loadStats();
      });
    }

    $('#btn-new').addEventListener('click', startCreate);
    $('#btn-theme').addEventListener('click', toggleTheme);
    $('#btn-export').addEventListener('click', exportAll);
    $('#btn-users').addEventListener('click', openUserAdmin);
    $('#btn-logout').addEventListener('click', function () {
      confirmAction({
        title: '退出登录？',
        body: '退出后需要重新输入用户名和密码才能进入配置台。',
        confirmText: '退出'
      }).then(function (ok) {
        if (!ok) return;
        fetch('/api/admin/auth/logout', { method: 'POST', credentials: 'same-origin' })
          .finally(function () { window.location.replace('/admin/login.html'); });
      });
    });
    // 顶栏显示当前用户
    fetch('/api/admin/auth/me', { credentials: 'same-origin' })
      .then(function (r) { return r.ok ? r.json() : null; })
      .then(function (p) {
        if (p && p.data) {
          var node = $('#top-user');
          if (node) node.textContent = p.data.displayName || p.data.username || '';
        }
      })
      .catch(function () { /* 未登录时拦截器已处理 */ });
    $('#btn-refresh').addEventListener('click', function () {
      loadStats();
      loadList(true).then(function () { toast('info', '列表已刷新'); });
    });

    $('#preview-close').addEventListener('click', function () { $('#preview').classList.remove('open'); });
    $('#preview-ok').addEventListener('click', function () { $('#preview').classList.remove('open'); });
    $('#preview').addEventListener('mousedown', function (e) {
      if (e.target === $('#preview')) $('#preview').classList.remove('open');
    });
    $('#preview-copy').addEventListener('click', function () {
      var txt = $('#preview-code').textContent || '';
      if (!txt) return;
      if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(txt).then(function () { toast('ok', 'SQL 已复制到剪贴板'); },
          function () { fallbackCopy(txt); });
      } else {
        fallbackCopy(txt);
      }
    });

    document.addEventListener('keydown', function (e) {
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 's') {
        e.preventDefault();
        if (state.mode !== 'idle') saveCurrent();
      }
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        $('#search').focus();
        $('#search').select();
      }
    });

    window.addEventListener('beforeunload', function (e) {
      if (isDirty()) {
        e.preventDefault();
        e.returnValue = '';
      }
    });
  }

  function fallbackCopy(txt) {
    var ta = document.createElement('textarea');
    ta.value = txt;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    try {
      document.execCommand('copy');
      toast('ok', 'SQL 已复制到剪贴板');
    } catch (err) {
      toast('err', '复制失败，请手动选择文本');
    }
    ta.remove();
  }

  function boot() {
    initTheme();
    bindEvents();
    loadStats();
    loadClients();
    loadList();
    $("#preview").addEventListener("keydown", function (e) {
      if (e.key === 'Escape') $("#preview").classList.remove('open');
    });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();
