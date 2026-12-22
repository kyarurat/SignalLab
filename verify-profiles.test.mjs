// In-memory profile tests. No ADB, HTTP, external network or Android SDK required.
import test from 'node:test';
import assert from 'node:assert/strict';
import {verifyProfiles,checkMotion} from './verify-profiles.mjs';

const a='top.kyarurat.signalprobe',b=a+'.peer',other='example.other';
const shared={gps:{on:false,lat:0,lon:0},wifi:{on:true,ssid:'private-network'},ble:{on:false}};
const slot=n=>({slot:n,name:'private-slot-'+n,gps:n!==4,connection:n===6,wifi:n+10,ble:n,cells:1});
function fixture({editor=other,custom=false,intercept=()=>{},change=()=>{},refuse=()=>false}={}) {
  const data={revision:5,pkg:other,scopeMode:true,scopePackages:[a,b,other],scopeError:'',mockMarker:false,
    env:{replayVersion:2,active:6,capturing:false,draft:null,slots:[slot(2),slot(4),slot(6)]},
    profile:{editPkg:editor,mode:'shared',bindings:[],sharedSlot:6}};
  const bindings=new Map([[other,{mode:'location',slot:0,config:{...shared,gps:{on:true,lat:11,lon:22}}}]]);
  if(custom)bindings.set(b,{mode:'snapshot',slot:4,config:shared});
  const actions=[],reports=[];
  let actual,selftest,motion;
  const mode=pkg=>bindings.get(pkg)?.mode??(pkg?'follow':'shared');
  const effectiveSlot=pkg=>bindings.get(pkg)?.slot || data.profile.sharedSlot;
  function state(){
    const s=structuredClone(data);
    const pkg=s.profile.editPkg;
    s.profile.mode=mode(pkg);
    s.profile.bindings=[...bindings].map(([pkg,v])=>({pkg,mode:v.mode,slot:v.slot}));
    s.profile.anyGps=true;
    s.config=structuredClone(bindings.get(pkg)?.config??shared);
    s.motionVersion=1;
    if(s.config.gps.on)s.motion={mode:s.config.gps.motion?.mode??'fixed',meters:0};
    s.env.active=effectiveSlot(pkg);
    s.env.replay={gps:mode(pkg)==='snapshot' && s.config.gps.on};
    change(s,actions);
    return s;
  }
  const device={
    async request(payload){
      const {op,pkg,editPkg,expectedEditPkg,revision,config,slot,replay}=payload;
      assert.equal(payload.profilesOnly,true);
      assert(!Object.hasOwn(payload,'probeOnly'));
      if(op==='state')return state();
      assert.equal(pkg,other);
      assert.equal(revision,data.revision);
      assert(!refuse(payload,actions),'request rejected');
      actions.push({op,pkg:editPkg});
      if(op==='editProfile'){
        assert.equal(expectedEditPkg,data.profile.editPkg);
        data.profile.editPkg=editPkg;
      }else{
        assert([a,b].includes(editPkg),'attempt to modify shared or unrelated data');
        assert.equal(editPkg,data.profile.editPkg);
        switch(op){
          case 'apply':
            assert.deepEqual(config.wifi,shared.wifi);
            assert.deepEqual(config.ble,shared.ble);
            bindings.set(editPkg,{mode:'location',slot:0,config});
            break;
          case 'activate':
            assert.deepEqual(replay,payload.motion?{version:2,gps:true,connection:false,wifi:false,ble:false,cells:false}:{version:2});
            bindings.set(editPkg,{mode:'snapshot',slot,config:{...shared,gps:{on:slot!==4,lat:slot,lon:slot*2,
              accuracy:6.02,motion:payload.motion}}});
            break;
          case 'follow':
            assert(bindings.delete(editPkg));
            break;
          default:assert.fail('unexpected write');
        }
        data.revision++;
      }
      return state();
    },
    launch(pkg,fixed,m=false){assert([a,b].includes(pkg));actual=pkg;selftest=fixed;motion=m;},
    dump(pkg){
      assert.equal(pkg,actual);
      const entry=bindings.get(pkg);
      const profileMode=mode(pkg),n=effectiveSlot(pkg),record=slot(n);
      const common={confirmed:true,profileMode,slot:n,sharedSlot:data.profile.sharedSlot,revision:data.revision};
      const rows={
        STATUS:{active:true,selftest},
        NETWORK:{ready:true,linked:true,replayVersion:2,...common,savedGps:record.gps,savedConnection:record.connection,
          savedWifi:record.wifi,savedBle:record.ble,savedCells:record.cells,operator:false,transport:false,metered:false,ip:false},
        CONFIG:{available:true,selected:true,connected:true,enabled:record.gps,...common},
        LOCATION:{provider:'gps',api:'updates',registered:true}
      };
      if(selftest){
        const gps=entry.config.gps;
        rows.GPS={lat:gps.lat.toFixed(6),lon:gps.lon.toFixed(6),accuracy:gps.accuracy.toFixed(1)};
      }
      if(motion){
        const mode=entry.config.gps.motion?.mode??'fixed',moving=mode==='drift';
        rows.MOTION={running:true,confirmed:true,source:selftest?'selftest':'gps',revision:data.revision,
          mode,ageMs:50,count:10,durationMs:4550,outside:0,max:mode==='fixed'?0:2,
          matched:selftest?9:0,comparisonCount:selftest?9:0,step:moving?1:0,changes:moving?7:0,
          distance:mode==='fixed'?0:1,lat:11,lon:22,syntheticCount:0};
      }
      intercept({pkg,rows,data,bindings});
      return Object.entries(rows).map(([tag,v])=>'PROBE_'+tag+' '+Object.entries(v)
        .map(([key,value])=>key+'='+value).join(' ')).join('\n');
    },
    async until(read,message,ms){assert(ms>=30000);const result=await read();assert(result,message);return result;}
  };
  return {state,actions,reports,run:(args=[])=>verifyProfiles(device,args,msg=>reports.push(msg))};
}
function restored(f,initial){
  assert.deepEqual(f.state(),{...initial,revision:f.state().revision});
  assert(!/private-|example\.other|\d+\.\d+/.test(f.reports.join('\n')));
}

