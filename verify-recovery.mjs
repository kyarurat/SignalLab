// Use the real controller and probe. Only the launch of CaptureActivity is fault-injected.
import {randomUUID} from 'node:crypto';
import {isDeepStrictEqual} from 'node:util';
import {dispatch} from './web.mjs';
import {testGps, hasTestFix, verifyCapture} from './verify-capture.mjs';
import {activity,assert,finish,idle,launch,panel,pkg,request,shell,until,wait} from './test-device.mjs';

const base=await idle({requireMarker:true});
assert(base.captureProtocol===2 && base.supportsFallback,'请检查手机端、探针和电脑端版本');
// The phone's WebView can keep polling even when it is behind the probe.
// Restart the idle provider without its Activity before the first write.
shell('am','force-stop',panel);
assert((await idle({requireMarker:true})).revision===base.revision,'重启前后配置已改变');
const target={...base.config,gps:testGps};
const paused={...target,gps:{...testGps,on:false}};
let revision, captureId;
const conflict='采集或配置已变化，停止测试，不覆盖其他操作';
const dump=()=>shell('dumpsys','activity',activity);
const probeReady=()=>until(()=>hasTestFix(dump()),'探针没有收到设置的 GPS 模拟位置',18000);

function check(s, state) {
  const preparing=state==='paused';
  assert(s.revision===revision+(preparing?1:state==='restored'?2:0) &&
    s.mockMarker===true && !s.env.active && !s.env.draft &&
    isDeepStrictEqual(s.config,preparing?paused:target) &&
    (preparing ? s.capturePause?.active && s.capturePause.captureId===captureId &&
      (!s.env.capturing || s.env.captureId===captureId) : !s.capturePause && !s.env.capturing),conflict);
}
async function prepare() {
  captureId=randomUUID();
  const s=await request('capture',{pause:true,captureId,revision});
  check(s,'paused');
  await until(async()=>{
    const r=await request('state');
    check(r,'paused');
    return r.online && r.capturePause.ready && r.capturePause.acknowledged &&
      /PROBE_CONFIG .*enabled=false .*confirmed=true/.test(dump());
  },'目标未确认暂停',12000);
}
async function restored() {
  check(await request('state'),'restored');
  revision+=2;
  captureId=undefined;
}
async function failedLaunch(silent) {
  await prepare();
  const claim={op:'capture',pkg,probeOnly:true,pause:true,captureId,revision:revision+1};
  let launches=0,aborts=0,badTicketRejected=false;
  async function device(args,checkStderr) {
    assert.deepEqual(args.slice(0,3),['-s','pinned','shell']);
    if(args[3]==='am') {
      launches++;
      assert(checkStderr && args[4]==='start' && args[6]==='top.kyarurat.signallab/.CaptureActivity');
      const wrong=await dispatch({op:'captureAbort',pkg,probeOnly:true,revision:claim.revision,ticket:randomUUID()},
        'pinned',args=>shell(...args.slice(3)));
      badTicketRejected=!!wrong.error;
      return silent?'Starting: Intent':'Error: Activity not started';
    }
    assert.equal(args[3],'content');
    const body=JSON.parse(Buffer.from(args.at(-1),'base64url'));
    if(body.op==='captureAbort')aborts++;
    return shell(...args.slice(3));
  }
  const start=performance.now();
  const attempt=dispatch(claim,'pinned',device);
  if(silent) {
    const active=await attempt;
    check(active,'paused');
    assert(active.env.capturing && !active.ticket);
    await probeReady(); // No state request may trigger the restoration.
    assert(performance.now()-start>=11500,'未认领的票据过早失效');
  } else {
    await assert.rejects(attempt,/无法打开采集页面/);
    assert(performance.now()-start<12000,'启动出错后只等到了票据超时');
  }
  assert(launches===1 && aborts===(silent?0:1) && badTicketRejected,'未验证票据归属与撤销');
  await restored();
  await probeReady();
}

try {
  const s=await request('apply',{config:target,revision:base.revision});
  revision=base.revision+1;
  check(s,'active');
  launch();
  await probeReady();
  const start=performance.now();
  await prepare();
  await assert.rejects(verifyCapture(),/完成采集/);
  await assert.rejects(request('captureCancel',{captureId:randomUUID(),revision:revision+1}),/匹配/);
  check(await request('state'),'paused');
  console.log('PASS  正在准备时拒绝第二个测试和错误会话的取消请求');
  // Only observe the probe for the rest of the deadline. An admin state poll
  // would itself perform maintenance and hide a broken background restore.
  await wait(Math.max(0,27500-(performance.now()-start)));
  await probeReady();
  assert(performance.now()-start>=29500,'准备阶段过早结束');
  await restored();
  console.log('PASS  停止面板轮询后，30 秒准备超时，探针再次收到设置的模拟位置');
  await failedLaunch(false);
  console.log('PASS  模拟启动报错，手机拒绝错误票据，原票据即时撤销并恢复');
  await failedLaunch(true);
  console.log('PASS  模拟启动无响应，12 秒未认领后自动回收并恢复');
  await prepare();
  shell('am','force-stop',panel);
  await restored();
  await probeReady();
  console.log('PASS  准备期间信号台进程被终止，重新连接后恢复原有模拟位置');
} finally {
  if(revision!==undefined) {
    let s=await request('state');
    if(s.capturePause?.active) {
      check(s,'paused');
      if(!s.env.capturing)s=await request('captureCancel',{captureId,revision:revision+1});
      else s=await until(async()=>{
        const r=await request('state');
        if(!r.capturePause?.active)return r;
        check(r,'paused');
      },'测试票据尚未释放',16000);
    }
    check(s,captureId && s.revision===revision+2?'restored':'active');
    const result=await request('apply',{config:base.config,revision:s.revision});
    assert(isDeepStrictEqual(base.config,result.config),'测试配置未恢复');
    await finish();
  }
}
