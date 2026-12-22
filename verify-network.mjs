// Same-signer SignalProbe on a real phone. Never log raw readings or point probes at saved endpoints.
import {randomUUID} from 'node:crypto';
import {pathToFileURL} from 'node:url';
import {isDeepStrictEqual} from 'node:util';
import assert from 'node:assert/strict';
import * as live from './test-device.mjs';

const basic=['gps','connection','wifi','ble','cells'];
const advanced=['operator','transport','metered','ip'];
const groups=[...basic,...advanced];
const allOff=Object.fromEntries(groups.map(k=>[k,false]));
const allOn=Object.fromEntries(groups.map(k=>[k,true]));
const summaryFlags=['gps','connection','hasOperator','hasTransport','hasMetered','hasNetwork','hasIp','hasPublicIp','hasDns','hasLink'];
const counts=['cells','wifi','ble'];
const bool=v=>v==='true' || v==='false';
const count=v=>/^\d+$/.test(v);

function checkSummary(record) {
  for(const key of ['snapshot','data','network','addresses','dns','gateways','routes','iface','publicIp','items',
    'lat','lon','ssid','bssid','address','operator','mcc','mnc','pci','id','area'])
    assert(!Object.hasOwn(record,key),'摘要包含敏感详情');
  assert(!Object.values(record).some(value=>value!==null && typeof value==='object'),'摘要包含原始对象或数组');
  for(const key of summaryFlags)assert(typeof record[key]==='boolean','摘要开关缺失 '+key);
  for(const key of counts)assert(Number.isSafeInteger(record[key]) && record[key]>=0,'摘要数量无效 '+key);
}

function checkSelection(s,record,replay) {
  assert(s.env.replayVersion===2 && s.env.active===(record?.slot??0),'快照版本或槽位不符');
  const available=record && {gps:record.gps,connection:record.connection,wifi:record.wifi>0,ble:record.ble>0,
    cells:record.cells>0,operator:record.hasOperator,transport:record.hasTransport,
    metered:record.hasMetered,ip:record.networkStatus==='ok' && record.networkAvailable && record.hasIp};
  const selected=replay?.version===2 ? replay : {};
  const flags=s.env.replay;
  assert(flags && Object.keys(flags).length===groups.length,'回放中含有未知或只读配置');
  for(const key of groups) {
    const expected=!!available?.[key] && (selected[key]??basic.includes(key));
    assert(flags[key]===expected,'回放设置未按勾选项或快照实际内容生效 '+key);
  }
  assert(s.config.gps.on===flags.gps && s.config.ble.on===flags.ble &&
      s.config.wifi.on===(flags.connection || flags.wifi),'基础通道未按快照选项生效');
}

function checkReplay(f,s,record) {
  assert(f.replayVersion==='2' && f.confirmed==='true','探针未确认当前版本');
  for(const key of groups)assert(f[key]===String(s.env.replay[key]),'探针回放开关不符 '+key);
  for(const key of ['dnsReplay','link','publicIp','full'])assert(f[key]==='false','启用了只读或旧版回放 '+key);
  for(const key of ['savedCells','savedWifi','savedBle','savedAddresses','savedDns','shownCells','shownAddresses'])
    assert(count(f[key]),'缺少快照计数 '+key);
  assert(f.savedWifi===String(record?.wifi??0) && f.savedBle===String(record?.ble??0) &&
    f.savedGps===String(!!record?.gps) && f.savedConnection===String(!!record?.connection) &&
    f.savedStatus===(record?.networkStatus||'none') && f.savedCells===String(record?.cells??0) &&
    f.savedPublicIp===String(!!record?.hasPublicIp) && (+f.savedAddresses>0)===!!record?.hasIp &&
    (+f.savedDns>0)===!!record?.hasDns && f.savedLink===String(!!record?.hasLink),
    '探针快照与存档摘要不一致或退出后仍有存档数据');
}

