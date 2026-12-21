// Real phone, same-signer SignalProbe. Do not log identifiers, IPs, DNS servers or captured fields.
import {randomUUID} from 'node:crypto';
import {isDeepStrictEqual} from 'node:util';
import {assert,activity,pkg,launch,finish,request,shell,idle,until,captureTimeout} from './test-device.mjs';

const options=process.argv.slice(2);
const publicIp=options.includes('--public-ip');
const requireWifi=options.includes('--wifi');
const offline=options.includes('--offline');
assert(options.every(v=>['--public-ip','--wifi','--offline'].includes(v) || /^--compare-slot=(10|[1-9])$/.test(v)),
    '支持 --public-ip、--wifi、--offline、--compare-slot=1 至 10');
assert(!offline || (!publicIp && !requireWifi),'离线测试不能要求 WLAN 或查询公网 IP');
const compare=Number(options.find(v=>v.startsWith('--compare-slot='))?.split('=')[1]||0);
const groups=['cells','transport','ip','publicIp','dns','link','full'];
const original={cells:true,transport:true,ip:true};
const base=await idle({requireMarker:true});
assert(base.captureProtocol===2 && groups.every(k=>base.env.replay?.[k]===false),
  '请先升级手机端信号台、探针和 Web 服务，并关闭所有回放');
