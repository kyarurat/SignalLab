// Two same-signer test probes. Never write shared settings, slots, marker policy or scope.
// Usage: node verify-profiles.mjs [--slots=1,2] [--motion] [--motion-gps] [--motion-slot=1].
import {execFileSync} from 'node:child_process';
import assert from 'node:assert/strict';
import {pathToFileURL} from 'node:url';
import {isDeepStrictEqual as same} from 'node:util';
import {deviceSelector} from './web.mjs';
import {until} from './test-device.mjs';

const primary='top.kyarurat.signalprobe', peer=primary+'.peer', probes=[primary,peer];
const origin='http://127.0.0.1:8765';
const conflict='测试期间配置、查看对象、编辑对象或作用域已更改，停止自动写入。请核对两个探针的绑定。';

function phone() {
  const select=deviceSelector();
  let checked;
  function adb(...args) {
    // execFileSync errors can otherwise echo dumps containing readings.
    try {return execFileSync('adb',args,{encoding:'utf8',windowsHide:true,timeout:18000,maxBuffer:4*1024*1024,stdio:['ignore','pipe','pipe']});}
    catch (error) {
      // A cold start may leave dumpsys without a foreground activity for one poll.
      // Only retry this read. The next poll verifies the device identity again.
      if(args[3]==='dumpsys' && (error.status===1 || error.code==='ETIMEDOUT'))return '';
      const reason=['ENOBUFS','ETIMEDOUT','ENOENT'].includes(error.code)?error.code:
        Number.isInteger(error.status)?String(error.status):'unknown';
      throw Error('ADB 操作失败（'+reason+'），请检查 USB 连接和调试授权');
    }
  }
  function target() {
    const d=select(adb('devices','-l'));
    assert(!checked || d.proof===checked,'设备连接已改变，停止测试');
    return d;
  }
  function shell(...args) {
    assert(checked,'请先核对测试设备');
    return adb('-s',target().serial,'shell',...args);
  }
  const component=pkg=>pkg+'/'+primary+'.MainActivity';
  return {
    until,
    async request(body) {
      assert(body.profilesOnly===true && (checked || body.op==='state'));
      const {proof}=target();
      const res=await fetch(origin+'/api',{method:'POST',redirect:'error',signal:AbortSignal.timeout(15000),
        headers:{Origin:origin,'Content-Type':'application/json','X-Signal-Lab':'1','X-Signal-Device':proof},
        body:JSON.stringify(body)});
      assert(res.headers.get('x-signal-device')===proof,'本机服务未确认同一设备，请更新并启动 web.mjs');
      const data=await res.json().catch(()=>{throw Error('信号台响应格式错误');});
      assert(res.ok && data && !data.error,'信号台拒绝操作，请检查两款探针的版本、签名、作用域和当前配置');
      checked=proof;
      return data;
    },
    launch(pkg,fixed,motion=false) {
      assert(probes.includes(pkg));
      // The network page provides the per-package acknowledgement without initiating traffic.
      // A cold start avoids mixing old self-test samples with a new selection.
      shell('am','force-stop',pkg);
      const out=shell('am','start','-W','-n',component(pkg),'--ez',motion?'motioncheck':'networkcheck','true','--ez','selftest',String(fixed));
      assert(!/Error:|Exception occurred|Permission Denial|SecurityException/i.test(out),'无法启动测试探针');
    },
    dump(pkg) {
      assert(probes.includes(pkg));
      return shell('dumpsys','activity',component(pkg));
    }
  };
}

function parseSlots(args) {
  if(!args.length)return null;
  const m=args.length===1 && /^--slots=(10|[1-9]),(10|[1-9])$/.exec(args[0]);
  assert(m && m[1]!==m[2],'可选参数 --slots=1,2 必须指定两个不同的现有槽位（1 至 10）');
  return [+m[1],+m[2]];
}

function checkReady(s) {
  assert(s.scopeMode===true && !s.scopeError && Array.isArray(s.scopePackages) &&
    probes.every(pkg=>s.scopePackages.includes(pkg)),'需要现代版信号台已连接 LSPosed，并将两个探针都加入作用域');
  assert(s.profile && typeof s.profile.editPkg==='string' && Array.isArray(s.profile.bindings) &&
    Number.isInteger(s.profile.sharedSlot) && Number.isSafeInteger(s.revision) && typeof s.pkg==='string' &&
    s.env?.replayVersion===2 && Array.isArray(s.env.slots),'请先更新信号台和两款探针');
  assert(!s.capturePause?.active && !s.env.capturing && !s.env.draft,'正在采集或有未保存的草稿，停止测试');
}

