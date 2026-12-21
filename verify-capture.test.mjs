// Pure in-memory regression. No ADB, HTTP service, or physical device.
import test from 'node:test';
import assert from 'node:assert/strict';
import {assertIdle} from './test-device.mjs';
import {hasTestFix, verifyCapture} from './verify-capture.mjs';

const dump=`PROBE_STATUS active=true selftest=false ticks=1
PROBE_CONFIG available=true selected=true enabled=true fallback=true connected=true confirmed=true mockMarker=true
PROBE_MOCK state=mock provider=network api=updates isMock=true tagged=true ageMs=200 marked=2
PROBE_LOCATION provider=gps api=updates registered=true state=synthetic count=2 synthetic=2 unmarked=0 empty=0 ageMs=210 fresh=true lat=39.904200 lon=116.407400 accuracy=4.0 isMock=true`;

test('only a fresh marked GPS update matching the test settings counts',()=>{
  assert(hasTestFix(dump));
  for(const value of ['active=true','selftest=false','confirmed=true','mockMarker=true',
    'tagged=true','provider=gps','api=updates registered=true','state=synthetic',
    'synthetic=2','fresh=true','lat=39.904200','lon=116.407400','accuracy=4.0']) {
    assert(!hasTestFix(dump.replace(value,'missing')),value);
  }
  assert(!hasTestFix(dump.replace('ageMs=210','ageMs=6000')));
  assert(!hasTestFix(dump.replace('4.0 isMock=true','4.0 isMock=false')));
  assert(!hasTestFix(dump.replace('api=updates registered','api=last registered')));
});

function fixture({change=()=>{},failDiscard=false}={}) {
  const original={gps:{on:false,lat:0,lon:0},wifi:{on:false},ble:{on:false}};
  const state={revision:4,config:structuredClone(original),captureProtocol:2,
    supportsFallback:true,online:true,mockMarker:true,capturePause:null,
    env:{active:0,capturing:false,draft:null}};
  const actions=[];
  let now=0;
  function restore() {
    state.config.gps.on=true;
    state.revision++;
    state.capturePause=null;
    state.env.capturing=false;
    delete state.env.captureId;
  }
  const device={
    idle:async options=>assertIdle(structuredClone(state),options),
    launch:()=>actions.push('launch'), finish:()=>actions.push('finish'),
    shell:()=>dump,
    until:async(fn,message)=>{
      now+=3000;
      const result=await fn();
      assert(result,message);
      return result;
    },
    async request(op,params={}) {
      const {revision,captureId,capturedAt,config,pause}=params;
      if(op!=='state'){
        actions.push(op);
        assert.equal(revision,state.revision);
      }
      switch(op) {
        case 'apply':
          state.config=structuredClone(config);
          state.revision++;
          break;
        case 'capture':
          if(!pause)throw Error('需要确认');
          if(state.capturePause){
            assert.equal(captureId,state.capturePause.captureId);
            state.env.capturing=true;
            state.env.captureId=captureId;
          } else {
            assert.match(captureId,/^[a-f0-9-]{36}$/);
            state.capturePause={active:true,captureId,ready:true,acknowledged:true};
            state.config.gps.on=false;
            state.revision++;
          }
          break;
        case 'captureCancel':
          assert.equal(captureId,state.capturePause.captureId);
          assert(!state.env.capturing);
          restore();
          break;
        case 'state':
          if(state.env.capturing){
            state.env.draft={captureId:state.env.captureId,capturedAt:41,
              gps:false,connection:false,wifi:0,ble:0};
            restore();
          }
          break;
        case 'discard':
          assert.equal(captureId,state.env.draft.captureId);
          assert.equal(capturedAt,state.env.draft.capturedAt);
          if(failDiscard)throw Error('discard failed');
          state.env.draft=null;
          break;
        default: assert.fail('unexpected operation '+op);
      }
      change(state,op);
      return structuredClone(state);
    }
  };
  return {state,original,actions,run:()=>verifyCapture(device,()=>now,()=>{})};
}

test('a preparation, a draft, marker off or an old protocol blocks every write',async()=>{
  for(const initial of [{capturePause:{active:true}}, {env:{capturing:true}},
    {env:{draft:{}}},{mockMarker:false},{captureProtocol:undefined}]){
    const f=fixture();
    Object.assign(f.state,initial);
    await assert.rejects(f.run());
    assert.deepEqual(f.actions,[]);
  }
});

test('discard an empty draft by session and timestamp, then restore',async()=>{
  const f=fixture();
  await f.run();
  assert.deepEqual(f.state.config,f.original);
  assert.equal(f.state.env.draft,null);
  assert.deepEqual(f.actions,['apply','launch','capture','capture','captureCancel',
    'capture','capture','launch','discard','apply','finish']);
});

test('a failed discard still restores the initial config and fails the test',async()=>{
  const f=fixture({failDiscard:true});
  await assert.rejects(f.run(),/discard failed/);
  assert.deepEqual(f.state.config,f.original);
  assert(f.state.env.draft);
  assert.equal(f.actions.at(-1),'finish');
});

test('a foreign pause must not be cancelled or overwritten',async()=>{
  const f=fixture({change(s){if(s.capturePause)s.capturePause.captureId='foreign';}});
  await assert.rejects(f.run(),/其他操作/);
  assert.deepEqual(f.actions,['apply','launch','capture','capture']);
});

test('when acknowledgement times out only the owned preparation is cancelled',async()=>{
  const f=fixture({change(s){if(s.capturePause)s.capturePause.acknowledged=false;}});
  await assert.rejects(f.run(),/确认暂停超时/);
  assert.equal(f.state.capturePause,null);
  assert.deepEqual(f.state.config,f.original);
  assert.deepEqual(f.actions.slice(-3),['captureCancel','apply','finish']);
});

test('a lost response after capture starts still cleans up the completed draft',async()=>{
  const f=fixture({change(s,op){
    if(op==='capture' && s.env.capturing)throw Error('lost response');
  }});
  await assert.rejects(f.run(),/lost response/);
  assert.equal(f.state.env.draft,null);
  assert.deepEqual(f.state.config,f.original);
  assert.deepEqual(f.actions.slice(-3),['discard','apply','finish']);
});

test('neither a foreign draft nor a newer revision belongs to this test',async()=>{
  for(const replace of [s=>s.env.draft.captureId='foreign',s=>s.revision++]){
    const f=fixture({change(s){if(s.env.draft)replace(s);}});
    await assert.rejects(f.run(),/其他操作/);
    assert(!f.actions.includes('discard') && !f.actions.includes('finish'));
    assert.equal(f.actions.filter(op=>op==='apply').length,1);
  }
});

test('a replacement draft with a different timestamp is never discarded',async()=>{
  let seen=false;
  const f=fixture({change(s){
    if(!s.env.draft)return;
    if(seen)s.env.draft.capturedAt++;
    seen=true;
  }});
  await assert.rejects(f.run(),/其他操作/);
  assert(!f.actions.includes('discard'));
});