const slot=Array.from({length:10},(_,i)=>i+1).find(i=>!base.env.slots.some(v=>v.slot===i));
assert(slot,'需要一个空槽位，不会覆盖现有快照');
const comparison=base.env.slots.find(v=>v.slot===compare);
if(compare)assert(comparison?.hasNetwork,'请选择一份已经保存了网络信息的快照');
function checkSummary(record) {
  for(const key of ['snapshot','data','network','addresses','dns','gateways','routes','iface','publicIp','items',
    'lat','lon','ssid','bssid','address'])assert(!Object.hasOwn(record,key),'摘要包含敏感详情');
  assert(!Object.values(record).some(value=>value!==null && typeof value==='object'),'摘要包含原始对象或数组');
  for(const key of ['gps','hasNetwork','hasIp','hasPublicIp','hasDns','hasLink'])
    assert(typeof record[key]==='boolean','摘要开关缺失 '+key);
  for(const key of ['cells','wifi','ble'])
    assert(Number.isSafeInteger(record[key]) && record[key]>=0,'摘要数量无效 '+key);
}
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
  assert(!owned || r.env.slots.some(x=>x.slot===slot && x.name===name),conflict);
  return r;
}
function diagnostic() {
  const lines=shell('dumpsys','activity',activity).split(/\r?\n/).map(x=>x.trim());
  if(!lines.some(x=>x.startsWith('PROBE_STATUS active=true selftest=false')))return;
  const row=lines.find(x=>x.startsWith('PROBE_NETWORK ready=true linked=true '));
  if(!row)return;
  const fields=Object.fromEntries(row.split(/\s+/).slice(1).map(x=>x.split('=')));
  if(+fields.revision!==s.revision || +fields.slot!==s.env.active)return;
  return fields;
}
function checkReplay(f,record) {
  for(const key of groups) {
    // dns is reserved for the live resolution result.
    const flag=key==='dns'?'dnsReplay':key;
    assert(typeof s.env.replay[key]==='boolean' && f[flag]===String(s.env.replay[key]) &&
      f[key+'Match']==='true','回放字段或来源不符 '+key);
  }
  const full=s.env.replay.full;
  assert(record || groups.every(k=>!s.env.replay[k]),'未应用快照时仍有回放开关');
  assert(['true','false'].includes(f.shownWifi) && /^\d+$/.test(f.savedDns) && /^\d+$/.test(f.savedAddresses),
    '缺少快照诊断或格式无效');
  assert(f.savedWifi===String(full?record.wifi:0) && f.savedBle===String(full?record.ble:0) &&
    f.savedGps===String(full && record.gps),'完整快照数据缺失或部分回放时仍可读');
  if(record)assert(f.savedStatus===record.networkStatus && +f.savedCells===record.cells &&
    f.savedPublicIp===String(record.hasPublicIp) && (+f.savedAddresses>0)===record.hasIp &&
    (+f.savedDns>0)===record.hasDns && f.savedLink===String(record.hasLink),
    '探针收到的快照详情与存档摘要不一致');
  else assert(f.savedStatus==='none' && +f.savedCells===0 && +f.savedAddresses===0 &&
    +f.savedDns===0 && f.savedLink==='false' && f.savedPublicIp==='false','未应用快照时探针仍能读到存档数据');
  if(f.cells==='true')assert(+f.shownCells===record.cells,'小区数量不匹配');
  if(f.ip==='true')assert(+f.shownAddresses>0 && +f.shownAddresses===+f.savedAddresses,'没有回放存档中的本机地址');
  if(f.transport==='true')assert((f.shownWifi==='true')===record.networkType.split('+').includes('WIFI'),'网络类型不匹配');
}
function checkLive(f,reference) {
  assert(['true','false'].includes(f.liveWifi) && /^\d+$/.test(f.liveAddresses),'缺少真实网络诊断');
  assert(offline ? f.available==='false' && f.networkStatus==='offline' :
    f.available==='true' && f.networkStatus==='ok','探针实际网络状态与测试模式不符');
  if(requireWifi)assert(f.liveWifi==='true' && +f.liveAddresses>0,'探针未连接 WLAN，请检查应用联网权限');
  if(reference)assert(f.liveWifi===reference.liveWifi && f.available===reference.available &&
    (+f.liveAddresses>0)===(+reference.liveAddresses>0),'实际网络与回放前不一致');
}
async function observe(phase,record) {
  const f=await until(()=>{
    const v=diagnostic();
    return v?.state==='idle' && v;
  },'探针未收到当前版本的快照或上一次检测没有清空',16000);
  checkReplay(f,record);
  checkLive(f,baseline);
  const observed=await ownedState();
  assert(observed.online,'LSPosed 目标未连接');
  if(offline) {
    baseline??=f;
    console.log('PASS  '+phase+'  探针无默认网络，未发起联网检测');
    return;
  }
  // Test only the app's normal, live network. Never use a saved address as a connection target.
  shell('am','broadcast','-a',pkg+'.NETWORK_CHECK','-p',pkg);
  const tested=await until(()=>{
    const v=diagnostic();
    return v?.state==='done' && v;
  },'探针未完成新的联网检测，请保持网络页在前台',23000);
  checkReplay(tested,record);
  checkLive(tested,f);
  assert(['dns','https','ipv4','ipv6'].every(k=>['ok','fail','missing','timeout'].includes(tested[k])) &&
    /^(?:-1|\d{1,3})$/.test(tested.httpCode),'探针联网结果格式不符');
  console.log(phase+'  实际WLAN='+tested.liveWifi+'  显示WLAN='+tested.shownWifi+
    '  小区回放='+tested.cells+'  地址回放='+tested.ip+'  公网回放='+tested.publicIp+
    '  DNS回放='+tested.dnsReplay+'  链路回放='+tested.link+'  完整回放='+tested.full+'  DNS='+tested.dns+
    '  HTTPS='+tested.https+' ('+tested.httpCode+')  IPv4='+tested.ipv4+'  IPv6='+tested.ipv6);
  for(const [host,result] of [['www.baidu.com',tested.first],['www.qq.com',tested.second]]) {
    assert(/^(ok|fail|timeout),(ok|fail|timeout),(?:-1|\d{1,3}),(ok|fail|timeout|missing),(ok|fail|timeout|missing)$/.test(result),
      '缺少分站结果，请更新信号探针');
    const [dns,https,code,ipv4,ipv6]=result.split(',');
    if(dns!=='ok' || https!=='ok' || ipv4!=='ok' || ipv6!=='ok')
      console.log('  '+host+'  DNS='+dns+'  HTTPS='+https+' ('+code+')  IPv4='+ipv4+'  IPv6='+ipv6);
  }
  assert(tested.dns==='ok' && tested.https==='ok' && +tested.httpCode>=200 && +tested.httpCode<400,
    '实际网络的域名解析或 HTTPS 请求失败，请检查系统联网权限和网络');
  assert(tested.ipv4==='ok' || tested.ipv6==='ok','两个地址族都无法建立 TCP 连接');
  baseline??=tested;
  for(const family of ['ipv4','ipv6'])assert(baseline[family]!=='ok' || tested[family]==='ok',family+' 连接较基线异常');
}
async function activate(record,replay) {
  await change('activate',{slot:record.slot,replay});
  assert(s.env.active===record.slot,'探针快照槽位不符');
  const available={cells:record.cells>0,transport:record.hasNetwork,ip:record.hasNetwork && record.hasIp,
    publicIp:record.hasNetwork && record.hasPublicIp,dns:record.hasNetwork && record.hasDns,
    link:record.hasNetwork && record.hasLink,full:true};
  const selected={cells:true,transport:true,...replay};
  for(const key of groups) {
    const expected=available[key] && (selected.full===true || selected[key]===true);
    assert(s.env.replay[key]===expected,'回放设置未按快照实际内容生效 '+key);
  }
}
async function cleanup() {
  const state=await until(async()=>{const r=await ownedState();return !r.env.capturing && r;},
    '测试采集仍在进行，请在手机上确认',captureTimeout);
  try {
    if(state.env.draft)await change('discard',{captureId,capturedAt:state.env.draft.capturedAt});
  } finally {
    // A comparison slot belongs to the user. If its check failed, detach it
    // before restoring individual fields, which otherwise retain its replay.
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
  const ready=await until(async()=>{const r=await ownedState();return !r.env.capturing && r;},'采集超时',captureTimeout);
  const draft=ready.env.draft;
  assert(draft?.captureId===captureId && draft.hasNetwork,'没有采集到应用可见的网络状态');
  capturedAt=draft.capturedAt;
  checkSummary(draft);
  assert(offline ? draft.networkStatus==='offline' && !draft.hasIp && !draft.hasDns && !draft.hasLink :
    draft.networkStatus==='ok' && draft.hasIp,
      '信号台与探针的联网状态不一致，请检查两款应用的联网权限');
  if(requireWifi)assert(draft.networkType.split('+').includes('WIFI'),'未记录 WLAN');
  if(!publicIp)assert(!draft.hasPublicIp && !draft.publicIpStatus,'未勾选时不应查询公网 IP');
  if(publicIp)assert(['ok','error','offline','invalid','timeout'].includes(draft.publicIpStatus) &&
    (draft.publicIpStatus==='ok')===draft.hasPublicIp,'公网 IP 结果缺失');
  console.log('已采集  小区数='+draft.cells+'  网络='+draft.networkStatus+'  公网 IP 查询='+(draft.publicIpStatus||'未启用'));
  await change('store',{slot,name,captureId,capturedAt});
  owned=true;
  const record=s.env.slots.find(x=>x.slot===slot && x.name===name);
  assert(record,'测试快照未保存');
  checkSummary(record);
  for(const key of ['gps','wifi','ble','cells','hasNetwork','hasIp','hasPublicIp','hasDns','hasLink'])
    assert(record[key]===draft[key],'存档与采集摘要不一致 '+key);
  for(const key of groups)
    await assert.rejects(change('activate',{slot,replay:{[key]:'yes'}}),/输入|选项/);
  // Both an omitted replay parameter and an empty object use legacy defaults.
  await activate(record);
  await activate(record,{});
  launch('--ez','networkcheck','true');
  await observe('默认基站和网络类型',record);
  if(record.hasPublicIp || record.hasDns || record.hasLink) {
    await activate(record,{cells:false,transport:false,ip:false,publicIp:true,dns:true,link:true});
    await observe('仅公网地址、DNS 和链路',record);
  }
  await activate(record,{full:true});
  await observe('完整快照',record);
  // Switching back to the legacy request must drop all additional fields.
  await activate(record,original);
  await observe('仅基站、网络类型和本机地址',record);
  if(comparison) {
    await activate(comparison,{full:true});
    await observe('已有快照完整回放',comparison);
  }
  await change('reset');
  await observe('恢复后');
  if(publicIp)assert(record.hasPublicIp,'公网 IP 查询失败，局域网数据已独立验证');
} finally {
  try {await cleanup();} finally {await finish();}
}
console.log('PASS  回放前后对照完成，原配置与槽位已核对');
