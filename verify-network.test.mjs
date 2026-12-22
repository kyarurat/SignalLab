// In-memory network checks. No Android device, network request or local service.
import assert from 'node:assert/strict';
import test from 'node:test';
import {verifyNetwork} from './verify-network.mjs';

const basic=['gps','connection','wifi','ble','cells'];
const advanced=['operator','transport','metered','ip'];
const off=Object.fromEntries([...basic,...advanced].map(k=>[k,false]));
const config={gps:{on:false},wifi:{on:false},ble:{on:false}};
function fixture({offline=false,alter=()=>{}}={}) {
  const saved={slot:1,name:'private slot name',capturedAt:10,savedAt:11,gps:true,connection:false,
    wifi:3,ble:0,cells:3,networkStatus:'ok',networkType:'CELLULAR',hasNetwork:true,networkAvailable:true,
    hasOperator:true,hasTransport:true,hasMetered:true,hasIp:true,hasDns:true,hasLink:true,
    hasPublicIp:true,publicIpStatus:'ok'};
  const s={config,revision:1,online:true,mockMarker:true,captureProtocol:2,env:{
    slots:[saved],active:0,replayVersion:2,replay:off,capturing:false,draft:null}};
  const env=s.env,observed=[],reports=[],removed=[];
  let broadcasts=0,finished=false,done=false;
  const device={
    idle:async ({requireMarker})=>{assert(requireMarker);return structuredClone(s);},
    launch:()=>{done=false;}, finish:()=>{finished=true;},
    async until(read,message){
      const result=await read();
      assert(result,message);
      return result;
    },
    async request(op,params={}) {
      if(op==='state'){
        if(env.capturing)env.capturing=false;
        return structuredClone(s);
      }
      assert.equal(params.revision,s.revision);
      const {slot,captureId,publicIp,replay={},name}=params;
      switch(op) {
        case 'capture':
          env.capturing=true;
          env.captureId=captureId;
          env.draft={captureId,capturedAt:20,gps:!offline,connection:!offline,wifi:offline?0:2,ble:1,cells:offline?0:1,
            networkStatus:offline?'offline':'ok',networkType:offline?'':'WIFI',hasNetwork:true,networkAvailable:!offline,
            hasOperator:!offline,hasTransport:!offline,hasMetered:!offline,hasIp:!offline,hasDns:!offline,hasLink:!offline,
            hasPublicIp:publicIp,publicIpStatus:publicIp?'ok':''};
          break;
        case 'store':
          assert.equal(slot,2);
          assert.equal(captureId,env.captureId);
          env.slots.push({...env.draft,slot,name,savedAt:21});
          env.draft=null;
          break;
        case 'activate': {
          if('version' in replay && (replay.version!==2 || Object.entries(replay).some(([k,v])=>
            k!=='version' && (!Object.hasOwn(off,k) || typeof v!=='boolean'))))throw Error('输入');
          env.active=slot;
          const r=env.slots.find(x=>x.slot===slot);
          const flags={...off};
          for(const key of basic)flags[key]=!!r[key] && (!replay.version || replay[key]!==false);
          for(const key of advanced)flags[key]=replay.version===2 && replay[key]===true &&
            r['has'+key[0].toUpperCase()+key.slice(1)];
          env.replay=flags;
          s.config={gps:{on:flags.gps},ble:{on:flags.ble},wifi:{on:flags.wifi || flags.connection}};
          observed.push({slot,...flags});
          break;
        }
        case 'reset':
          env.active=0;
          env.replay=off;
          s.config=config;
          break;
        case 'delete':
          assert.equal(slot,2);
          removed.push(slot);
          env.slots=env.slots.filter(x=>x.slot!==slot);
          break;
        default:throw Error('unexpected action '+op);
      }
      done=false;
      s.revision++;
      return structuredClone(s);
    },
    shell(command) {
      if(command==='am') {
        assert(!offline);
        broadcasts++;
        done=true;
        return;
      }
      assert.equal(command,'dumpsys');
      const r=env.slots.find(x=>x.slot===env.active);
      const api={
        slot:env.active,revision:s.revision,replayVersion:2,confirmed:true,...env.replay,
        full:false,dnsReplay:false,publicIp:false,link:false,
        savedStatus:r?.networkStatus??'none',savedWifi:r?.wifi??0,savedBle:r?.ble??0,savedCells:r?.cells??0,
        savedGps:!!r?.gps,savedConnection:!!r?.connection,savedPublicIp:!!r?.hasPublicIp,
        savedDns:Number(!!r?.hasDns),savedAddresses:r?.hasIp?3:0,savedLink:!!r?.hasLink,
        liveReady:true,liveAvailable:!offline,liveTransportPresent:!offline,liveMeteredPresent:!offline,
        liveWifi:!offline,liveLink:!offline,liveDns:offline?0:2,liveCells:0,liveAddresses:offline?0:2,
        shownWifi:!offline && (!env.replay.transport || r?.networkType==='WIFI'),
        shownAddresses:offline?0:2,shownCells:0,available:!offline,validated:!offline,
        networkStatus:offline?'offline':'ok',cellsMatch:'unknown',operatorMatch:'unknown',statusMatch:true,
        state:done?'done':'idle',dns:'ok',https:'ok',httpCode:200,ipv4:'ok',ipv6:'ok',
        first:'ok,ok,200,ok,ok',second:'ok,ok,200,ok,ok'
      };
      for(const key of ['dns','link','transport','metered','ip'])api[key+'Match']=offline?'unknown':true;
      alter(api,s);
      return 'PROBE_STATUS active=true selftest=false ticks=1\nPROBE_NETWORK ready=true linked=true '+
        Object.entries(api).map(([k,v])=>k+'='+v).join(' ');
    }
  };
  return {run:(options=[])=>verifyNetwork(device,options,v=>reports.push(v)),observed,reports,removed,s,
    broadcasts:()=>broadcasts, finished:()=>finished};
}
test('advanced opt-in, independent WLAN switches, different saved counts and default restoration',async()=>{
  const f=fixture();
  await f.run(['--wifi','--public-ip','--compare-slot=1']);
  assert(f.observed.some(x=>x.wifi && !x.connection && x.metered && !x.ip));
  assert(f.observed.some(x=>!x.wifi && x.connection && !x.metered && x.ip));
  assert(f.observed.some(x=>x.slot===1 && x.transport && x.ip));
  assert(advanced.every(k=>!f.observed.at(-1)[k]));
  assert(f.broadcasts()>1 && f.finished());
  assert.deepEqual(f.removed,[2]);
  assert(!f.reports.join(' ').includes('private slot name'));
});
test('offline checks leave saved network rows visible without sending any broadcasts',async()=>{
  const f=fixture({offline:true});
  await f.run(['--offline','--compare-slot=1']);
  assert.equal(f.broadcasts(),0);
  assert(f.reports.some(v=>v.includes('无法核对')));
  assert.deepEqual(f.removed,[2]);
});
for(const key of ['dnsMatch','statusMatch','linkMatch','meteredMatch','operatorMatch','ipMatch','cellsMatch','transportMatch']){
  test(key+' mismatch fails and restores the test slot',async()=>{
    const f=fixture({alter:api=>{if(api.ip && api.metered)api[key]=false;}});
    await assert.rejects(f.run(),/API 读数/);
    assert.deepEqual(f.removed,[2]);
    assert.equal(f.s.env.active,0);
    assert(f.finished());
  });
}
test('stale advanced data is rejected after returning to the default controls',async()=>{
  let optedIn=false;
  const f=fixture({alter:api=>{
    if(api.ip)optedIn=true;
    if(optedIn && !api.ip && api.slot)api.ipMatch=false;
  }});
  await assert.rejects(f.run(),/API 读数/);
  assert.deepEqual(f.removed,[2]);
  assert.equal(f.s.env.active,0);
});
test('read-only flags and an absent live reference cannot pass',async()=>{
  for(const invalid of [{link:true},{liveReady:false},{dnsMatch:'unknown'},{confirmed:false}]){
    const f=fixture({alter:api=>{if(api.slot)Object.assign(api,invalid);}});
    await assert.rejects(f.run(),/只读|对照不可用|API 读数/);
    assert.deepEqual(f.removed,[2]);
  }
});
test('a changed revision stops the run without deleting, resetting or changing the foreground app',async()=>{
  const f=fixture({alter:(api,s)=>{if(api.slot)s.revision++;}});
  await assert.rejects(f.run(),/停止自动操作/);
  assert.equal(f.s.env.active,2);
  assert.deepEqual(f.removed,[]);
  assert(!f.finished());
});
