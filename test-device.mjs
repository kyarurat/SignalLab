// Real-device regression. Requires an already enabled module scoped to the probe.
import {execFileSync} from 'node:child_process';
import assert from 'node:assert/strict';
import {setTimeout as wait} from 'node:timers/promises';
import {deviceSelector} from './web.mjs';

const pkg = 'top.kyarurat.signalprobe';
// A 12 s foreground capture can be extended once by 30 s on the phone.
export const captureTimeout = 60000;
const origin = 'http://127.0.0.1:8765';
const adb = (...args) => execFileSync('adb', args, {encoding:'utf8', windowsHide:true,timeout:15000});
const selectDevice = deviceSelector();
let checked;
function target() {
  const device = selectDevice(adb('devices','-l'));
  assert(!checked || device.proof === checked, '测试期间 ADB 连接已改变，请重新检查并启动测试');
  return device;
}
function shell(...args) {
  assert(checked, '请先核对控制台和测试设备');
  return adb('-s',target().serial,'shell',...args);
}
const activity=pkg+'/.MainActivity';
function assertProbeScope(s) {
  // The probe may be stopped before launch. Scope service readiness and app
  // process liveness are separate; a shared test must never touch other apps.
  if(s.scopeMode===undefined || s.scopeMode===false)return;
  assert(s.scopeMode===true && !s.scopeError &&
    Array.isArray(s.scopePackages) && s.scopePackages.length===1 && s.scopePackages[0]===pkg &&
    (s.scopeCount===undefined || s.scopeCount===1),
    '作用域共享测试需要信号台已连接 LSPosed，且作用域中只有信号探针。请检查作用域并刷新后再试。');
}
async function request(op,extra={}) {
  assert(checked || op === 'state', '请先核对控制台和测试设备');
  // Also require an atomic check by the phone in case membership changes in transit.
  if(op!=='state')await request('state');
  const {proof} = target();
  const r=await fetch(origin+'/api/test',{method:'POST',redirect:'error',
      headers:{Origin:origin,'Content-Type':'application/json','X-Signal-Lab':'1','X-Signal-Device':proof},
      body:JSON.stringify({...extra,op,pkg,probeOnly:true}),signal:AbortSignal.timeout(15000)});
  if(r.status===404) throw Error('请先用本项目的 web.mjs 启动本机服务');
  const data=await r.json();
  if(!r.ok || data.error) throw Error(data.error || '本地服务请求失败');
  assert(r.headers.get('x-signal-device') === proof, '未收到匹配的设备标识，请检查本机服务版本');
  // Older Web processes forward the new phone's state but cannot discard drafts.
  if(r.headers.get('x-signal-capture')!=='2')delete data.captureProtocol;
  assert.equal(data.pkg,pkg,'控制台目标已改变，停止测试');
  assertProbeScope(data);
  checked = proof;
  return data;
}
const panel='top.kyarurat.signallab';
function launch(...args) {
  shell('am','force-stop',pkg);
  shell('am','start','-W','-n',activity,...args);
}
async function finish() {
  // Bringing the panel to the front pauses CaptureActivity and cancels its scan.
  // A second client might have started one after the last test assertion.
  const s=await request('state');
  if(s.capturePause?.active || s.env.capturing)return;
  shell('am','force-stop',pkg);
  shell('am','start','-W','-n',panel+'/.PanelActivity');
}
function assertIdle(s,{requireMarker=false}={}) {
  assertProbeScope(s);
  // A pending capture temporarily turns GPS off before it has a ticket.
  assert(!s.capturePause?.active && !s.env.active && !s.env.capturing && !s.env.draft &&
    Object.values(s.config).every(c=>c.on===false),'请先退出环境、完成采集并关闭所有通道');
  if(requireMarker)assert(s.mockMarker===true,'本测试需要模拟位置标记已开启，未修改任何设置');
  return s;
}
async function idle(options) {
  return assertIdle(await request('state'),options);
}
async function until(read, message, ms=12000) {
  const deadline=Date.now()+ms;
  do {
    const result=await read();
    if(result) return result;
    await wait(350);
  } while(Date.now()<deadline);
  throw Error(message);
}
export {pkg, shell, activity, panel, request, assert, wait, launch, finish, idle, assertIdle, until};
