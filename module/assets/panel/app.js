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
    if (ch.id === 'gps') {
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
    const capturePending = !!state.capturePause?.active || !!state.env?.capturing;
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
        ch.map.disabled = disabled || !state.config.gps.on;
        show(ch.map, pending ? '应用更改后选点' : '地图选点');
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
    if (!state || targetChanged) {
      $('capture-public-ip').checked = false;
      for (const key of ['full',...Object.keys(replayFields)]) {
        const option = $('replay-' + key);
        option.checked = option.defaultChecked;
      }
    }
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
        ownPause = {captureId:result.capturePause.captureId,pkg:result.pkg,revision:result.revision};
      }
      render(result,true);
      if (payload.op === 'mark') notify(state.mockMarker !== false ?
        '模拟位置标记已开启，后续模拟数据会带标记' : '模拟位置标记已关闭，后续模拟数据不再带标记');
      if (payload.op === 'store') envMessage('已保存至槽位 ' + payload.slot + '，点「应用」切换到此快照');
      if (payload.op === 'delete') envMessage('已删除槽位 ' + payload.slot + ' 的快照');
      if (payload.op === 'captureCancel') envMessage('已取消采集并恢复位置模拟');
      if (payload.op === 'discard') envMessage('已丢弃本次采集结果');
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
  $('manager').onclick = () => $('scope-help').showModal();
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
  const replayFields = {cells:'基站',transport:'网络类型和状态',ip:'本机 IP',
    publicIp:'公网 IP',dns:'DNS',link:'接口、MTU、网关和路由'};
  const extendedReplay = () => typeof state.env?.replay?.full === 'boolean';
  const replayKeys = () => extendedReplay() ? Object.keys(replayFields) : ['cells','transport','ip'];
  const isProbe = () => state.pkg === 'top.kyarurat.signalprobe';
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
    const flags = slot && isProbe() && state.env.replay;
    const keys = replayKeys();
    const enabled = keys.filter(key => flags?.[key]);
    for (const key of ['cells','network']) {
      const active = key === 'cells' ? enabled.includes('cells') : enabled.some(k => k !== 'cells');
      const mode = $(key + '-mode');
      show(mode,active ? '探针回放' : flags?.full ? '无记录' : '只读');
      mode.classList.toggle('playing',active);
    }
    show($('active-cells'),slot ? cellSummary(slot.cells,slot.cellStatus) || '无记录' : '未应用');
    show($('active-network'),slot ? networkSummary(slot) || '无记录' : '未应用');
    $('live-details').disabled = $('active-details').disabled = !connected;
    $('active-details').hidden = !slot;
    if (slot) show($('active-details'),'快照 ' + slotName(slot.slot) + ' · 查看详情');
    const names = list => list.map(k => replayFields[k]).join('、');
    const disabled = keys.filter(key => !enabled.includes(key));
    show($('snapshot-modes-title'),!isProbe() ? '基站和网络仅供查看' :
      enabled.length ? (flags.full ? '完整回放' : '探针回放') + ' · ' + enabled.length + ' 项基站和网络读数' :
      flags?.full ? '完整回放 · 没有基站和网络读数' : '基站和网络未回放');
    show($('snapshot-modes-text'),!isProbe() ? '只有选择同签名的信号探针并应用快照，才能回放基站和网络。' :
      (enabled.length ? '探针回放 · ' + names(enabled) + '\n' : '') +
      (disabled.length ? '只读或未采集 · ' + names(disabled) + '\n' : '') +
      '在「环境快照」中选择回放项目并应用。手机实际的网络连接不变。');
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
    parts.append(detailGroup('基站',data.cells && radio,items));
    const net = detailGroup('网络',data.network);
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
    if (busy || !connected || editingBase || !state?.env || state.env.capturing || state.capturePause?.active) return;
    const payload = {op,pkg:state.pkg,revision:state.revision,...fields};
    if (op === 'capture' && state.env.draft) payload.replaceCaptureId = state.env.draft.captureId;
    if (op === 'capture' && state.env.replay) payload.publicIp = $('capture-public-ip').checked;
    if (op === 'activate' && state.env.replay && isProbe()) {
      const full = extendedReplay() && $('replay-full').checked;
      payload.replay = extendedReplay() ? {full} : {};
      for (const key of replayKeys()) payload.replay[key] = full || $('replay-' + key).checked;
    }
    if (!prompt) {
      $('env-message').hidden = true;
      return command(payload);
    }
    const original = JSON.stringify([state.env.slots,state.env.draft]);
    $('confirm-title').textContent = prompt.title;
    $('reason').textContent = prompt.reason;
    $('yes').textContent = prompt.action;
    $('yes').onclick = () => {
      confirm.close();
      if (busy || !connected || editingBase || state.pkg !== payload.pkg ||
          state.revision !== payload.revision || !state.env || state.env.capturing ||
          JSON.stringify([state.env.slots,state.env.draft]) !== original) {
        envMessage('快照或连接已变化，请检查后重试',true);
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
      remove.setAttribute('aria-label','删除槽位 ' + slot + ' 的快照');
      remove.onclick = () => envRequest('delete',{slot},{
        title:'删除已保存的快照？', action:'删除',
        reason:'将删除槽位 ' + slot + ' 的“' + item.name + '”。' +
          (current ? '当前正使用此快照，删除会恢复所有通道。' : '') + '删除后无法恢复。'
      });
      const use = make('button','use',current ? '重新应用' : '应用');
      use.id = 'slot-use-' + slot;
      use.setAttribute('aria-label',use.textContent + '槽位 ' + slot + ' 的快照');
      use.onclick = () => envRequest('activate',{slot});
      const view = make('button','view','查看详情');
      view.id = 'slot-details-' + slot;
      view.setAttribute('aria-label','查看槽位 ' + slot + ' 的快照详情');
      view.setAttribute('aria-haspopup','dialog');
      view.setAttribute('aria-controls','snapshot-details');
      view.onclick = () => openDetails(slot);
      buttons.append(remove,view,use);
      row.append(heading,make('p','slot-date','保存于 ' + envTime(item.savedAt)),
        make('p','slot-desc',envDetails(item)),buttons);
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
        ownPause?.pkg !== state.pkg || ownPause?.revision !== state.revision) {
      ownPause = null;
      pauseSent = false;
    }
    $('env-open').disabled = busy;
    show($('env-count'),env.slots.length + ' / 10');
    show($('env-summary'),env.capturing ? '手机正在采集…' : preparing ? '正在暂停位置模拟…' : env.draft ? '采集完成，点此保存' :
      active ? '使用中 · ' + active : '采集定位、周边信号和网络状态');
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
    if (!envPanel.open) {
      cancelPendingPause();
      return;
    }
    const message = !connected ? '连接中断，恢复后可继续。' :
      editingBase ? '有未应用的通道更改。请先关闭此窗口，应用或撤销更改。' :
      !state.pkg ? '请先选择目标应用。' : '';
    $('env-block').hidden = !message;
    show($('env-block'),message);
    if (!message && preparing && !pauseSent) envMessage(ownPause || !pendingPause.captureId ?
      pendingPause.message || '正在暂停位置模拟，等待环境恢复…' : '另一端正在准备采集，请稍候。');
    else if (!message && env.capturing) $('env-message').hidden = true;
    show($('env-target'),'目标应用 · ' + (state.label || state.pkg) + (active ? '　使用中 · ' + active : ''));
    const locked = !!message || busy || env.capturing || !!pendingPause;
    $('capture').disabled = locked || state.captureProtocol !== 2;
    $('public-ip-option').hidden = $('network-privacy').hidden = !env.replay;
    show($('public-ip-hint'),'勾选后，手机会访问 api64.ipify.org 查询出口 IP。' +
      (extendedReplay() ? '仅信号探针可回放此读数。' : '结果只供对照，不参与回放。'));
    $('capture-public-ip').disabled = $('capture').disabled;
    $('probe-replay').hidden = !env.replay || !isProbe();
    if (!$('probe-replay').hidden) {
      const keys = replayKeys();
      const extended = extendedReplay();
      $('replay-all').hidden = !extended;
      $('replay-full').disabled = locked;
      $('replay-custom').hidden = extended && $('replay-full').checked;
      show($('transport-label'),extended ? '网络类型、连接状态、验证和计费' : '网络类型');
      for (const key of ['publicIp','dns','link']) $(key + '-option').hidden = !extended;
      for (const key of keys) $('replay-' + key).disabled = locked;
      const enabled = keys.filter(key => env.replay[key]).map(key => replayFields[key]);
      $('replay-active').hidden = !env.active;
      show($('replay-active'),(env.replay.full ? '完整回放 · ' : '') +
        (enabled.length ? '正在回放 · ' + enabled.join('、') :
          env.replay.full ? '快照中没有基站和网络读数，不补入实时值' : '基站和网络均使用实时读数'));
    }
    $('env-cancel-capture').hidden = !ownPause;
    $('env-cancel-capture').disabled = busy || !connected || !!editingBase;
    show($('capture-text'),state.captureProtocol !== 2 ? '请先升级手机端信号台' :
      env.capturing ? '正在采集，请查看手机…' : preparing ? '正在等待环境恢复…' : env.draft ? '重新采集' : '采集当前环境');
    show($('saved-title'),'已保存的快照 (' + env.slots.length + '/10)');
    const signature = JSON.stringify([env.slots,env.active]);
    if (slotSignature !== signature) {
      rebuildSlots(env);
      slotSignature = signature;
    }
    for (const button of $('env-slots').querySelectorAll('button')) button.disabled = button.className === 'view' ? !connected : locked;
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
    $('env-message').hidden = true;
    envPanel.showModal();
    $('env-scroll').scrollTop = 0;
    updateEnvironment();
  };
  $('env-close').onclick = () => envPanel.close();
  $('replay-full').onchange = updateEnvironment;
  envPanel.addEventListener('close',() => {
    $('capture-public-ip').checked = false;
    cancelPendingPause();
  });
  $('capture').onclick = () => {
    const draftNote = state.env.draft ? '上次未保存的采集结果会被替换。已保存的快照不受影响。' : '';
    if (state.config.gps.on) {
      envRequest('capture',{pause:true},{
        title:'暂停位置模拟并采集？', action:'暂停并采集',
        reason:'信号台会临时停用定位修改，等待几秒再采集。等待时关闭窗口会取消采集。采集完成、取消或超时后会自动恢复当前定位设置。'+draftNote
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
  $('env-reset').onclick = () => envRequest('reset');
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
        (state.env.active===slot ? '覆盖当前快照将恢复所有通道。' : '') + '保存后需要点「应用」才能切换。'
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
