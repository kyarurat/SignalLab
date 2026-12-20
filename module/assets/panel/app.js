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
    show(ch.more.querySelector('span'), open ? '收起参数' : '编辑' + ch.action);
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
    return ch.on !== !!saved.on || ch.fields.some(([key,,rule]) =>
      rule === 'boolean' ? ch.controls[key].getAttribute('aria-checked') !== String(saved[key] === true)
        : ch.controls[key].value !== String(saved[key] ?? (key === 'satelliteLimit' ? 0 : '')));
  }
  function updateDraft() {
    if (!state) return;
    const base = editingBase || state;
    const edited = channels.filter(ch => changed(ch, base.config));
    if (edited.length) editingBase = base;
    else if (editingBase) resetFields();
    const conflict = editingBase && (state.pkg !== base.pkg || state.revision !== base.revision);
    const capturePending = !!state.capturePause?.active;
    const disabled = !connected || busy || !state.pkg || capturePending;
    const markerOn = state.mockMarker !== false;
    show($('mock-marker-status'), markerOn ? '开启' : '关闭');
    $('mock-marker').setAttribute('aria-checked',String(markerOn));
    $('mock-marker').disabled = disabled || !!editingBase;
    for (const ch of channels) {
      const pending = edited.includes(ch);
      const mode = ch.get('.mode');
      mode.classList.toggle('enabled', ch.on);
      mode.classList.toggle('pending', pending);
      show(mode, pending ? (ch.on ? '待修改' : '待保存 · 关') : ch.on ? '已开启' : '原值');
      if (ch.id === 'gps') {
        const enabled = ch.controls.fallback.getAttribute('aria-checked') === 'true';
        const modified = enabled !== (base.config.gps.fallback === true);
        const status = enabled ? (!ch.on ? '需开启定位通道' : modified || !base.config.gps.on ? '待开启' : '已开启')
          : modified ? '待关闭' : '关闭';
        show($('gps-fallback-status'),status);
        if (!pending && ch.on && enabled) show(mode,markerOn ? '开启 · 含模拟' : '开启 · 模拟（无标记）');
      }
      ch.toggle.setAttribute('aria-checked', String(ch.on));
      ch.toggle.disabled = disabled;
      for (const input of Object.values(ch.controls)) input.disabled = disabled;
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
    $('apply').disabled = disabled || !!conflict;
    $('choose').disabled = $('manager').disabled = !connected || busy || capturePending;
    $('launch').disabled = disabled;
    $('reset').disabled = disabled || (!editingBase && !state.env?.active && !state.config.gps.fallback && !channels.some(ch => state.config[ch.id].on));
    updateEnvironment();
  }
  function render(data,replace) {
    if (!data.config || !channels.every(ch => data.config[ch.id])) throw new Error('配置数据不完整');
    const targetChanged = state && data.pkg !== state.pkg;
    const update = replace || !state || targetChanged || (!editingBase && data.revision !== state.revision);
    if (targetChanged && editingBase && !replace) notify('目标应用已在另一端切换，旧草稿已取消');
    state = data;
    connected = true;
    if (update) resetFields();
    $('warning').hidden = true;
    $('sync').className = 'ok';
    show($('sync'),'同步 ' + new Date().toTimeString().slice(0,8));
    show($('label'),data.label || data.pkg || '请先选择应用');
    show($('pkg'),data.pkg || '');
    show($('online'),data.online ? '已连接' : '未连接');
    $('online').classList.toggle('active',data.online);
    show($('last'), brief(data.ageMs));
    show($('scope-text'),data.online ? '已连接目标进程。以下显示它最近一次读取时的原始值和返回值。' : scopeHint);
    for (const ch of channels) {
      if (targetChanged) expand(ch,false);
      const reading = data.readings?.[ch.id];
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
      schedule(connected ? 1200 : 2400);
    }
  }
  async function command(payload) {
    if (busy || !connected) return false;
    generation++;
    busy = true;
    updateDraft();
    try {
      const result = await request(payload);
      if (payload.op === 'launch' || payload.op === 'manager') return true;
      if (['capture','store','activate','delete'].includes(payload.op) && !result.env) {
        throw new Error('请更新手机端信号台后再操作环境');
      }
      render(result,true);
      if (payload.op === 'mark') notify(state.mockMarker !== false ?
        '模拟位置标记已开启，后续模拟数据会带标记' : '模拟位置标记已关闭，后续模拟数据不再带标记');
      if (payload.op === 'store') envMessage('已保存至槽位 ' + payload.slot + '，点「应用」切换到此环境');
      if (payload.op === 'delete') envMessage('已删除槽位 ' + payload.slot + ' 的环境');
      if (payload.op === 'captureCancel') envMessage('已取消采集并恢复位置模拟');
      if (payload.op === 'activate' || payload.op === 'reset') envPanel.close();
      if (payload.op === 'activate') notify('已切换至槽位 ' + payload.slot + '，下次读取生效');
      if (payload.op === 'reset') notify('已恢复全部通道，下次读取将返回原值');
      if (payload.op === 'apply') notify(state.online ? '已保存，下次读取生效' : '已保存，等待目标应用连接');
      if (payload.op === 'select') notify('已切换应用，请确认 LSPosed 作用域');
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
    const config = {};
    for (const ch of channels) {
      config[ch.id] = {on:ch.on};
      for (const field of ch.fields) {
        config[ch.id][field[0]] = validate(ch,field);
      }
    }
    const invalid = document.querySelector('input[aria-invalid=true]');
    if (invalid) {
      expand(channels.find(ch => ch.card.contains(invalid)), true);
      invalid.focus();
      invalid.scrollIntoView({block:'center'});
      return;
    }
    command({op:'apply',pkg:state.pkg,revision:state.revision,config});
  };
  $('reset').onclick = () => command({op:'reset',pkg:state.pkg,revision:state.revision});
  $('launch').onclick = () => command({op:'launch',pkg:state.pkg});
  $('mock-marker').onclick = () => {
    if (!state || busy || !connected || editingBase) return;
    command({op:'mark',pkg:state.pkg,revision:state.revision,mockMarker:state.mockMarker === false});
  };
  $('manager').textContent = '作用域设置';
  $('manager').onclick = () => $('scope-help').showModal();
  $('close-help').onclick = () => $('scope-help').close();
  $('open-manager').onclick = () => { $('scope-help').close(); command({op:'manager'}); };
  if (!window.Signal) {
    $('open-manager').textContent = '用 Root 打开管理器';
    $('manager-info').hidden = false;
  }

  // Keep the user's name and slot selection intact while polling, even during IME input.
  let slotSignature, draftStamp, captureBusy = false, captureClaimedRevision = -1;
  const slotBox = $('env-slot');
  const slotName = n => String(n).padStart(2,'0');
  const envTime = at => {
    const d = new Date(at);
    return d.getFullYear() + '-' + slotName(d.getMonth()+1) + '-' + slotName(d.getDate()) +
      ' ' + slotName(d.getHours()) + ':' + slotName(d.getMinutes());
  };
  const envDetails = item => [
    item.gps ? '有定位' : '无定位',
    (item.connection ? '已连 WLAN' : '未连 WLAN'),
    item.wifi + ' 个热点',
    item.ble + ' 个 BLE'
  ].join(' · ');
  function envMessage(text,problem = false) {
    if (!envPanel.open) return notify(text);
    const bar = $('env-message');
    show(bar,text);
    bar.classList.toggle('problem',problem);
    bar.hidden = false;
  }
  function envRequest(op, fields = {}, prompt) {
    if (busy || !connected || editingBase || !state?.env || state.env.capturing || state.capturePause?.active) return;
    const payload = {op,pkg:state.pkg,revision:state.revision,...fields};
    if (!prompt) {
      $('env-message').hidden = true;
      return command(payload);
    }
    const original = JSON.stringify([state.env.slots,state.env.draft?.capturedAt]);
    $('confirm-title').textContent = prompt.title;
    $('reason').textContent = prompt.reason;
    $('yes').textContent = prompt.action;
    $('yes').onclick = () => {
      confirm.close();
      if (busy || !connected || editingBase || state.pkg !== payload.pkg ||
          state.revision !== payload.revision || !state.env || state.env.capturing ||
          JSON.stringify([state.env.slots,state.env.draft?.capturedAt]) !== original) {
        envMessage('环境或连接已变化，请检查后重试',true);
        return;
      }
      $('env-message').hidden = true;
      command(payload);
    };
    confirm.showModal();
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
      if (current) heading.append(make('span','slot-active','使用中'));
      const buttons = make('div','env-actions');
      const remove = make('button','remove','删除');
      remove.setAttribute('aria-label','删除槽位 ' + slot + ' 的环境');
      remove.onclick = () => envRequest('delete',{slot},{
        title:'删除已保存的环境？', action:'删除',
        reason:'将删除槽位 ' + slot + ' 的“' + item.name + '”。' +
          (current ? '当前正使用此环境，删除会恢复所有通道。' : '') + '删除后无法恢复。'
      });
      const use = make('button','use',current ? '重新应用' : '应用');
      use.setAttribute('aria-label',use.textContent + '槽位 ' + slot + ' 的环境');
      use.onclick = () => envRequest('activate',{slot});
      buttons.append(remove,use);
      row.append(heading,make('p','slot-date','保存于 ' + envTime(item.savedAt)),
        make('p','slot-desc',envDetails(item)),buttons);
      rows.append(row);
    }
    if (!env.slots.length) rows.append(make('p','env-empty','还没有保存环境，最多可保存 10 组。'));
    slotBox.replaceChildren(options);
    slotBox.value = String(previous || firstFree || 1);
    $('env-slots').replaceChildren(rows);
  }
  function updateEnvironment() {
    const env = state.env;
    $('env-open').hidden = !Array.isArray(env?.slots);
    if ($('env-open').hidden) {
      if (envPanel.open) envPanel.close();
      return;
    }
    const slot = env.slots.find(s => s.slot === env.active);
    const active = env.active ? slotName(env.active) + ' · ' + (env.activeName || slot?.name || '使用中') : '';
    const pendingPause = state.capturePause?.active ? state.capturePause : null;
    const preparing = !!pendingPause && !env.capturing;
    const captureActive = env.capturing || preparing;
    $('env-open').disabled = busy;
    show($('env-count'),env.slots.length + ' / 10');
    show($('env-summary'),env.capturing ? '手机正在采集…' : preparing ? '正在暂停位置模拟…' : env.draft ? '采集完成，点此保存' :
      active ? '使用中 · ' + active : '采集、保存与切换环境');
    for (const ch of channels) {
      let description = ch.description;
      if (state.config.wifiList && ch.id === 'wifi') {
        description = (slot?.connection ? '已固定连接信息。' : '未记录连接信息，保留实际连接。') +
          (slot?.wifi ? '非空扫描列表会替换成记录的 ' + slot.wifi + ' 个热点。' : '未记录热点，保留实际扫描结果。') +
          '编辑此通道会退出固定列表。';
      } else if (state.config.bleList && ch.id === 'ble') {
        description = '将收到的广播映射到记录的 ' + slot?.ble + ' 个设备。下方显示首个设备，编辑后退出固定列表。';
      } else if (ch.id === 'gps' && (state.config.wifiList || state.config.bleList)) {
        description += ' 调整定位参数会保留无线列表。';
      }
      show(ch.get('.description'),description);
    }
    if (!envPanel.open) return;
    const message = !connected ? '连接中断，恢复后可继续。' :
      editingBase ? '有未应用的通道更改。请先关闭此窗口，应用或撤销更改。' :
      !state.pkg ? '请先选择目标应用。' : '';
    $('env-block').hidden = !message;
    show($('env-block'),message);
    if (!message && preparing) envMessage(pendingPause.message || '正在暂停位置模拟，等待环境恢复…');
    else if (!message && env.capturing) $('env-message').hidden = true;
    show($('env-target'),'目标应用 · ' + (state.label || state.pkg) + (active ? '　使用中 · ' + active : ''));
    const locked = !!message || busy || env.capturing || !!pendingPause;
    $('capture').disabled = locked;
    $('env-cancel-capture').hidden = !preparing;
    $('env-cancel-capture').disabled = busy || !connected || !!editingBase;
    show($('capture-text'),env.capturing ? '正在采集，请查看手机…' : preparing ? '正在等待环境恢复…' : env.draft ? '重新采集' : '采集当前环境');
    show($('saved-title'),'已保存的环境 (' + env.slots.length + '/10)');
    const signature = JSON.stringify([env.slots,env.active]);
    if (slotSignature !== signature) {
      rebuildSlots(env);
      slotSignature = signature;
    }
    for (const button of $('env-slots').querySelectorAll('button')) button.disabled = locked;
    $('env-reset').disabled = locked || $('reset').disabled;
    const draft = env.draft;
    $('env-draft').hidden = !draft || captureActive;
    if (draft && !captureActive) {
      if (draft.capturedAt !== draftStamp) {
        const free = Array.from(slotBox.options).find(opt => !env.slots.some(s => s.slot === Number(opt.value)));
        slotBox.value = free?.value || '1';
        $('env-name').value = '环境 ' + envTime(draft.capturedAt).slice(5);
        if (draftStamp || captureBusy) $('env-scroll').scrollTop = 0;
        if (draftStamp && !captureBusy) envMessage('采集结果已更新，请检查后保存');
        draftStamp = draft.capturedAt;
      }
      show($('env-time'),'采集于 ' + envTime(draft.capturedAt));
      show($('env-details'),envDetails(draft));
      $('env-name').disabled = slotBox.disabled = locked;
      $('store').disabled = locked || !(draft.gps || draft.connection || draft.wifi || draft.ble);
      if (draft && $('store').disabled && !locked) show($('env-details'),'未获取到信号，请在手机上检查权限和定位开关后重试。');
      showStoreAction();
    } else if (!captureActive) {
      if (draftStamp && !busy) envMessage('临时结果已失效或在另一端保存，请重新采集。',true);
      else if (captureBusy) envMessage('未收到采集结果，请在手机上检查权限后重试。',true);
      draftStamp = null;
    }
    captureBusy = !!env.capturing;
    if (preparing && pendingPause.ready && connected && !busy && !editingBase
        && captureClaimedRevision !== state.revision) {
      captureClaimedRevision = state.revision;
      command({op:'capture',pkg:state.pkg,revision:state.revision,pause:true})
        .then(ok => { if (!ok) captureClaimedRevision = -1; });
    }
  }
  function showStoreAction() {
    const existing = state.env.slots.some(s => s.slot === Number(slotBox.value));
    show($('store'),existing ? '覆盖保存' : '保存');
  }
  $('env-open').onclick = () => {
    $('env-message').hidden = true;
    envPanel.showModal();
    $('env-scroll').scrollTop = 0;
    updateEnvironment();
  };
  $('env-close').onclick = () => envPanel.close();
  $('capture').onclick = () => {
    const draftNote = state.env.draft ? '上次未保存的采集结果会被替换。已保存的环境不受影响。' : '';
    if (state.config.gps.on) {
      envRequest('capture',{pause:true},{
        title:'暂停位置模拟并采集？', action:'暂停并采集',
        reason:'当前已开启卫星定位修改。采集前会临时停用并等待几秒，确认目标应用恢复原环境后再开始采集；采集结束后会自动恢复当前定位设置。'+draftNote
      });
    } else envRequest('capture',{},draftNote ? {
      title:'重新采集当前环境？',action:'重新采集',reason:draftNote
    } : null);
  };
  $('env-cancel-capture').onclick = () => {
    if (!state.capturePause?.active || busy || !connected) return;
    command({op:'captureCancel',pkg:state.pkg,revision:state.revision});
  };
  $('env-reset').onclick = () => envRequest('reset');
  slotBox.onchange = showStoreAction;
  $('store').onclick = () => {
    const name = $('env-name').value.trim(), slot = Number(slotBox.value);
    if (!name || name.length > 24 || /[\x00-\x1f\x7f]/.test(name)) {
      $('env-name').focus();
      return envMessage('请填写 1 至 24 个字的环境名称。',true);
    }
    if (!draftStamp || draftStamp !== state.env.draft?.capturedAt) {
      return envMessage('采集结果已更新或失效，请检查后重试。',true);
    }
    const existing = state.env.slots.find(s => s.slot === slot);
    envRequest('store',{slot,name,capturedAt:draftStamp},existing ? {
      title:'覆盖已保存的环境？',action:'覆盖保存',
      reason:'槽位 ' + slot + ' 的“' + existing.name + '”将被“' + name + '”替换。' +
        (state.env.active===slot ? '覆盖当前环境将恢复所有通道。' : '') + '保存后需要点「应用」才能切换。'
    } : null);
  };

  function selectApp(app) {
    if (app.pkg === state.pkg) return picker.close();
    const select = () => {
      picker.close();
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
    for (const app of apps) {
      if (!(app.pkg + ' ' + app.label).toLowerCase().includes(query)) continue;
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
    if (!rows.childElementCount) rows.append(make('p','','没有找到匹配的应用'));
    $('apps').replaceChildren(rows);
    $('apps').scrollTop = 0;
  }
  $('choose').onclick = async () => {
    $('search').value = '';
    $('search').disabled = true;
    $('apps').replaceChildren(make('p','','正在获取应用列表…'));
    picker.showModal();
    try {
      const list = await request({op:'apps'});
      apps = list.apps;
      $('search').disabled = false;
      appList();
    } catch (err) { $('apps').replaceChildren(make('p','',err.message)); }
  };
  $('search').oninput = appList;
  $('close-picker').onclick = () => picker.close();
  $('no').onclick = () => confirm.close();
  window.onPanelBack = () => {
    if ($('scope-help').open) $('scope-help').close();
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