function matches(dump,s,expected,fixed) {
  const rows=dump.split(/\r?\n/).map(line=>line.trim());
  function fields(prefix) {
    const row=rows.find(line=>line.startsWith('PROBE_'+prefix+' '))||'';
    return Object.fromEntries(row.split(/\s+/).slice(1).map(field=>field.split('=')));
  }
  const status=fields('STATUS'), network=fields('NETWORK');
  if(status.active!=='true' || status.selftest!==String(fixed) || network.ready!=='true' || network.replayVersion!=='2' ||
      network.linked!=='true' || network.confirmed!=='true' || network.revision!==String(s.revision) ||
      network.sharedSlot!==String(s.profile.sharedSlot) || network.profileMode!==expected.mode ||
      network.slot!==String(expected.slot))return false;
  if(fixed){
    // These are the getter results from an Android Location object built by the probe.
    // Do not depend on a live fix, change the global mock marker, or print coordinates.
    const sample=fields('GPS');
    const gps=expected.gps ?? expected.config.gps;
    return sample.lat===gps.lat.toFixed(6) && sample.lon===gps.lon.toFixed(6) &&
      Math.abs(+sample.accuracy-gps.accuracy)<=0.051;
  }
  const config=fields('CONFIG');
  if(config.available!=='true' || config.selected!=='true' || config.connected!=='true' || config.confirmed!=='true' ||
    config.revision!==network.revision || config.slot!==network.slot || config.profileMode!==network.profileMode ||
    config.sharedSlot!==network.sharedSlot)return false;
  // The GPS listener is registered only with precise location permission and location enabled.
  if(fields('LOCATION provider=gps api=updates').registered!=='true')return false;
  if(expected.mode==='snapshot'){
    const saved=s.env.slots.find(item=>item.slot===expected.slot);
    return saved && network.savedGps===String(saved.gps) && network.savedConnection===String(saved.connection) &&
      network.savedWifi===String(saved.wifi) && network.savedBle===String(saved.ble) &&
      network.savedCells===String(saved.cells) && config.enabled===String(saved.gps) &&
      ['operator','transport','metered','ip'].every(k=>network[k]==='false');
  }
  return true;
}

// Only report aggregate metrics. In particular, no raw coordinates or dumps in assertions.
export function checkMotion(dump,s,mode,radius,live=false) {
  const row=dump.split(/\r?\n/).map(line=>line.trim()).find(line=>line.startsWith('PROBE_MOTION '));
  if(!row)return false;
  const f=Object.fromEntries(row.split(/\s+/).slice(1).map(x=>x.split('=')));
  if(f.confirmed!=='true'||f.running!=='true'||f.source!==(live?'gps':'selftest') ||
    f.revision!==String(s.revision)||f.mode!==mode || !(+f.ageMs>=0 && +f.ageMs<4000))return false;
  if(!(+f.count>=(live?4:8) && +f.durationMs>=3500))return false;
  assert(+f.outside===0 && +f.max>=0 && +f.max<=radius+.000002,'有定位样本超出半径');
  assert(+f.comparisonCount===+f.matched && (live || +f.matched>=5),'探针与信号台同一时段的坐标不一致');
  if(mode==='drift') {
    if(!(+f.changes>=3))return false;
    if(!live)assert(+f.step>0 && +f.step<=radius*2+.00001,'相邻位移超过直径');
  } else {
    assert(+f.changes===0 && +f.step===0,'固定或随机偏移位置发生跳动');
    if(mode==='offset')assert(+f.distance>0,'未得到随机偏移');
  }
  if(live && s.mockMarker && !(+f.syntheticCount>0))return false;
  return f;
}

