// Real device, location on, no usable GPS fix. Never write a slot or change the marker policy.
import { randomUUID } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import { isDeepStrictEqual } from 'node:util';
import assert from 'node:assert/strict';
import * as live from './test-device.mjs';

const gps={on:true,fallback:true,lat:39.9042,lon:116.4074,accuracy:4,satelliteLimit:0};
export {gps as testGps};

// Keep the coordinates out of errors and logs. A system fix or controller status
// alone does not establish that the GPS listener received the test position.
export function hasTestFix(dump) {
  const rows=dump.split(/\r?\n/).map(s=>s.trim());
  function fields(prefix) {
    const row=rows.find(s=>s.startsWith(prefix+' ')) || '';
    return Object.fromEntries(row.split(/\s+/).slice(1).map(kv=>kv.split('=')));
  }
  const app=fields('PROBE_STATUS'), config=fields('PROBE_CONFIG');
  const mock=fields('PROBE_MOCK'), fix=fields('PROBE_LOCATION provider=gps api=updates');
  return app.active==='true' && app.selftest==='false' &&
    ['available','selected','enabled','fallback','connected','confirmed','mockMarker'].every(k=>config[k]==='true') &&
    mock.state==='mock' && mock.isMock==='true' && mock.tagged==='true' &&
    fix.registered==='true' && fix.state==='synthetic' && /^[1-9]\d*$/.test(fix.synthetic) &&
    fix.fresh==='true' && /^\d+$/.test(fix.ageMs) && Number(fix.ageMs)<=5500 &&
    fix.lat===gps.lat.toFixed(6) && fix.lon===gps.lon.toFixed(6) &&
    fix.accuracy===gps.accuracy.toFixed(1) && fix.isMock==='true';
}

export async function verifyCapture(device=live, clock=Date.now, report=console.log) {
  const {request,launch,finish,shell,activity,until,idle}=device;
  const base=await idle({requireMarker:true});
  assert(base.captureProtocol===2,'请先升级信号台至支持按会话清理采集结果的版本');
  assert(base.supportsFallback,'无定位补发测试需要 Android 12 或更新版本');
  const target={...base.config,gps};
  const paused={...target,gps:{...gps,on:false}};
  let revision=base.revision, captureId, capturedAt, pauseSeen=false, started=false;
  const conflict='采集或配置已被其他操作更改，停止测试且不覆盖当前设置';

  function checkPaused(s) {
    assert(s.revision===revision+1 && s.mockMarker===true &&
      s.capturePause?.active && s.capturePause.captureId===captureId &&
      (!s.env.capturing || s.env.captureId===captureId) &&
      isDeepStrictEqual(s.config,paused),conflict);
    pauseSeen=true;
  }
  function checkRestored(s,expected) {
    assert(!s.capturePause?.active && !s.env.capturing && !s.env.active &&
      (!s.env.draft || (captureId && s.env.draft.captureId===captureId &&
        Number.isSafeInteger(s.env.draft.capturedAt) && (capturedAt==null || s.env.draft.capturedAt===capturedAt))) &&
      s.revision===expected && s.mockMarker===true &&
      isDeepStrictEqual(s.config,target),conflict);
  }
  async function checkProbe() {
    launch();
    await until(()=>hasTestFix(shell('dumpsys','activity',activity)),
      '未收到本次模拟的 GPS 持续回调，请检查系统定位、权限、作用域和 GPS 实际信号',25000);
  }
  async function prepare() {
    captureId=randomUUID();
    pauseSeen=false;
    const start=clock();
    const s=await request('capture',{pause:true,captureId,revision});
    checkPaused(s);
    assert(!s.env.capturing,'尚未确认暂停就开始了采集');
    await until(async()=>{
      const r=await request('state');
      checkPaused(r);
      return r.online && r.capturePause.acknowledged && r.capturePause.ready;
    },'等待探针确认暂停超时',12000);
    assert(clock()-start>=2500,'未等待环境恢复就绪');
  }

  async function cleanup() {
    let s=await request('state');
    // Only cancel our exact pending pause. Once the phone is capturing, never
    // force-stop it. Wait for a normal completion, including a cancelled scan.
    if(s.capturePause?.active) {
      assert(captureId,conflict);
      checkPaused(s);
      if(!s.env.capturing) {
        s=await request('captureCancel',{captureId,revision:revision+1});
      } else {
        s=await until(async()=>{
          const r=await request('state');
          if(!r.capturePause?.active)return r;
          checkPaused(r);
          return false;
        },'本次采集仍未完成，未改写当前设置',live.captureTimeout);
      }
    }
    // Applying the test config increments once. Each acknowledged pause and
    // automatic restore increments twice. Never adopt arbitrary state revisions.
    const expected=captureId && pauseSeen ? revision+2 : revision;
    checkRestored(s,expected);
    try {
      if(s.env.draft) {
        const cleared=await request('discard',{captureId,capturedAt:s.env.draft.capturedAt,revision:expected});
        assert(!cleared.env.draft,'未能清理本次采集的临时结果');
      }
    } finally {
      // Discard can fail independently. Restoring is still safe at the *owned*
      // revision. In particular, never store real readings just to remove them.
      if(s.env.draft)checkRestored(await request('state'),expected);
      const restored=await request('apply',{config:base.config,revision:expected});
      assert(isDeepStrictEqual(restored.config,base.config) && restored.mockMarker===true,
        '测试前的配置未恢复');
      await finish();
    }
  }

  try {
    const applied=await request('apply',{config:target,revision});
    revision++;
    checkRestored(applied,revision);
    started=true;
    await checkProbe();
    await assert.rejects(request('capture',{pause:false,captureId:randomUUID(),revision}),/确认/,
      '未经确认不应开始采集');
    report('PASS  GPS 模拟回调匹配，未经确认不会开始采集');

    await prepare();
    const cancelled=await request('captureCancel',{captureId,revision:revision+1});
    checkRestored(cancelled,revision+2);
    revision+=2;
    captureId=undefined;
    report('PASS  探针确认暂停，取消准备后恢复定位配置');

    await prepare();
    const active=await request('capture',{pause:true,captureId,revision:revision+1});
    checkPaused(active);
    assert(active.env.capturing,'未进入采集状态');
    const completed=await until(async()=>{
      const r=await request('state');
      if(r.capturePause?.active) {
        checkPaused(r);
        return false;
      }
      return r;
    },'采集未在预期时间内结束',live.captureTimeout);
    checkRestored(completed,revision+2);
    assert(completed.env.draft?.captureId===captureId,'未收到本次采集的草稿');
    capturedAt=completed.env.draft.capturedAt;
    assert(!/mockMarker|isMock|tagged/i.test(JSON.stringify(completed.env.draft)),
      '草稿摘要不应包含模拟标记字段');
    report('PASS  采集期间暂停定位修改，完成后恢复原测试配置');
    await checkProbe();
    report('PASS  恢复后探针收到新的 GPS 模拟回调，坐标、精度和两个标记均匹配');
  } finally {
    if(started)await cleanup();
  }
}

if (import.meta.main ?? (process.argv[1] && pathToFileURL(process.argv[1]).href===import.meta.url)) {
  await verifyCapture();
}