test('motion, GPS listener, snapshot, and the last offset after the other probe follows again',async()=>{
  const f=fixture(),initial=f.state();
  await f.run(['--motion-gps','--motion-slot=2']);
  assert.equal(f.reports.filter(x=>x.includes('offset')).length,3);
  assert.equal(f.reports.filter(x=>x.includes('GPS 回调')).length,1);
  assert.deepEqual(f.state(),{...initial,revision:f.state().revision});
});
test('motion rejects missing or stale callbacks, inconsistent samples, stuck drift, a changed offset and outliers',async()=>{
  assert.equal(checkMotion('',{revision:1},'drift',5),false);
  for(const mutate of [
    r=>{r.revision--;},r=>{r.ageMs=8000;}, r=>{r.outside++;},r=>{r.matched--;},r=>{r.max=5.1;},
    r=>{if(r.mode==='drift')r.changes=0;},r=>{if(r.mode==='offset')r.step=1;},
    r=>{if(r.source==='gps')r.count=0;}
  ]){
    const f=fixture({intercept:({rows})=>{if(rows.MOTION)mutate(rows.MOTION);}}),initial=f.state();
    await assert.rejects(f.run(['--motion-gps']));
    assert.deepEqual(f.state(),{...initial,revision:f.state().revision});
  }
});
test('motion with an empty GPS slot or older provider exits before any writes',async()=>{
  for(const [f,args] of [[fixture(),['--motion-slot=4']],[fixture({change:s=>delete s.motionVersion}),['--motion']]]){
    await assert.rejects(f.run(args));
    assert.deepEqual(f.actions,[]);
  }
});
test('two independent GPS readings and two existing slots, preserving shared and unrelated bindings',async()=>{
  const f=fixture(),initial=f.state();
  await f.run(['--slots=2,4']);
  assert.deepEqual(f.actions.filter(x=>x.op!=='editProfile').map(x=>[x.op,x.pkg]),
    [['apply',a],['apply',b],['activate',a],['activate',b],['follow',a],['follow',b]]);
  restored(f,initial);
});
for(const editor of ['',a,b]){
  test('without slots only GPS changes, original editor '+(editor||'shared')+' restored',async()=>{
    const f=fixture({editor}),initial=f.state();
    await f.run();
    assert(!f.actions.some(x=>x.op==='activate'));
    restored(f,initial);
  });
}
test('preflight never changes existing custom data, missing scope, permission, signature or bad slots',async()=>{
  for(const [options,args] of [
    [{custom:true}], [{change:s=>{s.scopePackages=[a,other];}}], [{editor:'example.orphan'}],
    [{intercept:({rows})=>{rows.LOCATION.registered=false;}}],
    [{intercept:({rows})=>{rows.CONFIG.available=false;}}],
    [{change:s=>{s.env.draft={};}}], [{},['--slots=2,2']], [{},['--slots=1,8']]
  ]){
    const f=fixture(options);
    await assert.rejects(f.run(args));
    assert.deepEqual(f.actions,[]);
  }
});
test('correct slot metadata with the wrong sample coordinates must fail',async()=>{
  const f=fixture({intercept:({rows})=>{
    if(rows.NETWORK.profileMode==='snapshot' && rows.GPS)rows.GPS.lat='0.000000';
  }}),initial=f.state();
  await assert.rejects(f.run(['--slots=2,4']),/探针未按期/);
  restored(f,initial);
});
test('failure before second binding is saved cleans only the first binding',async()=>{
  const f=fixture({refuse:q=>q.op==='apply' && q.editPkg===b}),initial=f.state();
  await assert.rejects(f.run(),/request rejected/);
  assert.deepEqual(f.actions.filter(x=>x.op==='follow').map(x=>x.pkg),[a]);
  restored(f,initial);
});
for(const [label,fail] of [
  ['a GPS sample from the wrong app',({rows,pkg,bindings})=>{
    if(pkg===a && rows.GPS)rows.GPS.lon=bindings.get(b).config.gps.lon.toFixed(6);
  }],
  ['wrong slot',({rows})=>{if(rows.NETWORK.profileMode==='snapshot')rows.NETWORK.slot=5;}],
  ['stale revision',({rows})=>{if(rows.GPS)rows.NETWORK.revision--;}],
  ['unconfirmed probe',({rows})=>{if(rows.GPS)rows.NETWORK.confirmed=false;}],
  ['removing one binding changes the other',({rows,pkg,bindings})=>{
    if(pkg===b && !bindings.has(a) && rows.GPS)rows.NETWORK.profileMode='follow';
  }]
]){
  test(label+' fails, both probes and editor restored',async()=>{
    const f=fixture({intercept:fail}),initial=f.state();
    await assert.rejects(f.run(label==='wrong slot'?['--slots=2,4']:[]),/探针未按期/);
    restored(f,initial);
  });
}
for(const what of ['revision','editor']){
  test('external '+what+' change stops cleanup instead of erasing user changes',async()=>{
    const f=fixture({intercept:({rows,data})=>{
      if(rows.GPS){if(what==='revision')data.revision++;else data.profile.editPkg='';}
    }});
    await assert.rejects(f.run(),/停止自动写入/);
    assert(!f.actions.some(x=>x.op==='follow'));
    assert.equal(f.actions.at(-1).op,'apply');
  });
}
