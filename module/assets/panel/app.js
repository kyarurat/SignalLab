'use strict';
(() => {
  const $ = id => document.getElementById(id);
  const channels = [
    {
      id: 'gps', title: '卫星定位', action: '定位参数',
      description: '适用于 GPS、网络与融合定位。卫星上限只减少可见数量，填 0 不限制。',
      fields: [
        ['fallback','无定位时使用模拟位置','boolean'],
        ['lat','纬度 °',-90,90], ['lon','经度 °',-180,180],
        ['accuracy','精度 (m)',0.1,10000], ['satelliteLimit','卫星上限',0,128,true]
      ]
    }, {
      id: 'wifi', title: 'WLAN', action: '热点参数',
      description: '替换连接信息，将非空扫描列表改成一个测试热点。信号强度请填负整数。',
      fields: [['ssid','网络名称 SSID','name'],['bssid','热点地址 BSSID','mac'],['rssi','信号强度 (dBm)',-127,-1,true]]
    }, {
      id: 'ble', title: '蓝牙 BLE', action: '设备参数',
      description: '为现有 BLE 广播统一返回以下名称、地址和信号强度。不会主动生成广播。',
      fields: [['name','设备名称','name'],['address','设备地址','mac'],['rssi','信号强度 (dBm)',-127,-1,true]]
    }
  ];

  const picker = $('picker'), confirm = $('confirm'), envPanel = $('environments');
  const scopeHint = $('scope-text').textContent;
  let state, editingBase, busy = false, connected = false, pulling = false;
  let timer, toastTimer, generation = 0, apps = [];
  const shared = () => state?.scopeMode === true;
  // An unconfirmed list (even a nonempty one from a previous poll) cannot authorize an app.
  const waitingForScope = (data = state) => data?.scopeMode === true &&
    (data.scopePhase === 'connecting' || data.scopePhase === 'offline');
  const scopePackages = data => !waitingForScope(data) && Array.isArray(data?.scopePackages) ? data.scopePackages : [];
  const profiles = (data = state) => data?.scopeMode === true && typeof data.profile?.editPkg === 'string';
  const editing = (data = state) => profiles(data) ? data.profile.editPkg : '';
  const bindings = () => profiles() ? state.profile.bindings || [] : [];
  const unavailable = () => !!editing() && !scopePackages(state).includes(editing());
  const channelLocked = ch => unavailable() || (!!editing() && ch.id !== 'gps');
  const paused = () => shared() && !state.scopePhase && !!state.scopeError && !scopePackages(state).length;
  const canObserve = () => !!state.pkg && (!shared() || scopePackages(state).includes(state.pkg));
  function scopeSummary() {
    if (waitingForScope()) return state.scopePhase === 'connecting' ? '正在连接 LSPosed…' : '作用域 · 等待重连';
    const online = state.scopeOnline || 0;
    const counts = (state.scopeCount ?? scopePackages(state).length) + ' 个应用 · ' + online + ' 个在线';
    // The online acknowledgement count is separate from the startup copy in LSPosed.
    const acknowledgements = Number.isInteger(state.scopeSynced) && (online || !state.scopePhase) ?
      ' · ' + state.scopeSynced + ' 个已同步' : '';
    return (profiles() ? '作用域' : '作用域共享') + (paused() ? ' · 暂停分发' : '') + ' · ' + counts + acknowledgements;
  }
  function scopeMessage(sharedHint) {
    if (!shared()) return state.online ? '已连接目标进程。信号通道显示应用最近读取的原始值和返回值。' : scopeHint;
    if (waitingForScope()) return state.scopePhase === 'connecting' ?
      '正在读取作用域，连接后会自动更新。' : '应用可能仍在使用上次同步的配置。新设置将在重连后同步。';
    if (paused()) return '仍可编辑共享配置。服务恢复后请刷新作用域，再查看应用读数。';
    if (!scopePackages(state).length) return '暂无可查看的应用。请在 LSPosed 中勾选应用，再点「刷新作用域」。当前配置会保留。';
    switch (state.scopeCache) {
      case 'ready': return '启动配置已同步。下次可直接打开测试应用，无需先开信号台。';
      case 'pending': return '正在同步启动配置，请稍候再关闭信号台。';
      case 'unsupported': return '当前框架不支持启动配置，测试时请保持信号台运行。';
      case 'failed': return '启动配置未同步。请点「刷新作用域」重试。';
      default: return sharedHint;
    }
  }
  const make = (tag, className, text = '') => {
    const el = document.createElement(tag);
    el.className = className;
    el.textContent = text;
    return el;
  };
  const show = (element,text) => {
    if (element.textContent !== text) element.textContent = text;
  };
  const notify = (message) => {
    clearTimeout(toastTimer);
    $('toast').textContent = message;
    $('toast').hidden = false;
    toastTimer = setTimeout(() => { $('toast').hidden = true; },4000);
  };
  function brief(ms) {
    if (!Number.isFinite(ms) || ms < 0) return '';
    if (ms < 2000) return '刚刚';
    if (ms < 60000) return Math.floor(ms/1000) + ' 秒前';
    if (ms < 3600000) return Math.floor(ms/60000) + ' 分钟前';
    return Math.floor(ms/3600000) + ' 小时前';
  }

  async function request(message) {
    const body = JSON.stringify(message);
    let data;
    if (typeof window.Signal !== 'undefined') {
      data = JSON.parse(window.Signal.request(body));
    } else {
      const controller = new AbortController();
      const timeout = setTimeout(() => controller.abort(),9000);
      try {
        const response = await fetch('/api',{
          method:'POST', body, signal:controller.signal, cache:'no-store',
          headers:{'Content-Type':'application/json','X-Signal-Lab':'1'}
        });
        data = await response.json();
        if (!response.ok && !data.error) throw new Error('请求失败 ' + response.status);
      } catch (error) {
        throw new Error(error.name === 'AbortError' ? '连接超时，请检查 ADB' :
          error instanceof TypeError ? '无法连接本地服务，请检查 ADB' : error.message);
      } finally { clearTimeout(timeout); }
    }
    if (!data || data.error) throw new Error(data?.error || '模块未返回数据');
    return data;
  }

  function expand(ch, open) {
    ch.editor.hidden = !open;
    ch.more.setAttribute('aria-expanded', String(open));
    show(ch.more.querySelector('span'), open ? '收起参数' : (channelLocked(ch) ? '查看' : '编辑') + ch.action);
  }

  const motionNames = {fixed:'固定位置',offset:'随机偏移',drift:'平滑漂移'};
  const motionDefaults = {mode:'fixed',radius:5,intervalMs:1000,periodMs:10000,focus:2};
  const supportsMotion = () => state?.motionVersion === 1;
  // Only editable parameters belong in a draft. Live samples and the controller's
  // trajectory state must never be copied into a new profile or saved snapshot.
  function motionEditor(parent, prefix, snapshot) {
    const box = make('div','motion-editor');
    box.id = prefix;
    box.hidden = true;
    const title = make('div','motion-title','定位模式');
    const tabs = make('div','motion-tabs');
    tabs.setAttribute('role','group');
    tabs.setAttribute('aria-label',snapshot ? '快照定位模式' : '定位模式');
    const help = make('p','motion-help');
    const options = make('div','motion-options');
    const advanced = make('details','motion-advanced');
    const times = make('div','motion-times');
    const focusLabel = make('label','field','中心点聚集程度');
    const controls = [], fields = [], modes = {}, presets = [];
    let mode, saved;
    function control(tag,id,text) {
      const el = make(tag,'',text);
      el.id = prefix + '-' + id;
      el.disabled = true;
      el.autocomplete = 'off';
      if (tag === 'button') el.type = 'button';
      controls.push(el);
      return el;
    }
    function numeric(row,key,caption,min,max,scale) {
      const label = make('label','field',caption);
      const input = control('input',key);
      input.type = 'number';
      input.inputMode = 'decimal';
      input.min = min;
      input.max = max;
      input.step = scale === 1000 ? '0.001' : 'any';
      const error = make('span','error');
      error.id = input.id + '-error';
      input.setAttribute('aria-describedby',error.id);
      label.append(input,error);
      row.append(label);
      fields.push({key,input,error,min,max,scale});
      input.oninput = change;
      return input;
    }
    for (const [key,name] of Object.entries(motionNames)) {
      const button = control('button',key,name);
      button.onclick = () => { mode = key; change(); };
      tabs.append(button);
      modes[key] = button;
    }
    const radiusRow = make('div','motion-radius');
    const radius = numeric(radiusRow,'radius','半径 (m)',0.1,1000,1);
    const slider = control('input','slider');
    slider.type = 'range';
    // Logarithmic travel leaves room for both sub-metre and 1000 m tests.
    slider.min = -100;
    slider.max = 300;
    slider.step = 1;
    slider.setAttribute('aria-label','调整偏移半径，单位米');
    slider.oninput = () => {
      radius.value = Number((10 ** (slider.valueAsNumber / 100)).toPrecision(2));
      change();
    };
    radiusRow.append(slider);
    const chips = make('div','motion-presets');
    for (const value of [1,3,5,10]) {
      const button = control('button','radius-' + value,value + ' m');
      button.onclick = () => { radius.value = value; change(); };
      chips.append(button);
      presets.push([value,button]);
    }
    const custom = control('button','custom','自定义');
    custom.onclick = () => { radius.focus(); radius.select(); };
    chips.append(custom);
    numeric(times,'intervalMs','更新间隔 (秒)',0.5,60,1000);
    numeric(times,'periodMs','目标切换 (秒)',2,120,1000);
    const focus = control('select','focus');
    for (const [index,name] of ['均匀','轻度','中等','高度'].entries()) {
      const option = make('option','',name);
      option.value = index;
      focus.append(option);
    }
    focus.onchange = change;
    focusLabel.append(focus);
    advanced.append(make('summary','','高级设置'),times,focusLabel);
    options.append(radiusRow,chips,advanced);
    box.append(title,tabs,help,options);
    parent.append(box);

    function values(check = false) {
      const result = {mode};
      let invalid;
      for (const {key,input,error,min,max,scale} of fields) {
        const active = mode === 'drift' || (mode === 'offset' && key === 'radius');
        const n = input.valueAsNumber;
        const valid = Number.isFinite(n) && n >= min && n <= max;
        const message = !active ? '' : !valid ? '请填 ' + min + ' 至 ' + max :
          scale === 1000 && Math.round(n * scale) / scale !== n ? '最多保留三位小数' : '';
        if (check) {
          show(error,message);
          input.setAttribute('aria-invalid',String(!!message));
        }
        if (message && !invalid) invalid = input;
        result[key] = active ? (scale === 1000 ? Math.round(n * scale) : n) : saved[key];
      }
      result.focus = mode === 'fixed' ? saved.focus : Number(focus.value);
      return {result,invalid};
    }
    function paint() {
      for (const key of Object.keys(modes)) modes[key].setAttribute('aria-pressed',String(key === mode));
      options.hidden = mode === 'fixed';
      times.hidden = mode !== 'drift';
      const center = snapshot ? '快照坐标' : '上方坐标';
      show(help,mode === 'fixed' ? '始终使用' + center + '。' : mode === 'offset' ?
        '每次启用时在圆内随机选一个点，随后保持不变。' :
        '以' + center + '为圆心，在设定范围内平滑移动。');
      const r = radius.valueAsNumber;
      for (const [value,button] of presets) button.setAttribute('aria-pressed',String(value === r));
      const valid = r >= 0.1 && r <= 1000;
      if (valid) {
        slider.value = Math.round(Math.log10(r) * 100);
        slider.setAttribute('aria-valuetext',r + ' 米');
      }
      if (snapshot) show($('snapshot-motion-summary'),'快照定位 · ' + motionNames[mode] +
        (mode === 'fixed' ? '' : valid ? ' · ' + r + ' m' : ' · 请检查半径'));
      values(true);
    }
    function change() {
      paint();
      if (!snapshot) updateDraft();
    }
    return {
      reset(config) {
        saved = {...motionDefaults,...config};
        mode = saved.mode;
        for (const {input,key,scale} of fields) input.value = saved[key] / scale;
        focus.value = saved.focus;
        paint();
      },
      lock(locked) {
        box.hidden = !supportsMotion();
        for (const el of controls) el.disabled = locked || box.hidden;
      },
      changed() {
        const {result,invalid} = values();
        return !!invalid || Object.keys(result).some(key => result[key] !== saved[key]);
      },
      read() {
        const {result,invalid} = values(true);
        if (!invalid) return result;
        if (snapshot) parent.open = true;
        else expand(channels[0],true);
        if (invalid !== radius) advanced.open = true;
        invalid.focus();
        invalid.scrollIntoView({block:'center'});
        return null;
      }
    };
  }
  const replayMotion = motionEditor($('snapshot-motion'),'replay-motion',true);
  function showMotion(ch,pending) {
    const point = state.motion;
    ch.live.hidden = !supportsMotion() || !connected || !state.config.gps.on || !point || !!state.capturePause?.active ||
      !!state.env?.capturing || ![point.lat,point.lon,point.meters].every(Number.isFinite);
    if (ch.live.hidden) return;
    show(ch.liveTitle,(pending ? '已保存' : '编辑对象') + ' · ' + motionNames[point.mode]);
    show(ch.liveOffset,'偏移 ' + point.meters.toFixed(2) + ' m');
    show(ch.liveCoords,point.lat.toFixed(7) + ', ' + point.lon.toFixed(7));
  }

  function build(ch) {
    const card = $('channel').content.firstElementChild.cloneNode(true);
    const get = selector => card.querySelector(selector);
    card.dataset.id = ch.id;
    get('use').setAttribute('href', '#' + ch.id);
    get('h3').textContent = ch.title;
    get('.description').textContent = ch.description;
    Object.assign(ch, {card, get, editor:get('.editor'), more:get('.expand'),
      toggle:get('.toggle'), controls:{}, on:false});
    ch.editor.id = 'editor-' + ch.id;
    ch.more.setAttribute('aria-controls', ch.editor.id);
    ch.more.onclick = () => expand(ch, ch.editor.hidden);
    if (ch.id === 'gps') {
      ch.motion = motionEditor(ch.editor,'gps-motion',false);
      ch.live = make('div','motion-live');
      ch.live.id = 'gps-motion-live';
      ch.live.hidden = true;
      ch.liveTitle = make('span','');
      ch.liveOffset = make('strong','');
      ch.liveOffset.id = 'gps-motion-offset-value';
      ch.liveCoords = make('div','');
      ch.liveCoords.id = 'gps-motion-output';
      ch.live.append(ch.liveTitle,ch.liveOffset,ch.liveCoords);
      get('.comparison').after(ch.live);
      ch.map = make('button','','地图选点');
      ch.map.id = 'simulation-map';
      ch.map.type = 'button';
      ch.map.disabled = true;
      ch.map.onclick = () => {
        if (!window.Signal) return notify('请在手机信号台的「卫星定位」下点「地图选点」。');
        if (editingBase || changed(ch,state.config)) return notify('请先应用或撤销更改，再进入地图选点。');
        if (!state.config.gps.on) return notify('请先开启卫星定位并应用更改。');
        try { window.Signal.openSimulationMap(); }
        catch { notify('未能打开地图，请检查手机上的信号台版本。'); }
      };
      get('.channel-actions').append(ch.map);
    }
    ch.toggle.setAttribute('aria-label', '修改' + ch.title + '数据');
    ch.toggle.onclick = () => {
      ch.on = !ch.on;
      if (ch.on) expand(ch,true);
      updateDraft();
    };
    for (const field of ch.fields) {
      const [key,caption,rule] = field;
      if (rule === 'boolean') {
        const row = make('div','fallback');
        const button = make('button','fallback-toggle');
        button.id = ch.id + '-' + key;
        button.type = 'button';
        button.disabled = true;
        button.setAttribute('role','switch');
        button.setAttribute('aria-checked','false');
        button.setAttribute('aria-label',caption);
        const status = make('span','fallback-status');
        status.id = button.id + '-status';
        const help = make('p','fallback-help',
          '系统暂时无法定位时，向目标应用的定位监听、单次请求和最后位置查询返回下方坐标。补发位置是否带模拟标记由页面顶部的全局开关决定。');
        help.id = button.id + '-help';
        button.setAttribute('aria-describedby',status.id + ' ' + help.id);
        button.append(make('span','',caption),status,make('span','toggle'));
        button.onclick = () => {
          button.setAttribute('aria-checked',String(button.getAttribute('aria-checked') !== 'true'));
          updateDraft();
        };
        ch.controls[key] = button;
        row.append(button,help);
        get('.fields').append(row);
        continue;
      }
      const label = make('label','field' + (ch.id === 'gps' ? ' half' : ''),caption);
      const input = make('input','');
      input.id = ch.id + '-' + key;
      input.disabled = true;
      input.spellcheck = false;
      input.autocomplete = 'off';
      if (rule === 'mac') input.placeholder = '02:00:00:00:00:01';
      if (typeof rule === 'number') {
        input.type = 'number';
        input.step = field[4] ? '1' : 'any';
        input.min = rule;
        input.max = field[3];
      }
      const error = make('span','error');
      error.id = input.id + '-error';
      input.setAttribute('aria-describedby',error.id);
      input.oninput = () => {
        validate(ch, field);
        updateDraft();
      };
      ch.controls[key] = input;
      label.append(input,error);
      get('.fields').append(label);
    }
    expand(ch,false);
    get('.age').textContent = '等待读取';
    get('.raw').textContent = get('.out').textContent = '—';
    $('channels').append(card);
  }
  function validate(ch, [key,caption,rule,max,integer]) {
    const input = ch.controls[key];
    if (rule === 'boolean') return input.getAttribute('aria-checked') === 'true';
    let value = input.value;
    let error = '';
    if (rule === 'name') {
      if (!value.trim() || new TextEncoder().encode(value).length > 32) error = '名称需为 1 至 32 个 UTF-8 字节';
      if (/[\x00-\x1f\x7f]/.test(value)) error = '名称不能包含控制字符';
    } else if (rule === 'mac') {
      value = value.trim().toUpperCase();
      if (!/^([0-9A-F]{2}:){5}[0-9A-F]{2}$/.test(value)) error = '地址格式示例 02:11:22:33:44:55';
    } else {
      value = input.valueAsNumber;
      if (!Number.isFinite(value) || value < rule || value > max || (integer && !Number.isInteger(value))) {
        error = '请填 ' + rule + ' 至 ' + max + (integer ? ' 的整数' : ' 的数值');
      }
    }
    input.setAttribute('aria-invalid',String(!!error));
    $(input.id + '-error').textContent = error;
    return value;
  }

  function resetFields() {
    editingBase = null;
    for (const ch of channels) {
      const saved = state.config[ch.id];
      ch.on = !!saved.on;
      if (ch.motion) ch.motion.reset(saved.motion);
      for (const [key,,rule] of ch.fields) {
        const input = ch.controls[key];
        if (rule === 'boolean') {
          input.setAttribute('aria-checked',String(saved[key] === true));
          continue;
        }
        input.value = saved[key] ?? (key === 'satelliteLimit' ? 0 : '');
        input.removeAttribute('aria-invalid');
        $(input.id + '-error').textContent = '';
      }
    }
  }
  function changed(ch, config) {
    const saved = config[ch.id];
    return ch.on !== !!saved.on || (supportsMotion() && ch.motion?.changed()) || ch.fields.some(([key,,rule]) =>
      rule === 'boolean' ? ch.controls[key].getAttribute('aria-checked') !== String(saved[key] === true)
        : ch.controls[key].value !== String(saved[key] ?? (key === 'satelliteLimit' ? 0 : '')));
  }
  function updateDraft() {
    if (!state) return;
    const base = editingBase || state;
    const edited = channels.filter(ch => changed(ch, base.config));
    if (edited.length) editingBase = base;
    else if (editingBase) resetFields();
    const conflict = editingBase && (state.pkg !== base.pkg || state.revision !== base.revision || editing() !== editing(base) ||
      state.scopeMode !== base.scopeMode || JSON.stringify(scopePackages(state)) !== JSON.stringify(scopePackages(base)));
    const capturePending = !!state.capturePause?.active || !!state.env?.capturing;
    const disabled = !connected || busy || (!shared() && !state.pkg) || capturePending;
    const markerOn = state.mockMarker !== false;
    show($('mock-marker-status'), markerOn ? '开启' : '关闭');
    $('mock-marker').setAttribute('aria-checked',String(markerOn));
    $('mock-marker').disabled = disabled || !!editingBase || unavailable();
    for (const ch of channels) {
      const pending = edited.includes(ch);
      const mode = ch.get('.mode');
      mode.classList.toggle('enabled', ch.on);
      mode.classList.toggle('pending', pending);
      show(mode, pending ? (ch.on ? '待修改' : '待保存 · 关') : ch.on ? '已开启' : '原值');
      if (ch.id === 'gps') {
        showMotion(ch,pending);
        ch.map.disabled = disabled || !state.config.gps.on || unavailable() || !!editingBase;
        show(ch.map, pending ? '应用更改后选点' : '地图选点');
        const enabled = ch.controls.fallback.getAttribute('aria-checked') === 'true';
        const modified = enabled !== (base.config.gps.fallback === true);
        const status = enabled ? (!ch.on ? '需开启定位通道' : modified || !base.config.gps.on ? '待开启' : '已开启')
          : modified ? '待关闭' : '关闭';
        show($('gps-fallback-status'),status);
        if (!pending && ch.on && enabled) show(mode,markerOn ? '开启 · 含模拟' : '开启 · 模拟（无标记）');
      }
      ch.toggle.setAttribute('aria-checked', String(ch.on));
      ch.toggle.disabled = disabled || channelLocked(ch) || !!conflict;
      if (ch.motion) ch.motion.lock(ch.toggle.disabled);
      for (const input of Object.values(ch.controls)) input.disabled = ch.toggle.disabled;
      if (ch.id === 'gps' && state.supportsFallback === false) {
        ch.controls.fallback.disabled = true;
        show($('gps-fallback-status'),'需要 Android 12');
      }
    }
    $('dock').hidden = !editingBase;
    document.body.classList.toggle('editing', !!editingBase);
    show($('dock').querySelector('.draft'), conflict ? '配置已变化，请撤销后重试' :
      edited.every(ch => !ch.on) && !edited.some(ch => base.config[ch.id].on) ? '仅保存，不开启' : '待应用 ' + edited.length + ' 项');
    $('cancel').disabled = busy;
    $('apply').disabled = disabled || !!conflict || unavailable();
    $('manager').disabled = !connected || busy || capturePending;
    $('choose').disabled = $('manager').disabled || waitingForScope();
    $('launch').disabled = disabled || !canObserve();
    $('refresh-scope').disabled = !connected || busy || capturePending || !!editingBase;
    $('reset').disabled = disabled || (editing() ? !!editingBase || state.profile.mode === 'follow' :
      (profiles() && !!editingBase) || (!editingBase && !state.env?.active && !state.config.gps.fallback && !channels.some(ch => state.config[ch.id].on)));
    if (profiles()) {
      $('profile-select').disabled = $('profile-current').disabled = disabled || !!editingBase;
      $('profile-reset-all').disabled = disabled || !!editingBase || unavailable();
    }
    updateEnvironment();
  }
  let profileSignature;
  function profileMode(item) {
    if (item?.mode === 'snapshot') return '独立快照 ' + slotName(item.slot || state.env.active);
    return item?.mode === 'location' ? '独立定位' : '跟随共享';
  }
  function renderProfiles() {
    $('profiles').hidden = $('channel-source').hidden = !profiles();
    if (!profiles()) return;
    const current = editing(), visible = canObserve(), rows = bindings();
    const options = $('profile-select');
    const packages = new Set(scopePackages(state));
    const labels = new Map(rows.map(item => [item.pkg,profileMode(item)]));
    const signature = JSON.stringify([waitingForScope(),scopePackages(state),state.scopeLabels,rows,current,state.pkg,state.label]);
    if (signature !== profileSignature) {
      const list = document.createDocumentFragment();
      const add = (pkg,label) => {
        const option = make('option','',label);
        option.value = pkg;
        list.append(option);
      };
      add('','共享配置');
      for (const pkg of new Set([...packages,...labels.keys(),current])) {
        if (!pkg) continue;
        const mode = waitingForScope() ? '待确认' : packages.has(pkg) ? labels.get(pkg) || '跟随共享' : '作用域外 · 仅可恢复';
        const name = state.scopeLabels?.[pkg] || (pkg === state.pkg && state.label);
        const title = name && name !== pkg ? name + ' · ' + pkg : pkg;
        add(pkg,mode + ' · ' + title);
      }
      options.replaceChildren(list);
      profileSignature = signature;
    }
    if (options.value !== current) options.value = current;
    const snapshot = state.profile.mode === 'snapshot';
    show($('profile-mode'),current ? profileMode(state.profile) : '共享 · ' + rows.length + ' 个应用有独立配置');
    show($('profile-hint'),!current ? '默认应用共享配置。独立定位只替换位置，已绑定独立快照的应用用自己的快照。' :
      waitingForScope() ? '作用域确认后才能编辑此应用。你也可以切换到共享配置。' :
      unavailable() ? '当前不在可用作用域内，只能点「恢复跟随」移除独立配置。' :
      (snapshot ? '编辑定位或地图选点会保留独立快照中的其他项目。' :
        '编辑定位或地图选点只改这个应用，其他项目跟随共享。') + '在下方应用快照可单独绑定。');
    $('profile-current').hidden = !current && !visible;
    show($('profile-current'),visible && current !== state.pkg ? '编辑正在查看的应用' : '编辑共享配置');
    show($('channel-source'),'正在编辑 · ' + (state.scopeLabels?.[current] || current || '共享配置') +
      (waitingForScope() ? '' : '　读数来自 · ' + (visible ? state.label || state.pkg : '暂无应用')));
  }
  function renderScope() {
    const sharing = shared(), selected = canObserve();
    const supported = typeof state.scopeMode === 'boolean';
    const mode = sharing ? '查看读数' : '目标应用';
    const reset = profiles() ? (editing() ? '恢复跟随' : '恢复共享') : sharing ? '恢复全部应用' : '全部恢复';
    $('target').setAttribute('aria-label',mode);
    show($('target-title'),profiles() && selected ? mode + ' · ' + profileMode(bindings().find(row => row.pkg === state.pkg)) : mode);
    show($('choose-label'),sharing ? '切换查看' : '切换');
    show($('reset-label'),reset);
    show($('env-reset-label'),reset);
    show($('apply'),profiles() ? (editing() ? '保存独立定位' : '保存共享配置') : sharing ? '应用到全部' : '应用更改');
    $('scope-bar').hidden = !supported;
    show($('scope-summary'),sharing ? scopeSummary() : '单应用模式');
    const waiting = waitingForScope(), offline = waiting && state.scopePhase === 'offline';
    $('scope-summary').classList.toggle('inactive',!sharing || paused() || offline);
    const warning = offline ? '暂时无法读取 LSPosed 作用域，请检查模块是否启用。' : waiting ? '' : state.scopeError;
    $('scope-error').hidden = !supported || !warning;
    show($('scope-error'),warning || '');
    const sharedHint = profiles() ? '切换查看只改变读数来源。要改某个应用，请在下方选择编辑对象。' :
      '切换查看只改变读数来源。修改通道、应用快照和恢复都会影响作用域内的全部应用。';
    show($('scope-text'),scopeMessage(sharedHint));
    show($('scope-instructions'),sharing ? '调整后点「刷新作用域」，彻底关闭并重开刚勾选的应用，再查看读数。' :
      '彻底关闭并重开目标应用，再回到这里查看读数。');
    show($('scope-behavior'),sharing ? sharedHint : '当前仅修改一个应用。切换时，上一个应用会恢复原值。');
    show($('picker-title'),sharing ? '选择要查看的应用' : '选择目标应用');
    show($('picker-hint'),profiles() ? '只切换读数来源，编辑对象和各应用的配置都不变。' :
      sharing ? '只列出作用域内的应用。选择后仅切换读数来源，所有应用继续使用当前配置。' :
      '切换后，原应用将恢复真实数据。新应用仍需加入 LSPosed 作用域。');
    show($('label'),selected ? state.label || state.pkg :
      waiting ? (offline ? '暂时无法查看' : '正在加载…') :
      sharing && !scopePackages(state).length ? '暂无应用' : '请先选择应用');
    show($('pkg'),selected ? state.pkg : '');
    $('online').hidden = waiting;
    show($('online'),!selected ? '暂无读数' : state.online ? '已连接' : '未连接');
    $('online').classList.toggle('active',selected && !!state.online);
    show($('last'),selected ? brief(state.ageMs) : '');
    renderProfiles();
  }
  function render(data,replace) {
    if (!data.config || !channels.every(ch => data.config[ch.id])) throw new Error('配置数据不完整');
    const targetChanged = state && data.pkg !== state.pkg;
    const editorChanged = state && (editing() !== editing(data) || profiles() !== profiles(data));
    const observerChanged = targetChanged && !editorChanged && shared() && data.scopeMode === true;
    const scopeChanged = state && (data.scopeMode !== state.scopeMode ||
      JSON.stringify(scopePackages(data)) !== JSON.stringify(scopePackages(state)));
    // An observer switch leaves the shared configuration and unsaved field edits intact.
    if (observerChanged && editingBase && editing(editingBase) === editing(data) && !scopeChanged && editingBase.revision === state.revision &&
        JSON.stringify(data.config) === JSON.stringify(editingBase.config)) editingBase = data;
    const update = !((observerChanged || editorChanged) && editingBase) &&
      (replace || !state || targetChanged || editorChanged || (!editingBase && data.revision !== state.revision));
    if (editorChanged && editingBase) notify('编辑对象已在另一端切换，请撤销旧草稿后再修改。');
    else if (targetChanged && !observerChanged && editingBase && !replace) notify('目标应用已在另一端切换，旧草稿已取消');
    if (!state || targetChanged || editorChanged) $('capture-public-ip').checked = false;
    // Live polling must not overwrite the pending choices. A new target or a
    // different active snapshot must not inherit a previous advanced opt-in.
    if (!state || scopeChanged || editorChanged || (targetChanged && !observerChanged) || data.env?.replayVersion !== state.env?.replayVersion ||
        data.env?.active !== state.env?.active || (data.env?.active && data.revision !== state.revision && !observerChanged) ||
        data.motionVersion !== state.motionVersion ||
        JSON.stringify(data.config.gps.motion) !== JSON.stringify(state.config.gps.motion)) resetReplay(data);
    state = data;
    connected = true;
    if (update) resetFields();
    $('warning').hidden = true;
    $('sync').className = 'ok';
    show($('sync'),(data.scopePhase ? '刷新 ' : '同步 ') + new Date().toTimeString().slice(0,8));
    renderScope();
    if (editorChanged && envPanel.open) {
      if (detailPanel.open) detailPanel.close();
      envPanel.close();
      notify('编辑对象已变化，请重新核对快照。');
    }
    if ((scopeChanged || editorChanged) && (picker.open || confirm.open)) {
      if (confirm.open) confirm.close();
      if (picker.open) picker.close();
      notify('作用域或编辑对象已变化，请重新选择。');
    } else if (picker.open && targetChanged && !$('search').disabled) appList();
    for (const ch of channels) {
      if (editorChanged || (targetChanged && !observerChanged)) expand(ch,false);
      const reading = canObserve() && data.readings?.[ch.id];
      const found = !!(reading?.raw || reading?.out);
      show(ch.get('.age'),found ? brief(reading.ageMs) || '最近读取' : '等待读取');
      show(ch.get('.raw'),reading?.raw || '—');
      show(ch.get('.out'),reading?.out || '—');
      ch.get('.comparison').classList.toggle('empty', !found);
      ch.get('.comparison').classList.toggle('changed', found && reading.out !== reading.raw);
    }
    updateDraft();
  }
  function schedule(delay = 1200) {
    clearTimeout(timer);
    timer = setTimeout(poll, delay);
  }
  async function poll() {
    if (busy || pulling || (document.hidden && !window.Signal)) return schedule(2000);
    pulling = true;
    const current = generation;
    const started = Date.now();
    try {
      const data = await request({op:'state'});
      if (current === generation) render(data,false);
    } catch (err) {
      if (current !== generation) return;
      connected = false;
      $('warning').hidden = false;
      show($('warning'), err.message + '。正在重试，读数暂停更新。');
      show($('sync'),'同步中断');
      $('sync').className = '';
      show($('online'),'连接中断');
      show($('last'),'');
      $('online').classList.remove('active');
      if (!state) show($('label'),'等待连接模块');
      updateDraft();
    } finally {
      pulling = false;
      const drift = connected && !document.hidden && state?.motion?.mode === 'drift';
      const interval = Math.max(500,Math.min(1200,state?.config.gps.motion?.intervalMs || 1000));
      schedule(!connected ? 2400 : drift ? Math.max(200,interval - (Date.now() - started)) : 1200);
    }
  }
  async function command(payload) {
    if (busy || !connected) return false;
    if (profiles()) {
      if (unavailable() && !['follow','editProfile','refreshScope','select','launch','manager','captureCancel'].includes(payload.op)) return false;
      if (payload.editPkg === undefined) payload = {...payload,editPkg:editing()};
      if (payload.op !== 'editProfile' && payload.editPkg !== editing()) return false;
    }
    // A public IP lookup is one-shot. Only the phone performs the optional request.
    if (payload.op === 'capture' && payload.publicIp) $('capture-public-ip').checked = false;
    generation++;
    busy = true;
    updateDraft();
    try {
      const result = await request(payload);
      if (payload.op === 'launch' || payload.op === 'manager') return true;
      if (['capture','discard','store','activate','delete'].includes(payload.op) && !result.env) {
        throw new Error('请更新手机端信号台后再操作环境');
      }
      // Only the initiating page owns this pause. Polling state on a second
      // panel must never start (or cancel) someone else's capture.
      if (payload.op === 'capture' && !payload.captureId && result.capturePause?.captureId && !result.env.capturing) {
        ownPause = {captureId:result.capturePause.captureId,pkg:result.pkg,revision:result.revision,editPkg:payload.editPkg};
      }
      render(result,true);
      if (payload.op === 'mark') notify(state.mockMarker !== false ?
        '模拟位置标记已开启，后续模拟数据会带标记' : '模拟位置标记已关闭，后续模拟数据不再带标记');
      if (payload.op === 'store') envMessage('已保存至槽位 ' + payload.slot + '，点「' + (editing() ? '绑定' : '应用') + '」使用此快照');
      if (payload.op === 'delete') envMessage('已删除槽位 ' + payload.slot + ' 的快照');
      if (payload.op === 'captureCancel') envMessage('已取消采集并恢复位置模拟');
      if (payload.op === 'discard') envMessage('已丢弃本次采集结果');
      if (['activate','reset','follow','resetAll'].includes(payload.op)) envPanel.close();
      if (payload.op === 'activate') {
        resetReplay();
        const count = groupedReplay() ? replayKeys.filter(k => state.env.replay[k]).length : 0;
        notify('已应用快照 ' + slotName(payload.slot) + (count ? ' · 已配置 ' + count + ' 项' : '') +
          (waitingForScope() ? ' · 等待连接后同步' : paused() ? ' · 暂停分发' : editing() ? ' · 仅此应用' : profiles() ? ' · 共享配置' :
            shared() ? ' · 作用域共享' : state.online ? '' : ' · 等待目标应用连接'));
      }
      if (payload.op === 'reset') notify(profiles() ? '已恢复共享配置，保留各应用的独立设置' :
        shared() ? '已恢复作用域内全部应用的通道' : '已恢复全部通道，下次读取将返回原值');
      if (payload.op === 'follow') notify('已移除独立配置，恢复跟随共享');
      if (payload.op === 'resetAll') notify('已恢复全部配置，快照存档已保留');
      if (payload.op === 'apply') notify(waitingForScope() ? '已保存，等待连接后同步' :
        editing() ? '已保存此应用的独立定位' : paused() ? '已保存共享配置，暂不分发' :
        shared() ? '已保存共享配置' : state.online ? '已保存，下次读取生效' : '已保存，等待目标应用连接');
      if (payload.op === 'select') notify(shared() ? '已切换读数来源，配置不变' : '已切换应用，请确认 LSPosed 作用域');
      if (payload.op === 'refreshScope') notify(waitingForScope() ? scopeSummary() :
        state.scopeError || (shared() ? scopeSummary() : '暂未共享，请检查 LSPosed 作用域'));
      return true;
    } catch (err) {
      if (envPanel.open) envMessage(err.message,true);
      else notify(err.message + (payload.op === 'manager' ? '。也可从系统通知打开 LSPosed。' : ''));
      return false;
    } finally {
      busy = false;
      updateDraft();
      schedule(500);
    }
  }
  $('cancel').onclick = () => { resetFields(); updateDraft(); };
  $('apply').onclick = () => {
    if ($('apply').disabled || !editingBase || editing(editingBase) !== editing()) return;
    const config = {};
    for (const ch of channels) {
      if (channelLocked(ch)) {
        config[ch.id] = state.config[ch.id];
        continue;
      }
      config[ch.id] = {on:ch.on};
      if (ch.motion && supportsMotion()) {
        config.gps.motion = ch.motion.read();
        if (!config.gps.motion) return;
      }
      for (const field of ch.fields) {
        config[ch.id][field[0]] = validate(ch,field);
      }
    }
    const invalid = document.querySelector('#channels input[aria-invalid=true]');
    if (invalid) {
      expand(channels.find(ch => ch.card.contains(invalid)), true);
      invalid.focus();
      invalid.scrollIntoView({block:'center'});
      return;
    }
    command({op:'apply',pkg:state.pkg,revision:state.revision,config});
  };
  function editProfile(pkg) {
    $('profile-select').value = editing();
    if (!profiles() || $('profile-select').disabled || editing() === pkg) return;
    if (pkg && !scopePackages(state).includes(pkg) && !bindings().some(row => row.pkg === pkg)) return;
    return command({op:'editProfile',pkg:state.pkg,revision:state.revision,editPkg:pkg,expectedEditPkg:editing()});
  }
  $('profile-select').onchange = () => editProfile($('profile-select').value);
  $('profile-current').onclick = () => editProfile(canObserve() && editing() !== state.pkg ? state.pkg : '');
  $('profile-reset-all').onclick = () => {
    if (!profiles() || $('profile-reset-all').disabled) return;
    envRequest('resetAll',{},{
      title:'恢复全部配置？',action:'恢复全部',
      reason:'将关闭共享模拟，并移除全部 ' + bindings().length + ' 个应用的独立定位和快照绑定。已保存的快照不会删除。'
    });
  };
  $('reset').onclick = () => command({op:editing() ? 'follow' : 'reset',pkg:state.pkg,revision:state.revision});
  $('launch').onclick = () => command({op:'launch',pkg:state.pkg});
  $('refresh-scope').onclick = () => command({op:'refreshScope',pkg:state.pkg,revision:state.revision});
  $('location-settings').onclick = () => {
    if (!window.Signal) return notify('请在手机上打开信号台，点右上角的「定位设置」。');
    try { window.Signal.openLocationSettings(); }
    catch { notify('未能打开定位设置，请检查手机上的信号台版本。'); }
  };
  $('permissions').onclick = () => {
    if (!window.Signal) return notify('请在手机上打开信号台，点「权限检查」。');
    try { window.Signal.openPermissions(); }
    catch { notify('未能打开权限检查，请检查手机上的信号台版本。'); }
  };
  $('mock-marker').onclick = () => {
    if (!state || busy || !connected || editingBase) return;
    command({op:'mark',pkg:state.pkg,revision:state.revision,mockMarker:state.mockMarker === false});
  };
  $('manager').textContent = '作用域设置';
  $('manager').onclick = () => {
    const help = $('scope-help');
    if (!help.open) help.showModal();
  };
  $('close-help').onclick = () => $('scope-help').close();
  $('open-manager').onclick = () => { $('scope-help').close(); command({op:'manager'}); };
  if (!window.Signal) {
    $('open-manager').textContent = '用 Root 打开管理器';
    $('manager-info').hidden = false;
  }

  // Keep the user's name and slot selection intact while polling, even during IME input.
  let slotSignature, draftStamp, captureBusy = false, ownPause, pauseSent = false;
  const slotBox = $('env-slot');
  const slotName = n => String(n).padStart(2,'0');
  const envTime = at => {
    const d = new Date(at);
    return d.getFullYear() + '-' + slotName(d.getMonth()+1) + '-' + slotName(d.getDate()) +
      ' ' + slotName(d.getHours()) + ':' + slotName(d.getMinutes());
  };
  const replayFields = {gps:'定位',connection:'WLAN 连接',wifi:'周边 WLAN',ble:'蓝牙',cells:'基站',
    operator:'运营商',transport:'网络类型',metered:'计费状态',ip:'本机 IP'};
  const replayKeys = Object.keys(replayFields);
  const groupedReplay = () => state.env?.replayVersion === 2 && !!state.env.replay;
  const replayNames = keys => keys.map(k => replayFields[k]).join('、');
  const recorded = (slot,key) => !!slot[({operator:'hasOperator',transport:'hasTransport',
    metered:'hasMetered',ip:'hasIp'})[key] || key];
  function resetReplay(data = state) {
    replayMotion.reset(data.config.gps.motion);
    $('snapshot-motion').open = false;
    for (const key of replayKeys) {
      const option = $('replay-' + key);
      option.checked = option.defaultChecked;
    }
  }
  function activeSummary(slot) {
    const enabled = replayKeys.filter(key => state.env.replay[key]);
    const missing = replayKeys.filter(key => !recorded(slot,key));
    return '已配置 · ' + (replayNames(enabled) || '无') +
      (missing.length ? '\n未采到 · ' + replayNames(missing) : '');
  }
  function updatePlans(env,locked) {
    const selected = replayKeys.filter(key => $('replay-' + key).checked);
    for (const slot of env.slots) {
      const plan = $('slot-plan-' + slot.slot);
      plan.hidden = !groupedReplay();
      if (plan.hidden) continue;
      const available = selected.filter(key => recorded(slot,key));
      const missing = selected.filter(key => !recorded(slot,key));
      const use = $('slot-use-' + slot.slot);
      use.disabled = locked || !available.length;
      plan.classList.toggle('empty',!available.length);
      show(plan,!selected.length ? '请先勾选要模拟的项目。' :
        (!available.length ? '未采到勾选的项目，请更换选择或快照。' :
          '本次可用 · ' + replayNames(available) + (missing.length ? '\n未采到 · ' + replayNames(missing) : '')));
    }
  }
  const networkNames = {WIFI:'WLAN',CELLULAR:'移动网络',ETHERNET:'以太网',BLUETOOTH:'蓝牙',VPN:'VPN',USB:'USB',
    WIFI_AWARE:'WLAN 感知',LOWPAN:'低功耗网络',SATELLITE:'卫星网络'};
  function cellSummary(count,status) {
    if (count) return count + ' 个小区';
    return {permission:'基站权限不足',unavailable:'基站信息不可用',error:'基站读取失败'}[status] ||
      (status ? '未采到基站' : '');
  }
  function networkSummary(item) {
    const issue = {offline:'信号台无可用网络',changed:'采集时网络已切换',permission:'网络权限不足',
      unavailable:'无法读取网络',error:'网络读取失败'}[item.networkStatus];
    if (issue || !item.hasNetwork) return issue || '';
    const types = (item.networkType || '').split('+').filter(Boolean).map(kind => networkNames[kind] || '其他网络');
    return item.networkAvailable ? types.join(' + ') || '已连接网络' : '未联网';
  }
  function envDetails(item) {
    const source = {gps:'GPS 定位',network:'系统网络定位',fused:'系统融合定位',amap:'高德定位'}[item.gpsSource?.toLowerCase()];
    const radio = [item.gps ? source || '有定位' : '无定位', item.connection ? '已连 WLAN' : '未记录 WLAN 连接',
      item.wifi + ' 个热点', item.ble + ' 个 BLE'].join(' · ');
    // Legacy slots have no network summary. Never infer that they were offline.
    const details = [cellSummary(item.cells,item.cellStatus),networkSummary(item)].filter(Boolean);
    if (item.hasOperator) details.push('已存运营商');
    if (item.hasMetered) details.push('已存计费状态');
    if (item.hasIp) details.push('已存本机 IP');
    if (item.hasDns) details.push('已存 DNS');
    if (item.hasLink) details.push('已存链路信息');
    if (item.hasPublicIp) details.push('已存公网 IP');
    else if (item.publicIpStatus) details.push(item.publicIpStatus === 'timeout' ? '公网 IP 查询超时' : '未获取公网 IP');
    if (!item.gps && item.gpsNote) details.push(item.gpsNote);
    return details.length ? radio + '\n' + details.join(' · ') : radio;
  }
  // Private readings are available only from the packaged Android WebView.
  const detailPanel = $('snapshot-details');
  const localDetails = () => typeof window.Signal?.snapshotDetails === 'function';
  let session, retryDetails, retryLive, nextLive = 0;
  const staleDetail = '快照或目标应用已变化，请关闭后重新查看。';
  function readDetails(slot, revision) {
    try {
      const result = JSON.parse(window.Signal.snapshotDetails(slot,revision));
      if (result.error || result.pending) return result;
      if (result.slot !== slot || result.revision !== revision || !result.data) return {error:staleDetail};
      return result;
    } catch { return {error:'无法读取详情，请稍后再试。'}; }
  }
  function refreshLive() {
    if (document.hidden || !connected || $('snapshot-signals').hidden || Date.now() < nextLive) return;
    let cells = '请在手机查看', network = cells;
    if (localDetails()) {
      const result = readDetails(-1,state.revision);
      nextLive = Date.now() + (result.pending ? 1000 : 3000);
      clearTimeout(retryLive);
      if (result.pending) {
        cells = network = '读取中…';
        retryLive = setTimeout(refreshLive,1000);
      } else if (result.error) {
        cells = network = '暂不可用';
      } else {
        const {cells:radio,network:net} = result.data;
        cells = [radio?.radio,cellSummary(radio?.items?.length,radio?.status)].filter(Boolean).join(' · ') || '无数据';
        network = net ? networkSummary({networkStatus:net.status,hasNetwork:true,networkAvailable:net.available,
          networkType:net.transports?.join('+')}) : '无数据';
      }
    }
    show($('live-cells'),cells);
    show($('live-network'),network);
  }
  function updateSignals(slot) {
    refreshLive();
    const flags = slot && groupedReplay() && state.env.replay;
    const enabled = replayKeys.filter(key => flags?.[key]);
    for (const key of ['cells','network']) {
      const active = key === 'cells' ? flags?.cells || flags?.operator :
        flags?.transport || flags?.metered || flags?.ip;
      const mode = $(key + '-mode');
      show(mode,active ? '已配置' : '对照');
      mode.classList.toggle('playing',!!active);
    }
    show($('active-cells'),slot ? cellSummary(slot.cells,slot.cellStatus) || '无记录' : '未应用');
    show($('active-network'),slot ? networkSummary(slot) || '无记录' : '未应用');
    $('live-details').disabled = $('active-details').disabled = !connected;
    $('active-details').hidden = !slot;
    if (slot) show($('active-details'),'快照 ' + slotName(slot.slot) + ' · 查看详情');
    show($('snapshot-modes-title'),flags ? '快照已配置 ' + enabled.length + ' 项' : '快照模拟说明');
    show($('snapshot-modes-text'),!groupedReplay() ? '升级手机端信号台后，可按组选择模拟项目。' :
      (flags ? activeSummary(slot) + '\n' : '点「环境快照」选择模拟项目，再应用快照。\n') +
      '上面显示的是本机与快照的原始读数。实际结果取决于目标应用读取的接口和权限。DNS、路由等网络连接参数仅供查看。');
  }

  const labels = {
    capturedAt:'采集时间',savedAt:'保存时间',lat:'纬度',lon:'经度',accuracy:'精度 (m)',provider:'来源',time:'定位时间',
    gpsNote:'定位说明',ssid:'SSID',bssid:'BSSID',rssi:'信号 (dBm)',frequency:'频率 (MHz)',name:'名称',address:'设备地址',
    status:'读取状态',operator:'运营商',radio:'服务制式',registered:'已注册',type:'制式',id:'小区 ID',area:'区域码',
    mcc:'MCC',mnc:'MNC',pci:'PCI',psc:'PSC',cpid:'CPID',sid:'SID',dbm:'信号 (dBm)',ageMs:'数据年龄 (ms)',
    available:'有默认网络',transports:'网络类型',validated:'已验证',metered:'按流量计费',iface:'接口',mtu:'MTU',
    addresses:'本机 IP / 前缀',dns:'DNS',gateways:'网关',routes:'路由',publicIp:'公网 IP',publicIpStatus:'公网 IP 查询'
  };
  function fieldText(key,value) {
    if (typeof value === 'boolean') return value ? '是' : '否';
    if (key === 'status' || key === 'publicIpStatus') {
      const note = {ok:'正常',empty:'没有可用读数',changed:'网络已切换',offline:'未联网',permission:'权限不足',
        unavailable:'不可用',error:'失败',timeout:'超时',invalid:'返回值无效'}[value];
      if (note) return note + ' (' + value + ')';
    }
    if (['time','capturedAt','savedAt'].includes(key) && value > 0) return envTime(value) + ' (' + value + ')';
    if (Array.isArray(value)) return value.length ? value.join('\n') : '无';
    return value === '' || value == null ? '空' : String(value);
  }
  function fieldsOf(record) {
    const list = make('dl','detail-fields');
    for (const [key,value] of Object.entries(record)) {
      list.append(make('dt','',labels[key] || key),make('dd','',fieldText(key,value)));
    }
    return list;
  }
  function detailGroup(title,record,rows) {
    const section = make('details','detail-group');
    section.open = !rows?.length;
    section.append(make('summary','',title + (rows ? ' · ' + rows.length : '')));
    if (record) section.append(fieldsOf(record));
    if (!record && !rows?.length) section.append(make('p','env-tip','无记录'));
    rows?.forEach((row,index) => {
      section.append(make('h4','','#' + (index+1)),fieldsOf(row));
    });
    return section;
  }
  function renderDetails(result) {
    const {data,capturedAt,savedAt,slot} = result;
    const parts = document.createDocumentFragment();
    parts.append(fieldsOf(savedAt ? {capturedAt,savedAt} : {capturedAt}));
    if (slot !== -1) {
      parts.append(detailGroup('定位 · WGS84',data.gps || (data.gpsNote ? {gpsNote:data.gpsNote} : null)),
        detailGroup('WLAN 连接',data.connection),detailGroup('WLAN 热点',null,data.wifi),
        detailGroup('蓝牙 BLE',null,data.ble));
    }
    const {items,...radio} = data.cells || {};
    parts.append(detailGroup('基站与运营商',data.cells && radio,items));
    const advanced = {}, readonly = {};
    for (const [key,value] of Object.entries(data.network || {})) {
      (['transports','metered','addresses'].includes(key) ? advanced : readonly)[key] = value;
    }
    parts.append(detailGroup('高级环境 · 网络读数',Object.keys(advanced).length ? advanced : null));
    const net = detailGroup('网络连接参数 · 只读',Object.keys(readonly).length ? readonly : null);
    if (data.network && !data.network.publicIpStatus && !data.network.publicIp)
      net.append(make('p','env-tip',slot === -1 ? '实时读数不查询公网 IP。' : '未记录公网 IP。'));
    parts.append(net);
    $('details-data').replaceChildren(parts);
  }
  function detailMessage(text) {
    $('details-data').replaceChildren();
    show($('details-status'),text);
  }
  function detailItem(slot) {
    if (slot === -1) return null;
    if (slot === 0) return state.env?.draft;
    return state.env?.slots?.find(item => item.slot === slot);
  }
  function checkDetails() {
    if (!session || !detailPanel.open) return false;
    const {slot,revision,pkg,savedAt,capturedAt,captureId} = session;
    const item = detailItem(slot);
    if (revision === state.revision && pkg === state.pkg && (slot === -1 ||
        (item && item.savedAt === savedAt && item.capturedAt === capturedAt && item.captureId === captureId))) return true;
    clearTimeout(retryDetails);
    session = null;
    show($('details-title'),'详情已失效');
    detailMessage(staleDetail);
    return false;
  }
  function loadDetails() {
    if (!checkDetails()) return;
    const {slot,revision,capturedAt,savedAt} = session;
    if (!localDetails()) {
      const item = detailItem(slot);
      detailMessage('完整读数仅在手机上的信号台显示。');
      if (item) $('details-data').append(make('p','slot-desc',envDetails(item)));
      return;
    }
    const result = readDetails(slot,revision);
    if (result.error) return detailMessage(result.error);
    if (result.pending) {
      detailMessage('正在读取本机基站和网络…');
      retryDetails = setTimeout(loadDetails,1000);
      return;
    }
    if ((slot === 0 && result.capturedAt !== capturedAt) || (slot > 0 && result.savedAt !== savedAt))
      return detailMessage(staleDetail);
    show($('details-status'),slot === -1 ? '本机读数，重新打开可刷新。' : '以下为采集时的原始记录。');
    renderDetails(result);
  }
  function openDetails(slot) {
    if (!connected || detailPanel.open) return;
    const item = detailItem(slot);
    if (!item && slot !== -1) return;
    session = {slot,pkg:state.pkg,revision:state.revision,capturedAt:item?.capturedAt,
      savedAt:item?.savedAt,captureId:item?.captureId};
    show($('details-title'),slot === -1 ? '本机基站和网络' : slot === 0 ? '本次采集' : slotName(slot) + ' · ' + item.name);
    detailMessage('');
    detailPanel.showModal();
    $('details-scroll').scrollTop = 0;
    loadDetails();
  }
  $('live-details').onclick = () => openDetails(-1);
  $('active-details').onclick = () => openDetails(state.env.active);
  $('draft-details').onclick = () => openDetails(0);
  $('close-details').onclick = () => detailPanel.close();
  detailPanel.addEventListener('close',() => {
    clearTimeout(retryDetails);
    session = null;
    detailMessage('');
    show($('details-title'),'快照详情');
  });
  function envMessage(text,problem = false) {
    if (!envPanel.open) return notify(text);
    const bar = $('env-message');
    show(bar,text);
    bar.classList.toggle('problem',problem);
    bar.hidden = false;
  }
  function envRequest(op, fields = {}, prompt) {
    if (confirm.open || busy || !connected || editingBase || !state?.env || state.env.capturing || state.capturePause?.active) return;
    const payload = {op,pkg:state.pkg,revision:state.revision,...fields};
    if (op === 'capture' && state.env.draft) payload.replaceCaptureId = state.env.draft.captureId;
    if (op === 'capture' && state.env.replay) payload.publicIp = $('capture-public-ip').checked;
    if (op === 'activate' && groupedReplay()) {
      payload.replay = {version:2};
      for (const key of replayKeys) payload.replay[key] = $('replay-' + key).checked;
      if (supportsMotion() && payload.replay.gps && detailItem(fields.slot)?.gps) {
        payload.motion = replayMotion.read();
        if (!payload.motion) return;
      }
    } else if (op === 'activate' && state.env.replay && state.pkg === 'top.kyarurat.signalprobe') {
      // An older controller would enable network replay by default on the probe.
      payload.replay = {cells:false,transport:false,ip:false};
    }
    if (!prompt) {
      $('env-message').hidden = true;
      return command(payload);
    }
    const confirmationState = () => JSON.stringify([state.scopeMode,scopePackages(state),state.profile,state.env.slots,state.env.draft]);
    const original = confirmationState();
    $('confirm-title').textContent = prompt.title;
    $('reason').textContent = prompt.reason;
    $('yes').textContent = prompt.action;
    $('yes').onclick = () => {
      confirm.close();
      if (busy || !connected || editingBase || state.pkg !== payload.pkg ||
          state.revision !== payload.revision || !state.env || state.env.capturing ||
          confirmationState() !== original) {
        envMessage('快照或连接已变化，请检查后重试',true);
        return;
      }
      $('env-message').hidden = true;
      command(payload);
    };
    confirm.showModal();
  }
  function slotReferences(slot) {
    if (!profiles()) return '';
    const refs = [];
    if (state.profile.sharedSlot === slot) refs.push('共享配置');
    for (const item of bindings()) {
      if (item.mode === 'snapshot' && item.slot === slot) refs.push(item.pkg);
    }
    return refs.join('、');
  }
  function slotWarning(slot) {
    if (!profiles()) return state.env.active === slot ?
      '当前正使用此快照，操作会恢复' + (shared() ? '全部共享应用的' : '') + '所有通道。' : '';
    const used = slotReferences(slot);
    return used ? '此快照正在用于' + used + '。操作会解除相应绑定。' : '';
  }
  function rebuildSlots(env) {
    const previous = Number(slotBox.value);
    const options = document.createDocumentFragment(), rows = document.createDocumentFragment();
    let firstFree;
    for (let slot=1; slot<=10; slot++) {
      const item = env.slots.find(s => s.slot === slot);
      const option = make('option','',slotName(slot) + ' · ' + (item ? item.name : '空槽位'));
      option.value = slot;
      options.append(option);
      if (!item) {
        if (!firstFree) firstFree = slot;
        continue;
      }
      const current = env.active === slot;
      const row = make('section','slot' + (current ? ' current' : ''));
      const heading = make('div','slot-main');
      heading.append(make('h4','slot-name',slotName(slot) + ' · ' + item.name));
      const inherited = current && editing() && state.profile.mode !== 'snapshot';
      if (current) heading.append(make('span','slot-active',inherited ? '跟随共享' : '使用中'));
      const buttons = make('div','env-actions');
      const remove = make('button','remove','删除');
      remove.id = 'slot-delete-' + slot;
      remove.setAttribute('aria-label','删除槽位 ' + slot + ' 的快照');
      remove.onclick = () => envRequest('delete',{slot},{
        title:'删除已保存的快照？', action:'删除',
        reason:'将删除槽位 ' + slot + ' 的“' + item.name + '”。' +
          slotWarning(slot) + '删除后无法恢复。'
      });
      const use = make('button','use',editing() ? (current && !inherited ? '重新绑定' : '绑定') :
        current ? '重新应用' : '应用');
      use.id = 'slot-use-' + slot;
      const plan = make('p','slot-plan');
      plan.id = 'slot-plan-' + slot;
      use.setAttribute('aria-describedby',plan.id);
      use.setAttribute('aria-label',use.textContent + '槽位 ' + slot + ' 的快照');
      use.onclick = () => envRequest('activate',{slot});
      const view = make('button','view','查看详情');
      view.id = 'slot-details-' + slot;
      view.setAttribute('aria-label','查看槽位 ' + slot + ' 的快照详情');
      view.setAttribute('aria-haspopup','dialog');
      view.setAttribute('aria-controls','snapshot-details');
      view.onclick = () => openDetails(slot);
      buttons.append(remove,view,use);
      row.append(heading,make('p','slot-date','保存于 ' + envTime(item.savedAt)));
      const refs = slotReferences(slot);
      if (refs) row.append(make('p','slot-ref env-tip','绑定中 · ' + refs));
      row.append(make('p','slot-desc',envDetails(item)),plan,buttons);
      rows.append(row);
    }
    if (!env.slots.length) rows.append(make('p','env-empty','还没有快照，最多可保存 10 组。'));
    slotBox.replaceChildren(options);
    slotBox.value = String(previous || firstFree || 1);
    $('env-slots').replaceChildren(rows);
  }
  function updateEnvironment() {
    const env = state.env;
    $('env-open').hidden = !Array.isArray(env?.slots);
    $('snapshot-signals').hidden = $('env-open').hidden;
    checkDetails();
    if ($('env-open').hidden) {
      if (envPanel.open) envPanel.close();
      return;
    }
    const slot = env.slots.find(s => s.slot === env.active);
    updateSignals(slot);
    const active = env.active ? slotName(env.active) + ' · ' + (env.activeName || slot?.name || '使用中') : '';
    const pendingPause = state.capturePause?.active ? state.capturePause : null;
    const preparing = !!pendingPause && !env.capturing;
    const captureActive = env.capturing || preparing;
    if (!preparing || ownPause?.captureId !== pendingPause.captureId ||
        ownPause?.pkg !== state.pkg || ownPause?.revision !== state.revision ||
        ownPause?.editPkg !== (profiles() ? editing() : undefined)) {
      ownPause = null;
      pauseSent = false;
    }
    $('env-open').disabled = busy;
    show($('env-count'),env.slots.length + ' / 10');
    show($('env-summary'),env.capturing ? '手机正在采集…' : preparing ? '正在暂停位置模拟…' : env.draft ? '采集完成，点此保存' :
      active ? '使用中 · ' + active : '采集定位、周边信号和网络状态');
    for (const ch of channels) {
      let description = ch.description;
      if (editing() && ch.id !== 'gps') {
        description = (state.profile.mode === 'snapshot' ? '当前使用独立快照的设置。' : '当前跟随共享配置。') +
          '手动修改无线参数请切回共享配置，或给此应用绑定其他快照。';
      } else if (state.config.wifiList && ch.id === 'wifi') {
        const selection = groupedReplay() ? env.replay : slot;
        description = (selection?.connection ? '使用快照中的 WLAN 连接信息。' : '保留实际连接信息。') +
          (selection?.wifi && slot?.wifi ? '非空扫描列表会替换成记录的 ' + slot.wifi + ' 个热点。' : '保留实际扫描结果。') +
          '编辑此通道会退出固定列表。';
      } else if (state.config.bleList && ch.id === 'ble') {
        description = Number.isInteger(slot?.ble) && slot.ble > 0 ?
          '将收到的广播映射到记录的 ' + slot.ble + ' 个设备。下方显示首个设备，编辑后退出固定列表。' :
          '未找到蓝牙设备记录，请检查当前快照。';
      } else if (ch.id === 'gps' && (state.config.wifiList || state.config.bleList)) {
        description += ' 调整定位参数会保留无线列表。';
      }
      show(ch.get('.description'),description);
    }
    if (!envPanel.open) {
      cancelPendingPause();
      return;
    }
    const message = !connected ? '连接中断，恢复后可继续。' :
      editingBase ? '有未应用的通道更改。请先关闭此窗口，应用或撤销更改。' :
      editing() && waitingForScope() ? '正在等待作用域确认。你也可以先切换到共享配置。' :
      unavailable() ? '此应用当前不在可用作用域内，请关闭窗口后恢复跟随或切换编辑对象。' :
      !shared() && !state.pkg ? '请先选择目标应用。' : '';
    $('env-block').hidden = !message;
    show($('env-block'),message);
    if (!message && preparing && !pauseSent) envMessage(ownPause || !pendingPause.captureId ?
      pendingPause.message || '正在暂停位置模拟，等待环境恢复…' : '另一端正在准备采集，请稍候。');
    else if (!message && env.capturing) $('env-message').hidden = true;
    const target = profiles() ? (editing() ? '编辑 · ' + editing() + '。绑定的快照只用于这个应用。' :
      '编辑 · 共享配置。应用快照不会替换其他应用的独立设置。') :
      shared() ? scopeSummary() + '。应用快照或恢复会影响全部共享应用。' : '目标应用 · ' + (state.label || state.pkg || '未选择');
    show($('env-target'),target + (active ? '　使用中 · ' + active : ''));
    show($('store-hint'),'采集结果暂存 5 分钟。保存后，点「' + (editing() ? '绑定' : '应用') + '」切换快照。');
    show($('env-edit-hint'),editing() ? '快照存档全局共用。绑定后仍可单独修改定位，其他项目继续使用这份快照。' :
      '修改定位参数可保留固定的无线列表。修改 WLAN 或蓝牙参数后，对应通道会退出固定列表。');
    show($('replay-hint'),editing() ? '勾选后点「绑定」，会替换该应用此前的独立配置。未勾选或未采到的项目保留真实读数。' :
      '选好项目后，点下方快照的「应用」。重新应用会替换原来的选择，未勾选或未采到的项目保留真实读数。');
    const locked = !!message || busy || env.capturing || !!pendingPause;
    $('capture').disabled = locked || state.captureProtocol !== 2;
    $('public-ip-option').hidden = !env.replay;
    $('capture-public-ip').disabled = $('capture').disabled;
    $('replay-legacy').hidden = groupedReplay();
    $('replay-options').hidden = !groupedReplay();
    $('replay-active').hidden = !slot || !groupedReplay();
    show($('replay-active'),$('replay-active').hidden ? '' : activeSummary(slot));
    for (const key of replayKeys) $('replay-' + key).disabled = locked || !groupedReplay();
    $('snapshot-motion').hidden = !supportsMotion() || !groupedReplay() || !$('replay-gps').checked || !env.slots.some(row => row.gps);
    replayMotion.lock(locked || $('snapshot-motion').hidden);
    $('env-cancel-capture').hidden = !ownPause;
    $('env-cancel-capture').disabled = busy || !connected || !!editingBase;
    show($('capture-text'),state.captureProtocol !== 2 ? '请先升级手机端信号台' :
      env.capturing ? '正在采集，请查看手机…' : preparing ? '正在等待环境恢复…' : env.draft ? '重新采集' : '采集当前环境');
    show($('saved-title'),'已保存的快照 (' + env.slots.length + '/10)');
    const signature = JSON.stringify([env.slots,env.active,editing(),state.profile?.mode,state.profile?.sharedSlot,bindings()]);
    if (slotSignature !== signature) {
      rebuildSlots(env);
      slotSignature = signature;
    }
    for (const button of $('env-slots').querySelectorAll('button')) button.disabled = button.className === 'view' ? !connected : locked;
    updatePlans(env,locked);
    $('draft-details').disabled = !connected;
    $('env-reset').disabled = locked || $('reset').disabled;
    const draft = env.draft;
    $('env-draft').hidden = !draft || captureActive;
    if (draft && !captureActive) {
      if (draft.capturedAt !== draftStamp) {
        const free = Array.from(slotBox.options).find(opt => !env.slots.some(s => s.slot === Number(opt.value)));
        slotBox.value = free?.value || '1';
        $('env-name').value = '快照 ' + envTime(draft.capturedAt).slice(5);
        if (draftStamp || captureBusy) $('env-scroll').scrollTop = 0;
        if (draftStamp && !captureBusy) envMessage('采集结果已更新，请检查后保存');
        draftStamp = draft.capturedAt;
      }
      show($('env-time'),'采集于 ' + envTime(draft.capturedAt));
      const usable = draft.gps || draft.connection || draft.wifi || draft.ble || draft.hasNetwork || draft.cells > 0;
      show($('env-details'),envDetails(draft) + (usable ? '' : '\n没有可保存的读数，请检查权限后重试。'));
      $('env-name').disabled = slotBox.disabled = locked;
      $('discard').hidden = !draft.captureId || state.captureProtocol !== 2;
      $('discard').disabled = locked;
      $('store').disabled = locked || !usable;
      showStoreAction();
    } else if (!captureActive) {
      if (draftStamp && !busy) envMessage('临时结果已失效，或在另一端保存或丢弃，请重新采集。',true);
      else if (captureBusy) envMessage('未收到采集结果，请在手机上检查权限后重试。',true);
      draftStamp = null;
    }
    captureBusy = !!env.capturing;
    if (ownPause && !pauseSent && pendingPause.ready && connected && !busy && !editingBase) {
      pauseSent = true;
      command({op:'capture',...ownPause,pause:true});
    }
  }
  function cancelPendingPause() {
    if (!ownPause || pauseSent || busy || !connected) return;
    pauseSent = true;
    command({op:'captureCancel',...ownPause});
  }
  function showStoreAction() {
    const existing = state.env.slots.some(s => s.slot === Number(slotBox.value));
    show($('store'),existing ? '覆盖保存' : '保存');
  }
  $('env-open').onclick = () => {
    if (envPanel.open) return;
    resetReplay();
    $('env-message').hidden = true;
    envPanel.showModal();
    $('env-scroll').scrollTop = 0;
    updateEnvironment();
  };
  $('env-close').onclick = () => envPanel.close();
  for (const key of replayKeys) $('replay-' + key).onchange = updateEnvironment;
  envPanel.addEventListener('close',() => {
    $('capture-public-ip').checked = false;
    cancelPendingPause();
  });
  $('capture').onclick = () => {
    const draftNote = state.env.draft ? '上次未保存的采集结果会被替换。已保存的快照不受影响。' : '';
    if (state.config.gps.on || state.profile?.anyGps) {
      envRequest('capture',{pause:true},{
        title:'暂停位置模拟并采集？', action:'暂停并采集',
        reason:'信号台会临时停用' + (shared() ? '全部应用的' : '') + '定位修改，等待几秒再采集。等待时关闭窗口会取消采集。采集完成、取消或超时后会自动恢复当前定位设置。'+draftNote
      });
    } else envRequest('capture',{},draftNote ? {
      title:'重新采集当前环境？',action:'重新采集',reason:draftNote
    } : null);
  };
  $('env-cancel-capture').onclick = () => {
    if (!ownPause || busy || !connected) return;
    pauseSent = true;
    command({op:'captureCancel',...ownPause});
  };
  $('discard').onclick = () => {
    const draft = state.env.draft;
    if (!draft?.captureId || draftStamp !== draft.capturedAt) return;
    envRequest('discard',{captureId:draft.captureId,capturedAt:draft.capturedAt},{
      title:'丢弃这次采集结果？',action:'丢弃',reason:'丢弃后需要重新采集。已保存的快照不受影响。'
    });
  };
  $('env-reset').onclick = () => envRequest(editing() ? 'follow' : 'reset');
  slotBox.onchange = showStoreAction;
  $('store').onclick = () => {
    const name = $('env-name').value.trim(), slot = Number(slotBox.value);
    if (!name || name.length > 24 || /[\x00-\x1f\x7f]/.test(name)) {
      $('env-name').focus();
      return envMessage('请填写 1 至 24 个字的快照名称。',true);
    }
    if (!draftStamp || draftStamp !== state.env.draft?.capturedAt) {
      return envMessage('采集结果已更新或失效，请检查后重试。',true);
    }
    const existing = state.env.slots.find(s => s.slot === slot);
    envRequest('store',{slot,name,capturedAt:draftStamp},existing ? {
      title:'覆盖已保存的快照？',action:'覆盖保存',
      reason:'槽位 ' + slot + ' 的“' + existing.name + '”将被“' + name + '”替换。' +
        slotWarning(slot) + '保存后需要点「' + (editing() ? '绑定' : '应用') + '」才能切换。'
    } : null);
  };

  function selectApp(app) {
    if (!picker.open || confirm.open || busy || !connected || state.capturePause?.active || state.env?.capturing) return;
    if (app.pkg === state.pkg) return picker.close();
    if (shared()) {
      if (!scopePackages(state).includes(app.pkg)) return;
      picker.close();
      return command({op:'select',pkg:app.pkg,scopeMode:true,revision:state.revision});
    }
    const previous = state;
    const select = () => {
      picker.close();
      if (shared() || previous.revision !== state.revision || previous.pkg !== state.pkg)
        return notify('应用或配置已变化，请重新选择。');
      command({op:'select',pkg:app.pkg});
    };
    if (!editingBase && !state.env?.active && !state.config.gps.fallback && !channels.some(ch => state.config[ch.id].on)) return select();
    $('confirm-title').textContent = '确认切换应用';
    $('yes').textContent = '切换';
    $('reason').textContent = '切换至“' + (app.label || app.pkg) + '”后，原应用会恢复真实数据，未保存的更改将被丢弃。';
    $('yes').onclick = () => { confirm.close(); select(); };
    confirm.showModal();
  }
  function appList() {
    const query = $('search').value.trim().toLowerCase();
    const rows = document.createDocumentFragment();
    const labels = new Map(apps.map(app => [app.pkg,app]));
    const choices = shared() ? scopePackages(state).map(pkg => labels.get(pkg) || {pkg}) : apps;
    for (const app of choices) {
      if (!(app.pkg + ' ' + (app.label || '')).toLowerCase().includes(query)) continue;
      const row = make('button','');
      const title = app.label || app.pkg;
      const identity = make('span','identity',title);
      identity.append(make('small','',app.pkg));
      row.append(make('span','app-icon',Array.from(title)[0]),identity);
      if (app.pkg === state.pkg) {
        const mark = $('launch').querySelector('svg').cloneNode(true);
        mark.querySelector('use').setAttribute('href','#mark');
        row.append(mark);
        row.setAttribute('aria-current','true');
      }
      row.onclick = () => selectApp(app);
      rows.append(row);
    }
    if (!rows.childElementCount) rows.append(make('p','',paused() ? state.scopeError : shared() && !choices.length ?
      '暂无可查看的应用。在 LSPosed 中勾选后，请返回首页刷新作用域。' : '没有找到匹配的应用'));
    $('apps').replaceChildren(rows);
    $('apps').scrollTop = 0;
  }
  let pickerRequest = 0;
  $('choose').onclick = async () => {
    if (picker.open) return;
    const current = ++pickerRequest;
    $('search').value = '';
    $('search').disabled = true;
    $('apps').replaceChildren(make('p','','正在获取应用列表…'));
    picker.showModal();
    try {
      const list = await request({op:'apps'});
      if (!picker.open || current !== pickerRequest) return;
      apps = list.apps || [];
    } catch (err) {
      if (!picker.open || current !== pickerRequest) return;
      if (!shared()) return $('apps').replaceChildren(make('p','',err.message));
      apps = [];
    }
    $('search').disabled = false;
    appList();
  };
  $('search').oninput = appList;
  $('close-picker').onclick = () => picker.close();
  $('no').onclick = () => confirm.close();
  window.onPanelBack = () => {
    if (detailPanel.open) detailPanel.close();
    else if ($('scope-help').open) $('scope-help').close();
    else if (confirm.open) confirm.close();
    else if (envPanel.open) envPanel.close();
    else if (picker.open) picker.close();
    else {
      const expanded = channels.filter(ch => !ch.editor.hidden);
      if (!expanded.length) return false;
      expanded.forEach(ch => expand(ch,false));
    }
    return true;
  };
  document.addEventListener('visibilitychange', () => schedule(0));
  window.panelWake = () => schedule(0);
  window.addEventListener('focus', window.panelWake);
  channels.forEach(build);
  poll();
})();
