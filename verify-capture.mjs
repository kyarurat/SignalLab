// Real-device check: pause location simulation before capture, wait for the target
// to acknowledge it, restore it after capture, and keep the global marker off.
import {shell,activity,request,assert,wait,launch,finish,idle,until} from './test-device.mjs';
const dump=()=>shell('dumpsys','activity',activity).split(/\r?\n/).map(s=>s.trim());
const base=await idle();
const originalMarker=base.mockMarker!==false;
let s=base;
try {
  s=await request('mark',{mockMarker:false,revision:s.revision});
  assert(s.mockMarker===false&&!Object.hasOwn(s.config.gps,'mockMarker'),'全局标记关闭失败');
  const simulatedGps={...s.config.gps,on:true,fallback:true,lat:39.9042,lon:116.4074,accuracy:4,satelliteLimit:0};
  s=await request('apply',{config:{...s.config,gps:simulatedGps},revision:s.revision});
  assert(s.mockMarker===false&&s.config.gps.on&&s.config.gps.fallback,'手动定位设置不应改变或记录全局标记');
  launch();
  s=await until(async()=>{const r=await request('state');return r.online&&r;},'探针未连接，无法确认暂停已生效',12000);
  await assert.rejects(request('capture',{pause:false,revision:s.revision}),/确认/,'模拟开启时未经确认不应开始采集');
  console.log('PASS  未确认时拒绝暂停和采集；手动设置保持全局标记关闭');

  async function beginPause(){
    const started=Date.now();
    s=await request('capture',{pause:true,revision:s.revision});
    assert(s.capturePause?.active&&s.config.gps.on===false&&s.config.gps.fallback===true&&
      s.config.gps.lat===simulatedGps.lat&&s.mockMarker===false&&!s.env.capturing,
    '暂停准备状态不正确');
    s=await until(async()=>{const r=await request('state');return r.capturePause?.ready&&r;},
      '等待目标确认及环境恢复超时',12000);
    assert(Date.now()-started>=2500,'未等待环境恢复就绪');
  }

  await beginPause();
  s=await request('captureCancel',{revision:s.revision});
  assert(!s.capturePause&&s.config.gps.on&&s.config.gps.fallback&&s.mockMarker===false&&
    !s.env.capturing,'取消准备后未恢复原定位设置');
  console.log('PASS  确认后先停用定位并等待恢复；取消准备会还原设置');

  await beginPause();
  s=await request('capture',{pause:true,revision:s.revision});
  assert(s.env.capturing&&s.capturePause?.active&&s.config.gps.on===false&&s.mockMarker===false,
    '环境恢复后未正确开始采集');
  console.log('PASS  目标确认且恢复等待结束后才开始采集，期间保持定位停用');
  s=await until(async()=>{const r=await request('state');return !r.env.capturing&&r.env.draft&&r;},
    '采集未在预期时间内结束',30000);
  assert(!s.capturePause&&s.config.gps.on&&s.config.gps.fallback&&s.config.gps.lat===simulatedGps.lat&&
    s.config.gps.lon===simulatedGps.lon&&s.config.gps.accuracy===simulatedGps.accuracy&&
    s.mockMarker===false,'采集结束后未恢复原定位设置或全局标记设置发生变化');
  assert(!/mockMarker|isMock|tagged/i.test(JSON.stringify(s.env)),'环境记录中不应包含模拟标记字段');
  console.log('PASS  采集结束后恢复原定位设置，全局标记保持关闭，环境记录不带模拟字段');
  launch();
  try {
    await until(()=>{
      const d=dump();
      return d.some(row=>row.includes('PROBE_CONFIG')&&row.includes('mockMarker=false'))&&
        d.some(row=>row.startsWith('PROBE_MOCK state=unmarked '));
    },'恢复后的定位未被探针识别为模拟数据',25000);
  } catch (error) {
    console.error(dump().filter(row=>/^PROBE_(MOCK|CONFIG|STATUS|RADIO|LOCATION provider=gps api=updates)/.test(row)).join('\n'));
    throw error;
  }
  console.log('PASS  恢复的定位继续生效，关闭标记时探针只看到未标记位置');
} finally {
  try {
    s=await request('state');
    if(s.capturePause?.active&&!s.env.capturing)
      s=await request('captureCancel',{revision:s.revision});
    if(s.env.capturing)await until(async()=>{const r=await request('state');return !r.env.capturing&&r;},
      '无法等待测试采集结束',30000);
    s=await request('state');
    if(s.env.draft){
      const slot=Array.from({length:10},(_,i)=>i+1).find(i=>!s.env.slots.some(v=>v.slot===i));
      if(slot){
        s=await request('store',{slot,name:'采集流程测试清理',capturedAt:s.env.draft.capturedAt,revision:s.revision});
        s=await request('delete',{slot,revision:s.revision});
      }
    }
    s=await request('state');
    if(Object.values(s.config).some(channel=>channel.on))
      s=await request('apply',{config:base.config,revision:s.revision});
    s=await request('state');
    if(s.mockMarker!==originalMarker)
      s=await request('mark',{mockMarker:originalMarker,revision:s.revision});
  } finally { finish(); }
}