// The controller process supplies a separate reference. The probe reports its own real API
// observations after the selected hooks, including any mismatches or missing radio samples.
function checkReadings(f,record,reference,{offline,requireWifi,compare}) {
  assert(f.liveReady==='true','无法取得信号台的独立实时对照');
  for(const key of ['liveWifi','liveAvailable','liveTransportPresent','liveMeteredPresent','liveLink',
      'shownWifi','available','validated'])assert(bool(f[key]),'缺少网络状态 '+key);
  for(const key of ['liveAddresses','liveCells','liveDns'])assert(count(f[key]),'缺少实时计数 '+key);
  assert(f.liveAvailable===String(!offline) && f.liveAvailable===f.available &&
    f.networkStatus===(offline?'offline':'ok'),'探针和信号台的实际网络状态与测试模式不符');
  if(requireWifi)assert(f.liveWifi==='true' && +f.liveAddresses>0,'信号台未连接 WLAN，请检查应用联网权限');
  if(reference)assert(f.liveWifi===reference.liveWifi && f.liveAvailable===reference.liveAvailable &&
    (+f.liveAddresses>0)===(+reference.liveAddresses>0),'实际网络与回放前不一致');
  assert(f.shownAddresses===f.liveAddresses,'回放改变了实际链路上的地址条数');
  const expectedWifi=f.transport==='true' && f.liveTransportPresent==='true' && !offline
    ? record.networkType.split('+').includes('WIFI') : f.liveWifi==='true';
  assert(f.shownWifi===String(expectedWifi),'应用读取的 WLAN 类型与勾选项不符');

  const unverified=[];
  const required={status:true,dns:+f.liveDns>0,link:f.liveLink==='true',transport:f.liveTransportPresent==='true',
    metered:f.liveMeteredPresent==='true',
    // An older comparison slot may contain only a different IP family or link-local class.
    ip:+f.liveAddresses>0 && !(f.ip==='true' && record?.slot===compare)};
  for(const key of [...Object.keys(required),'cells','operator']){
    const match=f[key+'Match'];
    assert(['true','false','unknown'].includes(match),'缺少 API 对照结果 '+key);
    if(match==='true')continue;
    assert(match==='unknown' && !required[key],'探针 API 读数与预期不符 '+key);
    if(f[key]==='true' || key==='dns' || key==='link')unverified.push(key);
  }
  return unverified;
}

function checkConnectivity(tested,baseline,report) {
  assert(['dns','https','ipv4','ipv6'].every(k=>['ok','fail','missing','timeout'].includes(tested[k])) &&
    /^(?:-1|\d{1,3})$/.test(tested.httpCode),'探针联网结果格式不符');
  for(const [host,result] of [['www.baidu.com',tested.first],['www.qq.com',tested.second]]) {
    assert(/^(ok|fail|timeout),(ok|fail|timeout),(?:-1|\d{1,3}),(ok|fail|timeout|missing),(ok|fail|timeout|missing)$/.test(result),
      '缺少分站结果，请更新信号探针');
    const [dns,https,code,ipv4,ipv6]=result.split(',');
    if(dns!=='ok' || https!=='ok' || ipv4!=='ok' || ipv6!=='ok')
      report('  '+host+'  DNS='+dns+'  HTTPS='+https+' ('+code+')  IPv4='+ipv4+'  IPv6='+ipv6);
  }
  assert(tested.dns==='ok' && tested.https==='ok' && +tested.httpCode>=200 && +tested.httpCode<400,
    '实际网络的域名解析或 HTTPS 请求失败，请检查系统联网权限和网络');
  assert(tested.ipv4==='ok' || tested.ipv6==='ok','两个地址族都无法建立 TCP 连接');
  for(const family of ['ipv4','ipv6'])assert(baseline?.[family]!=='ok' || tested[family]==='ok',family+' 连接较基线异常');
}