export async function verifyProfiles(device=phone(),args=process.argv.slice(2),report=console.log) {
  const live=args.includes('--motion-gps');
  const slotArg=args.find(v=>/^--motion-slot=([1-9]|10)$/.test(v));
  const motionSlot=slotArg?Number(slotArg.split('=')[1]):0;
  const motion=live || !!motionSlot || args.includes('--motion');
  const slots=parseSlots(args.filter(v=>v!=='--motion' && v!=='--motion-gps' && v!==slotArg));
  const send=(op,extra={})=>device.request({...extra,op,profilesOnly:true});
  // A cold provider can be reachable before LSPosed has delivered its scope service.
  const base=await device.until(async()=>{
    const state=await send('state');
    return state.scopeMode && state.scopeError ? false : state;
  },'信号台未收到 LSPosed 作用域，请确认已启用现代版模块',45000);
  checkReady(base);
  if(motion)assert(base.motionVersion===1,'请更新信号台，当前版本尚不支持位置漂移');
  if(motionSlot)assert(base.env.slots.some(x=>x.slot===motionSlot && x.gps),'请选择已保存定位的快照');
  assert(!base.profile.bindings.some(x=>probes.includes(x.pkg)),'两个探针都需要跟随共享设置，不会覆盖已有定制');
  if(slots)assert(slots.every(slot=>base.env.slots.some(x=>x.slot===slot)),'指定的两个槽位都必须已保存快照');
  const original=base.profile.editPkg;
  assert(!original || base.scopePackages.includes(original) || base.profile.bindings.some(x=>x.pkg===original),
    '原编辑对象已失效，停止测试');
  const others=state=>state.profile.bindings.filter(x=>!probes.includes(x.pkg));
  const owned=new Map();
  let current=base,shared;
  const following={mode:'follow',slot:base.profile.sharedSlot};

  function sameBase(s) {
    checkReady(s);
    assert(s.pkg===base.pkg && s.mockMarker===base.mockMarker && s.profile.sharedSlot===base.profile.sharedSlot &&
      same(s.env.slots,base.env.slots) && same(others(s),others(base)),conflict);
  }
  async function unchanged() {
    const s=await send('state');
    sameBase(s);
    assert(s.revision===current.revision && s.profile.editPkg===current.profile.editPkg &&
      same(s.profile.bindings,current.profile.bindings) && same(s.config,current.config),conflict);
    return s;
  }
  async function edit(pkg) {
    const s=await unchanged();
    if(s.profile.editPkg!==pkg) {
      const next=await send('editProfile',{pkg:s.pkg,revision:s.revision,editPkg:pkg,expectedEditPkg:s.profile.editPkg});
      sameBase(next);
      assert(next.revision===s.revision && next.profile.editPkg===pkg && same(next.profile.bindings,s.profile.bindings),conflict);
      current=next;
    }
    if(probes.includes(pkg)){
      const expected=owned.get(pkg)??following;
      assert(current.profile.mode===expected.mode && current.env.active===expected.slot,conflict);
      if(expected.config)assert(same(current.config,expected.config),conflict);
      if(expected===following){
        shared??=current.config;
        assert(same(current.config,shared),'跟随共享的两个探针读取到不同的配置，停止测试');
      }
    }
  }
  async function write(pkg,op,fields,expected) {
    assert(probes.includes(pkg) && ['apply','activate','follow'].includes(op));
    assert(op!=='follow' || owned.has(pkg),'不会移除非本测试写入的绑定');
    await edit(pkg);
    const s=current;
    const next=await send(op,{...fields,pkg:s.pkg,revision:s.revision,editPkg:pkg});
    sameBase(next);
    const rest=state=>state.profile.bindings.filter(x=>x.pkg!==pkg);
    assert(next.revision===s.revision+1 && next.profile.editPkg===pkg && same(rest(s),rest(next)),conflict);
    const bindings=next.profile.bindings.filter(x=>x.pkg===pkg);
    assert(next.profile.mode===expected.mode && next.env.active===expected.slot &&
      (op==='follow' ? !bindings.length : bindings.length===1 && bindings[0].mode===expected.mode &&
        bindings[0].slot===(expected.mode==='location'?0:expected.slot)),conflict);
    current=next;
    if(op==='follow'){
      owned.delete(pkg);
      assert(same(next.config,shared),'已切回跟随，但有效配置与原共享值不一致');
    } else {
      owned.set(pkg,{...expected,config:next.config});
      if(op==='apply'){
        const g=next.config.gps;
        assert(g.on && g.lat===expected.gps.lat && g.lon===expected.gps.lon && g.accuracy===expected.gps.accuracy &&
          same(next.config.wifi,s.config.wifi) && same(next.config.ble,s.config.ble),'独立坐标未生效或无线设置被修改');
      }
    }
  }
  const follow=pkg=>write(pkg,'follow',{},following);
  async function measure(pkg,mode,radius,liveGps=false){
    const s=await unchanged();
    device.launch(pkg,!liveGps,true);
    const f=await device.until(()=>checkMotion(device.dump(pkg),s,mode,radius,liveGps),
      '定位采样未通过，请检查探针版本、前台状态、系统定位和权限',45000);
    await unchanged();
    report('PASS  '+(liveGps?'GPS 回调':'Android 定位自检')+' '+mode+'，样本 '+Number(f.count)+
      '，变化 '+Number(f.changes)+'，最大偏移 '+Number(f.max).toFixed(3)+' 米，越界 0'+
      (liveGps?'，带信号台标记 '+Number(f.syntheticCount):'，同一时段吻合 '+Number(f.matched)+'/'+Number(f.comparisonCount)));
    return f;
  }
  async function exerciseMotion(){
    const drift={mode:'drift',radius:5,intervalMs:500,periodMs:5000,focus:2};
    const offset={...drift,mode:'offset',radius:3};
    await measure(primary,'fixed',0);
    for(const [pkg,m] of [[primary,drift],[peer,offset]]){
      await edit(pkg);
      const gps={...current.config.gps,motion:m,fallback:true};
      await write(pkg,'apply',{config:{...current.config,gps}},{mode:'location',slot:base.profile.sharedSlot,gps});
      assert(current.motion?.mode===m.mode && current.motion.meters<=m.radius,'面板输出与设置不符');
    }
    const one=await measure(peer,'offset',3);
    await measure(primary,'drift',5);
    if(live)await measure(primary,'drift',5,true);
    const two=await measure(peer,'offset',3);
    assert(one.lat && one.lon && one.lat===two.lat && one.lon===two.lon,'探针重启后随机偏移发生变化');
    if(motionSlot){
      const replay={version:2,gps:true,connection:false,wifi:false,ble:false,cells:false};
      await write(primary,'activate',{slot:motionSlot,replay,motion:drift},{mode:'snapshot',slot:motionSlot});
      assert(current.motion?.mode==='drift' && current.env.replay.gps,'快照未使用漂移模式');
      await measure(primary,'drift',5);
      report('PASS  快照作为圆心，原始快照保持不变');
    }
  }
  async function observe(pkg) {
    const s=await unchanged();
    const expected=owned.get(pkg)??following;
    const passes=expected.mode==='location'?[true]:
      expected.mode==='snapshot' && expected.config.gps.on?[false,true]:[false];
    for(const fixed of passes){
      device.launch(pkg,fixed);
      await device.until(()=>matches(device.dump(pkg),s,expected,fixed),
        '探针未按期确认独立配置，请检查两款探针的签名、精确定位权限、系统定位、作用域及前台状态',45000);
      await unchanged();
    }
  }
  try {
    await observe(primary);
    await observe(peer);
    report('PASS  两个探针已获精确定位权限并通过同签名配置检查');
    for(const [i,pkg] of probes.entries()) {
      await edit(pkg);
      const gps={...current.config.gps,on:true,lat:i?30.2741:39.9042,lon:i?120.1551:116.4074,
        accuracy:i?6:4,fallback:false,satelliteLimit:0};
      delete gps.motion;
      await write(pkg,'apply',{config:{...current.config,gps}},{mode:'location',slot:base.profile.sharedSlot,gps});
    }
    await observe(primary);
    await observe(peer);
    report('PASS  两个探针从固定 Android 定位样本读回各自的独立坐标');
    if(motion)await exerciseMotion();
    if(slots) {
      for(const [i,pkg] of probes.entries()){
        const slot=slots[i];
        await write(pkg,'activate',{slot,replay:{version:2}},{mode:'snapshot',slot});
      }
      await observe(primary);
      await observe(peer);
      report('PASS  两个探针分别确认对应快照与基本读数，未启用高级项');
    }
    await follow(primary);
    await observe(primary);
    if(motion && !slots)await measure(peer,'offset',3);
    else await observe(peer);
    await follow(peer);
    await observe(peer);
    report('PASS  第一个探针跟随共享设置时，第二个探针保留独立配置');
  } finally {
    // Never adopt another client's revision, modify shared settings, or delete any slot.
    for(const pkg of [...owned.keys()])await follow(pkg);
    if(current.profile.editPkg!==original)await edit(original);
    const end=await unchanged();
    assert(end.profile.editPkg===original && same(end.profile.bindings,base.profile.bindings) &&
      same(end.config,base.config),'测试前的编辑对象或绑定未恢复');
  }
  report('PASS  已恢复编辑对象，原共享配置、已有绑定和所有快照均保留');
}

if(import.meta.main ?? (process.argv[1] && pathToFileURL(process.argv[1]).href===import.meta.url)) {
  await verifyProfiles();
}
