// Fresh, foreground, real captures. No raw signal data written to the console or PC files.
import {randomUUID} from 'node:crypto';
import {isDeepStrictEqual} from 'node:util';
import {shell,activity,panel,request,assert,launch,finish,idle,until,captureTimeout} from './test-device.mjs';
const base=await idle({requireMarker:true});
assert(base.captureProtocol===2 && base.env.replayVersion===2,'请先更新手机端信号台和电脑端 web.mjs');
const all=process.argv.includes('--all');
const slots=all?Array.from({length:10},(_,i)=>i+1):[1,10];
const owned=new Map();
assert(slots.every(i=>!base.env.slots.some(s=>s.slot===i)),'测试需要空槽位，不会覆盖原环境');
let s=base, captureId;
async function change(op,fields) {
  s=await request(op,{revision:s.revision,...fields});
}
async function activate(slot) {
  await change('activate',{slot});
  assert(s.env.active===slot && s.env.activeName===owned.get(slot),'环境切换失败');
  const stored=s.env.slots.find(v=>v.slot===slot);
  assert(s.config.gps.on===stored.gps && s.config.gps.fallback===(stored.gps && s.supportsFallback));
  assert(s.config.wifi.on===!!(stored.connection||stored.wifi) && s.config.ble.on===!!stored.ble);
  assert(isDeepStrictEqual(s.env.replay,{
    gps:stored.gps,connection:stored.connection,wifi:stored.wifi>0,ble:stored.ble>0,
    cells:stored.cells>0,operator:false,transport:false,metered:false,ip:false
  }),'切换槽位后未按基础默认项回放或残留高级项');
  assert(s.mockMarker===true && !Object.hasOwn(s.config.gps,'mockMarker'),'环境回放不应恢复模拟位置标记');
  return stored;
}
async function remove(slot){
  assert(owned.has(slot) && s.env.slots.some(v=>v.slot===slot && v.name===owned.get(slot)));
  await change('delete',{slot});
  owned.delete(slot);
}
try {
  await finish();
  await assert.rejects(request('activate',{revision:s.revision,slot:11}),/检查输入|槽位/);

  for(const slot of slots) {
    captureId=randomUUID();
    await change('capture',{captureId});
    assert(s.env.capturing && s.env.captureId===captureId && !s.ticket);
    const ready=await until(async()=>{
      const r=await request('state');
      assert(r.revision===s.revision && (!r.env.capturing || r.env.captureId===captureId),'采集归属已改变');
      return !r.env.capturing && r;
    },'采集未结束，请检查设备权限和前台状态',captureTimeout);
    const draft=ready.env.draft;
    assert(draft?.captureId===captureId,'未收到本次采集的草稿');
    assert(draft.gps ? ['gps','fused','network','amap'].includes(draft.gpsSource) : draft.gpsSource==='',
        '草稿的位置来源与坐标状态不符');
    assert(draft.wifi||draft.connection||draft.ble||draft.gps||draft.hasNetwork||draft.cells>0,'本次没有有效数据');
    assert(!draft.hasPublicIp && !draft.publicIpStatus,'未选择公网 IP 时不应发起外部查询');
    const name='实机自检 '+draft.capturedAt;
    await change('store',{slot,name,captureId,capturedAt:draft.capturedAt});
    captureId=undefined;
    owned.set(slot,name);
    assert(s.env.slots.find(v=>v.slot===slot)?.gpsSource===draft.gpsSource,'快照丢失了定位来源');
    assert(!s.env.draft && s.env.slots.length===base.env.slots.length+owned.size);
    console.log('PASS  槽位 '+slot+'  有定位 '+draft.gps+'  WLAN 连接 '+draft.connection+
      '  热点 '+draft.wifi+'  BLE '+draft.ble+'  小区 '+draft.cells+'  网络 '+draft.networkStatus);
  }
  const beforeRestart=await idle({requireMarker:true});
  assert(beforeRestart.revision===s.revision,'配置已改变，取消重启');
  shell('am','force-stop',panel);
  shell('am','start','-W','-n',panel+'/.PanelActivity');
  const loaded=await request('state');
  assert(loaded.revision===s.revision && loaded.env.slots.length===s.env.slots.length &&
    [...owned].every(([i,n])=>loaded.env.slots.some(v=>v.slot===i && v.name===n)),'重启后保存的环境不完整');
  console.log('PASS  越界槽位被拒绝，信号台进程重启后槽位仍保留');
  for(const slot of slots)await activate(slot);
  const record=await activate(1);
  console.log('PASS  所有测试槽位依次切换并回到槽位 1');
  launch('--ez','selftest','true');
  await until(()=>{
    const d=shell('dumpsys','activity',activity);
    return d.includes('active=true selftest=true') &&
      (!record.connection || d.includes('bssid='+s.config.wifi.bssid+' rssi='+s.config.wifi.rssi)) &&
      (!record.ble || d.includes('address='+s.config.ble.address+' rssi='+s.config.ble.rssi));
  },'保存的 WLAN 连接或蓝牙字段未回放到探针');
  console.log('PASS  已采集的连接与 BLE 代表值在探针中匹配');
  launch();
  if(record.wifi) {
    await until(async()=>{
      const r=await request('state');
      return r.readings.wifi?.out.includes('扫描  '+record.wifi+' 个 ·') &&
        shell('dumpsys','activity',activity).includes('wifiScans='+record.wifi+' ');
    },'WLAN 列表长度与记录不一致');
    console.log('PASS  探针与信号台收到相同数量的 WLAN 扫描结果');
  }
  if(record.connection||record.wifi||record.ble) {
    const gps={on:true,fallback:true,lat:39.9042,lon:116.4074,accuracy:4,satelliteLimit:0};
    await change('apply',{config:{...s.config,gps}});
    assert(s.env.active===1 && (!s.config.wifi.on || s.config.wifiList) && (!s.config.ble.on || s.config.bleList));
    console.log('PASS  单独调整坐标保留无线列表');
  }
  // Apply explicit advanced settings, then switch to another slot without any options.
  await change('activate',{slot:1,replay:{version:2,operator:true,transport:true,metered:true,ip:true}});
  assert(s.env.replay.operator===record.hasOperator && s.env.replay.transport===record.hasTransport &&
    s.env.replay.metered===record.hasMetered && s.env.replay.ip===(record.networkAvailable &&
    record.networkStatus==='ok' && record.hasIp),'已勾选的高级选项未按槽位内容生效');
  await activate(10);
  await remove(10);
  assert(!s.env.active && Object.values(s.config).every(c=>!c.on) && isDeepStrictEqual(s.env.replay,base.env.replay));
  console.log('PASS  删除激活槽位后恢复原始通道');
} finally {
  try {
    const check=async()=>{
      const r=await request('state');
      assert(r.revision===s.revision && !r.capturePause?.active &&
        (!r.env.capturing || (captureId && r.env.captureId===captureId)) &&
        (!r.env.draft || (captureId && r.env.draft.captureId===captureId)),
        '另一端已更新设置或开始采集，停止清理以保留当前数据');
      return r;
    };
    const end=await until(async()=>{const r=await check();return !r.env.capturing && r;},
      '本次采集仍在进行，请在手机上确认',captureTimeout);
    try {
      if(end.env.draft)await change('discard',{captureId,capturedAt:end.env.draft.capturedAt});
    } finally {
      for(const slot of [...owned.keys()])await remove(slot);
      if(!isDeepStrictEqual(s.config,base.config))await change('apply',{config:base.config});
    }
    assert(isDeepStrictEqual(s.env.slots,base.env.slots) && !s.env.active && !s.env.draft &&
        s.mockMarker===true && isDeepStrictEqual(s.config,base.config),'环境清理不完整');
    console.log('PASS  清理测试槽位并恢复原配置');
  } finally {await finish();}
}
