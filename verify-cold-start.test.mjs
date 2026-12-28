import test from 'node:test';
import assert from 'node:assert/strict';
import {sampleMatches,verifyColdStart} from './verify-cold-start.mjs';

const probe='top.kyarurat.signalprobe', other='example.other';
const output='PROBE_STATUS active=true selftest=true ticks=1\nPROBE_GPS lat=12.345678 lon=-67.890123 accuracy=17.0 satellites=3';
const quiet=()=>{};
function device(){
  const base={gps:{on:false},wifi:{on:false},ble:{on:false}};
  const state={pkg:other,revision:10,scopeMode:true,scopePhase:'ready',scopeCache:'ready',
    scopePackages:[other,probe],profile:{editPkg:'',mode:'shared',bindings:[{pkg:other,slot:1}]},
    env:{},config:base,scopeOnline:1,scopeSynced:1,probeSynced:true};
  let stopped=false;
  return {
    state,ops:[],launches:0,
    request(req){
      stopped=false;
      if(req.op!=='state'){
        assert.equal(req.revision,state.revision);
        assert.equal(req.pkg,other);
        this.ops.push(req.op);
      }
      if(req.op==='editProfile'){
        assert.equal(req.expectedEditPkg,state.profile.editPkg);
        state.profile.editPkg=req.editPkg;
        state.profile.mode=req.editPkg?'follow':'shared';
      }else if(req.op==='apply' || req.op==='follow'){
        assert.equal(req.editPkg,probe);
        assert.equal(state.profile.editPkg,probe);
        state.revision++;
        if(req.op==='apply'){
          state.config=req.config;
          state.profile.mode='location';
          state.profile.bindings.push({pkg:probe,slot:0});
        }else{
          state.profile.bindings.pop();
          state.profile.mode='follow';
          state.config=base;
        }
      }else assert.equal(req.op,'state');
      return structuredClone(state);
    },
    stopProbe(){},
    stopLab(){stopped=true;},
    stopped:()=>stopped,
    launch(){assert(stopped);this.launches++;},
    read(){assert(stopped);return output;},
    async wait(){assert(stopped);}
  };
}
test('both launches are independent and the original selection is restored',async()=>{
  const d=device();
  await verifyColdStart(d,quiet);
  assert.equal(d.launches,2);
  assert.deepEqual(d.ops,['editProfile','apply','follow','editProfile']);
  assert.equal(d.state.profile.editPkg,'');
  assert.deepEqual(d.state.profile.bindings,[{pkg:other,slot:1}]);
});
test('abort before modifying a bound probe or an active capture',async()=>{
  for(const change of [d=>d.state.profile.bindings.push({pkg:probe}),d=>d.state.env.draft={}]) {
    const d=device();
    change(d);
    await assert.rejects(verifyColdStart(d,quiet),/不会覆盖/);
    assert.deepEqual(d.ops,[]);
  }
});
test('restore on a failed reading, but never undo a concurrent edit',async()=>{
  const d=device();
  d.read=()=>'';
  await assert.rejects(verifyColdStart(d,quiet),/首次检查/);
  assert.deepEqual(d.ops,['editProfile','apply','follow','editProfile']);
  const otherEdit=device();
  otherEdit.read=()=>{otherEdit.state.revision++;return '';};
  await assert.rejects(verifyColdStart(otherEdit,quiet),/停止自动写入/);
  assert.deepEqual(otherEdit.ops,['editProfile','apply']);
});
test('only the fixed probe sample with all expected fields is accepted',()=>{
  assert(sampleMatches(output));
  assert(!sampleMatches(output.replace('selftest=true','selftest=false')));
  assert(!sampleMatches(output.replace('satellites=3','satellites=30')));
});
test('recover after losing a reply to a successful edit or rollback',async()=>{
  for(const action of ['editProfile','apply','follow']){
    const d=device(),request=d.request.bind(d);
    let lost=false;
    d.request=req=>{
      const result=request(req);
      if(req.op===action && !lost){lost=true;throw Error('lost response');}
      return result;
    };
    if(action==='follow')await verifyColdStart(d,quiet);
    else await assert.rejects(verifyColdStart(d,quiet),/lost response/);
    assert.equal(d.state.profile.editPkg,'');
    assert.deepEqual(d.state.profile.bindings,[{pkg:other,slot:1}]);
    assert.equal(d.ops.filter(op=>op==='follow').length,action==='editProfile'?0:1);
  }
});
test('a stop failure cannot skip cleanup',async()=>{
  const d=device();
  d.stopProbe=()=>{throw Error('stop failed');};
  await assert.rejects(verifyColdStart(d,quiet),/stop failed/);
  assert.equal(d.state.profile.editPkg,'');
  assert.deepEqual(d.state.profile.bindings,[{pkg:other,slot:1}]);
});
