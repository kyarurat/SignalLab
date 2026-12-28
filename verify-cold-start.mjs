// On-device check. Use only the original probe, never change the shared profile or any snapshot.
import {execFileSync} from 'node:child_process';
import {isDeepStrictEqual as same} from 'node:util';
import {pathToFileURL} from 'node:url';
import {deviceSelector} from './web.mjs';
import {until,wait} from './test-device.mjs';

const lab='top.kyarurat.signallab', probe='top.kyarurat.signalprobe', activity=probe+'/.MainActivity';
const gps={on:true,lat:12.345678,lon:-67.890123,accuracy:17,satelliteLimit:3,fallback:false};
const config={gps,wifi:{on:false,ssid:'Test',bssid:'02:00:00:00:00:11',rssi:-50},
  ble:{on:false,name:'Test',address:'02:00:00:00:00:22',rssi:-60}};
const check=(ok,message)=>{if(!ok)throw Error(message);};
const conflict='测试期间配置或作用域已改变，停止自动写入。请核对探针的独立定位。';

function phone(){
  const select=deviceSelector();
  function adb(...args){
    try{return execFileSync('adb',args,{encoding:'utf8',timeout:18000,windowsHide:true,
      maxBuffer:4*1024*1024,stdio:['ignore','pipe','pipe']});}
    catch{throw Error('ADB 操作失败，请确认手机连接正常，已解锁并允许 USB 调试。');}
  }
  const first=select(adb('devices','-l'));
  const shell=(...args)=>adb('-s',select(adb('devices','-l'),first.proof).serial,'shell',...args);
  return {
    request(body){
      const raw=shell('content','call','--uri','content://'+lab+'.control','--method','admin','--arg',
        Buffer.from(JSON.stringify(body)).toString('base64url'));
      const data=raw.match(/Bundle\[\{data=([\w-]+)\}\]/)?.[1];
      check(data,'无法连接信号台，请打开信号台后重试。');
      let result;
      try{result=JSON.parse(Buffer.from(data,'base64url').toString('utf8'));}
      catch{throw Error('信号台响应格式无效。');}
      check(result && !result.error,'信号台拒绝了操作，请检查测试版本、作用域与编辑对象。');
      return result;
    },
    stopProbe(){shell('am','force-stop',probe);},
    stopLab(){shell('am','force-stop',lab);},
    stopped(){
      const names=shell('ps','-A','-o','NAME').trim().split(/\s+/);
      check(names.length>1 && names.includes('system_server'),'无法检查进程列表。');
      return !names.some(n=>n===lab || n.startsWith(lab+':'));
    },
    launch(){
      const result=shell('am','start','-W','-n',activity,'--ez','selftest','true');
      check(!/error:|exception|denial/i.test(result),'无法启动信号探针。');
    },
    read(){return shell('dumpsys','activity',activity);},
    wait
  };
}

export function sampleMatches(text){
  const lines=text.split(/\r?\n/).map(s=>s.trim());
  return lines.some(s=>s.startsWith('PROBE_STATUS active=true selftest=true ')) &&
    lines.includes('PROBE_GPS lat=12.345678 lon=-67.890123 accuracy=17.0 satellites=3');
}

