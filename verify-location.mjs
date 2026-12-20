// Run indoors with phone location enabled and no usable GPS fix. Only the probe is targeted.
import {shell,activity,request,assert,wait,launch,finish,idle,until} from './test-device.mjs';
const dump=()=>shell('dumpsys','activity',activity).split(/\r?\n/).map(s=>s.trim());
const line=(d,key)=>d.find(row=>row.startsWith('PROBE_'+key+' '))||'';
const loc=(d,key)=>line(d,'LOCATION provider=gps api='+key);
const hits=d=>Number(loc(d,'updates').match(/count=(\d+)/)?.[1]);
const base=await idle();
const originalMarker=base.mockMarker!==false;
let revision=base.revision;
const coords=(lat,lon)=>({on:true,lat,lon,accuracy:4,satelliteLimit:0,fallback:true});
const configA=coords(39.9042,116.4074);
const configB=coords(30.2741,120.1551);
async function apply(gps) {
  const s=await request('apply',{config:{...base.config,gps},revision});
  revision=s.revision;
}
async function mark(enabled) {
  const s=await request('mark',{mockMarker:enabled,revision});
  revision=s.revision;
  assert(s.mockMarker===enabled && !Object.hasOwn(s.config.gps,'mockMarker'),'全局标记设置未生效或仍写入通道配置');
  return s;
}
const matches=(row,g)=>row.includes('state=synthetic') &&
  row.includes('fresh=true lat='+g.lat.toFixed(6)+' lon='+g.lon.toFixed(6)+' accuracy=4.0 isMock=true');
function check(predicate,message,ms) {
  return until(()=>{const d=dump();return predicate(d) && d;},message,ms);
}
try {
  launch('--ez','locationcheck','true');
  await wait(4600);
  const initial=dump();
  assert(loc(initial,'updates').includes('registered=true') && hits(initial)===0 &&
    loc(initial,'last').includes('state=empty'),'基线不符，请在已授权、定位开启且 GPS 无定位结果和缓存的环境运行');
  assert(line(initial,'CONFIG').includes('selected=true enabled=false fallback=false connected=true confirmed=true'));
  console.log('PASS  GPS 已注册，实际回调为 0，缓存为空。探针基线 '+line(initial,'MOCK').split(' ')[1]);
  if(!originalMarker)await mark(true);
  const withoutSimulation=await mark(false);
  assert(Object.values(withoutSimulation.config).every(channel=>!channel.on),'关闭标记不应依赖通道或位置模拟开关');
  await mark(true);
  console.log('PASS  未启用任何模拟时仍可关闭全局模拟位置标记，设置不写入通道配置');
  await apply({...configA,fallback:false});
  await wait(3000);
  const disabled=dump();
  assert(hits(disabled)===0 && !line(disabled,'MOCK').includes('state=mock') &&
    line(disabled,'CONFIG').includes('enabled=true fallback=false'),'开关与模拟位置检测未分离');
  console.log('PASS  仅开坐标修改，未补发，未误报模拟标记');
  await apply(configA);
  const received=await check(d=>hits(d)>1 && ['updates','current','last'].every(k=>matches(loc(d,k),configA)) &&
    line(d,'MOCK').includes('state=mock') && line(d,'MOCK').includes('isMock=true tagged=true') &&
    line(d,'CONFIG').includes('enabled=true fallback=true connected=true confirmed=true'),'未同时验证三种 GPS 读取与模拟标记',18000);
  console.log('PASS  持续、单次、缓存均为设置值。Android 模拟标记和信号台标记均为真');
  console.log('      同时符合预期的网络定位接口数 '+['updates','current','last'].filter(k=>matches(line(received,'LOCATION provider=network api='+k),configA)).length);
  await apply(configB);
  await check(d=>matches(loc(d,'updates'),configB),'热切换经纬度失败');
  await until(async()=> (await request('state')).readings.gps?.out.includes('模拟'),'信号台未收到模拟来源');
  console.log('PASS  同一监听中热切换坐标，信号台回传模拟来源');
  const markedHits=hits(dump());
  await mark(false);
  await check(d=>{
    const mock=line(d,'MOCK'), config=line(d,'CONFIG');
    return hits(d)>markedHits && mock.includes('state=unmarked') &&
      mock.includes('isMock=false tagged=false') && config.includes('mockMarker=false') &&
      ['updates','current','last'].every(k=>loc(d,k).includes('state=unmarked') && loc(d,k).includes('fresh=true'));
  },'关闭模拟标记后仍收到 Android 或信号台标记',20000);
  console.log('PASS  关闭标记后持续、单次和缓存补发仍到达，探针按未标记位置显示');
  await mark(true);
  await check(d=>line(d,'MOCK').includes('state=mock') &&
    line(d,'CONFIG').includes('mockMarker=true'),'重新开启模拟标记失败',15000);
  console.log('PASS  重新开启后 Android 与信号台模拟标记恢复');
  await apply(base.config.gps);
  // Let any request that was already in flight reach its executor and settle.
  await wait(3500);
  const n=hits(dump());
  await wait(10500);
  const expired=dump();
  assert(hits(expired)===n && !line(expired,'MOCK').includes('state=mock') &&
    line(expired,'CONFIG').includes('enabled=false fallback=false'),
    '关闭后仍收到模拟回调或检测未过期 '+JSON.stringify({before:n,after:hits(expired),
      mock:line(expired,'MOCK'),config:line(expired,'CONFIG')}));
  console.log('PASS  关闭后无新增位置，检测结果 '+line(expired,'MOCK').split(' ')[1]);
  await apply(configA);
  launch('--ez','locationcheck','true','--ei','stopupdates','6');
  await check(d=>matches(loc(d,'updates'),configA),'冷启动监听失败');
  await wait(7500);
  const stopped=dump();
  assert(line(stopped,'RADIO').includes('stopped=true postStopCallbacks=0'),'注销监听后仍有回调');
  console.log('PASS  冷启动及注销监听，注销后回调数 0');
} finally {
  try {
    if(revision!==base.revision)await apply(base.config.gps);
    if((await request('state')).mockMarker!==originalMarker)await mark(originalMarker);
  } finally {finish();}
}