export async function verifyNetwork(device=live, options=process.argv.slice(2), report=console.log) {
  const {activity,pkg,launch,finish,request,shell,idle,until}=device;
  const publicIp=options.includes('--public-ip');
  const requireWifi=options.includes('--wifi');
  const offline=options.includes('--offline');
  assert(options.every(v=>['--public-ip','--wifi','--offline'].includes(v) || /^--compare-slot=(10|[1-9])$/.test(v)),
      '支持 --public-ip、--wifi、--offline、--compare-slot=1 至 10');
  assert(!offline || (!publicIp && !requireWifi),'离线测试不能要求 WLAN 或查询公网 IP');
  const compare=Number(options.find(v=>v.startsWith('--compare-slot='))?.split('=')[1]||0);
  const base=await idle({requireMarker:true});
  assert(base.captureProtocol===2 && base.env.replayVersion===2,'请先升级手机端信号台、探针和 Web 服务');
  checkSelection(base);
  const slot=Array.from({length:10},(_,i)=>i+1).find(i=>!base.env.slots.some(v=>v.slot===i));
  assert(slot,'需要一个空槽位，不会覆盖现有快照');
  const comparison=base.env.slots.find(v=>v.slot===compare);
  if(compare)assert(comparison?.hasNetwork,'请选择一份已经保存了网络信息的快照');
  base.env.slots.forEach(checkSummary);
  const captureId=randomUUID(),name='联网自检 '+captureId.slice(0,8);
  let s=base, owned=false, baseline, capturedAt;
  const conflict='快照或设置已被其他操作更改，停止自动操作';
  async function change(op,fields={}) {
    s=await request(op,{revision:s.revision,...fields});
  }
  async function ownedState() {
    const r=await request('state');
    assert(r.revision===s.revision && r.mockMarker===true && !r.capturePause?.active &&
      (!r.env.capturing || r.env.captureId===captureId) &&
      (!r.env.draft || (r.env.draft.captureId===captureId && (!capturedAt || r.env.draft.capturedAt===capturedAt))),
      conflict);
    assert(!owned || r.env.slots.some(x=>x.slot===slot && x.name===name && x.capturedAt===capturedAt),conflict);
    return r;
  }
  function diagnostic() {
    const lines=shell('dumpsys','activity',activity).split(/\r?\n/).map(x=>x.trim());
    if(!lines.some(x=>x.startsWith('PROBE_STATUS active=true selftest=false')))return;
    const row=lines.find(x=>x.startsWith('PROBE_NETWORK ready=true linked=true '));
    if(!row)return;
    const f=Object.fromEntries(row.split(/\s+/).slice(1).map(x=>x.split('=')));
    assert(f.replayVersion==='2','请升级信号探针');
    if(+f.revision!==s.revision || +f.slot!==s.env.active || f.confirmed!=='true' || f.liveReady!=='true')return;
    return f;
  }
  async function observe(phase,record) {
    const f=await until(()=>{
      const v=diagnostic();
      return v?.state==='idle' && v;
    },'探针未确认当前配置或独立实时对照不可用，请检查两款应用版本、签名和作用域',18000);
    checkReplay(f,s,record);
    const skipped=checkReadings(f,record,baseline,{offline,requireWifi,compare});
    const observed=await ownedState();
    assert(observed.online,'LSPosed 目标未连接');
    let outcome='未发起联网检测';
    if(!offline) {
      // Probe only the app's normal, live network. Never use a saved address as a target.
      shell('am','broadcast','-a',pkg+'.NETWORK_CHECK','-p',pkg);
      const tested=await until(()=>{
        const v=diagnostic();
        return v?.state==='done' && v;
      },'探针未完成新的联网检测，请保持网络页在前台',23000);
      checkReplay(tested,s,record);
      skipped.push(...checkReadings(tested,record,f,{offline,requireWifi,compare}));
      checkConnectivity(tested,baseline,report);
      baseline??=tested;
      outcome='DNS='+tested.dns+'  HTTPS='+tested.https+' ('+tested.httpCode+')  IPv4='+tested.ipv4+'  IPv6='+tested.ipv6;
    } else baseline??=f;
    report(phase+'  实际WLAN='+f.liveWifi+'  应用WLAN='+f.shownWifi+
      '  生效选项='+(groups.filter(key=>s.env.replay[key]).join(',')||'无')+'  '+outcome);
    if(skipped.length)report('  无法核对的读数  '+[...new Set(skipped)].join('、'));
  }
  async function activate(record,replay) {
    await change('activate',{slot:record.slot,replay});
    checkSelection(s,record,replay);
  }
  async function cleanup() {
    const state=await until(async()=>{const r=await ownedState();return !r.env.capturing && r;},
      '测试采集仍在进行，请在手机上确认',live.captureTimeout);
    try {
      if(state.env.draft)await change('discard',{captureId,capturedAt:state.env.draft.capturedAt});
    } finally {
      // Never delete a comparison slot, even if its check failed.
      if(s.env.active)await change('reset');
      if(owned){
        await change('delete',{slot});
        owned=false;
      }
      if(!isDeepStrictEqual(s.config,base.config))await change('apply',{config:base.config});
    }
    const end=await ownedState();
    assert(!end.env.draft && !end.env.active && isDeepStrictEqual(end.env.replay,base.env.replay) &&
      isDeepStrictEqual(end.env.slots,base.env.slots) &&
      isDeepStrictEqual(end.config,base.config),'清理后状态与测试前不一致');
  }
  try {
    launch('--ez','networkcheck','true');
    await observe('回放前');
    await change('capture',{captureId,publicIp});
    assert(s.env.capturing && s.env.captureId===captureId);
    const ready=await until(async()=>{const r=await ownedState();return !r.env.capturing && r;},'采集超时',live.captureTimeout);
    const draft=ready.env.draft;
    assert(draft?.captureId===captureId && draft.hasNetwork,'没有采集到应用可见的网络状态');
    capturedAt=draft.capturedAt;
    checkSummary(draft);
    assert(offline ? draft.networkStatus==='offline' && !draft.hasIp && !draft.hasDns && !draft.hasLink &&
      !draft.hasTransport && !draft.hasMetered : draft.networkStatus==='ok' && draft.hasIp && draft.hasMetered,
      '信号台与探针的联网状态不一致，请检查两款应用的联网权限');
    if(requireWifi)assert(draft.hasTransport && draft.networkType.split('+').includes('WIFI'),'未记录 WLAN');
    if(!publicIp)assert(!draft.hasPublicIp && !draft.publicIpStatus,'未勾选时不应查询公网 IP');
    if(publicIp)assert(['ok','error','offline','invalid','timeout'].includes(draft.publicIpStatus) &&
      (draft.publicIpStatus==='ok')===draft.hasPublicIp,'公网 IP 结果缺失');
    report('已采集  小区数='+draft.cells+'  网络='+draft.networkStatus+'  公网 IP 查询='+(draft.publicIpStatus||'未启用'));
    await change('store',{slot,name,captureId,capturedAt});
    owned=true;
    const record=s.env.slots.find(x=>x.slot===slot && x.name===name);
    assert(record,'测试快照未保存');
    checkSummary(record);
    for(const key of [...summaryFlags,...counts,'networkStatus','networkType','publicIpStatus'])
      assert(record[key]===draft[key],'存档与采集摘要不一致 '+key);

    const invalid=[
      ...groups.map(key=>({version:2,[key]:'yes'})),
      ...['full','dns','link','publicIp','available','validated','routes','mtu'].map(key=>({version:2,[key]:true})),
      {version:3,ip:true},{version:'2',ip:true}
    ];
    for(const replay of invalid)
      await assert.rejects(change('activate',{slot,replay}),/输入|选项|版本|参数|只读/);
    await ownedState();
    // An older panel may send "full" and all its old network flags. None grants opt-in.
    await activate(record);
    await activate(record,{});
    await activate(record,{full:true,transport:true,ip:true,publicIp:true,dns:true,link:true});
    launch('--ez','networkcheck','true');
    await observe('旧版请求只启用基础环境',record);
    await activate(record,{version:2,...allOff});
    await observe('仅查看快照',record);
    // Split all switches, including the WLAN connection and scan list.
    await activate(record,{version:2,...allOff,wifi:true,operator:true,metered:true});
    await observe('热点、运营商及计费',record);
    await activate(record,{version:2,...allOff,gps:true,connection:true,ble:true,cells:true,transport:true,ip:true});
    await observe('定位、WLAN 连接、蓝牙、基站、网络类型与本机 IP',record);
    await activate(record,{version:2,...allOn});
    await observe('显式勾选全部基础和高级项',record);
    if(comparison){
      await activate(comparison,{version:2,...allOn});
      await observe('已有快照对照',comparison);
    }
    await activate(record,{version:2});
    await observe('重新应用默认选项，无高级项残留',record);
    await change('reset');
    checkSelection(s);
    await observe('恢复后');
    if(publicIp)assert(record.hasPublicIp,'公网 IP 查询失败，局域网数据已独立验证');
  } finally {
    await cleanup();
    await finish();
  }
  report('PASS  三组设置与可核对的 API 读数检查完成，原配置与槽位已核对');
}

if(import.meta.main ?? (process.argv[1] && pathToFileURL(process.argv[1]).href===import.meta.url)) {
  await verifyNetwork();
}