export async function verifyColdStart(d=phone(),report=console.log){
  const state=()=>d.request({op:'state',coldCheck:true});
  const ready=()=>until(()=>{
    const s=state();
    check(s.scopeMode && s.scopePhase && s.scopeCache!=='unsupported','需要支持启动配置的现代版模块和框架。');
    return s.scopePhase==='ready' && s.scopeCache==='ready' && s;
  },'启动配置没有完成同步，请检查 LSPosed 和手机上的模块。',25000);
  const base=await ready();
  const follows=s=>!s.profile.bindings.some(b=>b.pkg===probe);
  const idle=s=>!s.capturePause?.active && !s.env.capturing && !s.env.draft;
  check(typeof base.probeSynced==='boolean','请先更新信号台以支持探针单独确认。');
  check(base.scopePackages.includes(probe) && follows(base) && idle(base) &&
    base.profile.editPkg==='' && base.profile.mode==='shared',
    '请勾选信号探针，让它跟随共享配置，结束采集并切换到共享编辑。不会覆盖独立设置。');
  const unchanged=(s,rev)=>check(s.pkg===base.pkg && s.revision===rev && idle(s) &&
    same(s.scopePackages,base.scopePackages) && s.mockMarker===base.mockMarker &&
    same(s.profile.bindings.filter(b=>b.pkg!==probe),base.profile.bindings),conflict);
  const select=(s,name)=>d.request({op:'editProfile',pkg:s.pkg,revision:s.revision,
    expectedEditPkg:s.profile.editPkg,editPkg:name});
  const update=(s,op,extra={})=>d.request({op,pkg:s.pkg,revision:s.revision,editPkg:probe,...extra});
  let attempted=false,launched=false;
  async function restore(){
    // Never blindly retry a write. Re-read the phone if the reply was lost after it committed.
    const restored=await until(()=>{
      let s;
      try{s=state();}catch{return false;}
      if(s.scopePhase!=='ready')return false;
      const n=s.revision-base.revision;
      unchanged(s,s.revision);
      check(n===0 || (attempted && (n===1 || n===2)),conflict);
      if(s.profile.editPkg===''){
        check(n!==1 && follows(s) && same(s.config,base.config),conflict);
        return s.scopeCache==='ready' && s;
      }
      check(s.profile.editPkg===probe,conflict);
      if(n===1){
        check(s.profile.mode==='location' && same(s.config.gps,gps),conflict);
        try{update(s,'follow');}catch{return false;}
      }else{
        check(follows(s) && s.profile.mode==='follow' && same(s.config,base.config),conflict);
        try{select(s,'');}catch{return false;}
      }
      return false;
    },'自动恢复超时，请检查探针的独立定位和编辑对象。',30000);
    check(same(restored.profile.bindings,base.profile.bindings),conflict);
    report('PASS 已恢复探针跟随共享，原共享配置和其他绑定未变');
  }
  try{
    const edit=select(base,probe);
    unchanged(edit,base.revision);
    check(edit.profile.editPkg===probe && edit.profile.mode==='follow' && follows(edit),conflict);
    attempted=true;
    const changed=update(edit,'apply',{config});
    unchanged(changed,base.revision+1);
    const saved=await ready();
    unchanged(saved,base.revision+1);
    check(saved.profile.mode==='location' && saved.profile.editPkg===probe && same(saved.config.gps,gps),conflict);
    report('PASS 探针独立测试配置已同步至框架');
    d.stopProbe();
    d.stopLab();
    check(d.stopped(),'无法停止信号台进程。');
    // A stale watch left by the controller must not launch it again.
    launched=true;
    d.launch();
    check(sampleMatches(d.read()),'探针首次检查没有收到预设位置和卫星数。');
    check(d.stopped(),'启动探针时信号台也被唤起。');
    report('PASS 信号台进程不存在，探针冷启动后读到预设位置、精度和卫星数');
    await d.wait(5500);
    check(sampleMatches(d.read()) && d.stopped(),'超过旧配置有效期后，离线读数未保持或信号台被唤起。');
    report('PASS 超过原 3.5 秒有效期后仍生效，信号台进程未启动');
    d.stopProbe();
    await d.wait(8000);
    check(d.stopped(),'其他进程已唤起信号台，本次不算离线冷启动。');
    d.launch();
    check(sampleMatches(d.read()) && d.stopped(),'上次面板观察期结束后，探针无法独立冷启动。');
    report('PASS 面板观察期结束后再次冷启动，仍能独立读取');
    await until(()=>{
      const s=state();
      if(s.scopePhase!=='ready')return false;
      unchanged(s,base.revision+1);
      return s.probeSynced===true;
    },'面板恢复后未收到同步确认。',18000);
    report('PASS 面板重新连接后，信号探针进程确认了当前配置');
  }finally{
    try{await restore();}
    finally{
      if(launched){
        try{d.stopProbe();}catch{await d.wait(500);d.stopProbe();}
      }
    }
  }
}
if(process.argv[1] && import.meta.url===pathToFileURL(process.argv[1]).href)
  verifyColdStart().catch(e=>{ console.error(e.message);process.exitCode=1; });
