// Run the packaged panel with synthetic state. No ADB, network, or saved readings.
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';

const asset = file => readFileSync(new URL('./module/assets/panel/'+file, import.meta.url),'utf8');
const html = asset('index.html'), script = asset('app.js');
const defaults = {version:2,gps:true,connection:true,wifi:true,ble:true,cells:true,
  operator:false,transport:false,metered:false,ip:false};
const probe = 'top.kyarurat.signalprobe';
const tick = () => new Promise(resolve => setImmediate(resolve));

// Only the DOM operations used by the panel. Read checkbox defaults from the actual HTML.
async function panel({pkg='example.target',legacy=false,web=false,scope}={}) {
  const ids = new Map(), get = id => ids.get(id);
  class Element {
    dataset = {};
    attrs = new Map();
    selectors = new Map();
    children = [];
    cloneNode(){return new Element();}
    get childElementCount(){return this.children.length;}
    classList = {toggle(){},remove(){}};
    set id(id){this.name=id; ids.set(id,this);}
    get id(){return this.name;}
    set value(v){this.val=String(v);}
    get value(){return this.val;}
    get valueAsNumber(){return Number(this.val);}
    setAttribute(k,v){this.attrs.set(k,v);}
    getAttribute(k){return this.attrs.get(k);}
    removeAttribute(k){this.attrs.delete(k);}
    querySelector(k){
      if(!this.selectors.has(k))this.selectors.set(k,new Element());
      return this.selectors.get(k);
    }
    querySelectorAll(){return [...ids.values()].filter(e => e.className==='use');}
    after(...items){this.siblingsAfter=items;}
    focus(){this.focused=true;}
    scrollIntoView(){this.scrolled=true;}
    addEventListener(){}
    replaceChildren(...items){this.children=[]; this.append(...items);}
    append(...items){for(const el of items)this.children.push(...(el.fragment ? el.children : [el]));}
    showModal(){assert(!this.open,'dialog opened twice: '+this.id);this.open=true;}
    close(){this.open=false;}
  }
  for(const [tag,id] of html.matchAll(/<[^>]*\bid="([^"]+)"[^>]*>/g)) {
    const el=new Element();
    el.id=id;
    el.defaultChecked=el.checked=/\schecked\b/.test(tag);
  }
  get('channel').content={firstElementChild:{cloneNode:()=>new Element()}};
  const document={getElementById:get,body:new Element(),addEventListener(){},querySelector(){return null;},
    createElement:()=>new Element(),createDocumentFragment:()=>Object.assign(new Element(),{fragment:true})};
  const env={replayVersion:legacy ? undefined : 2,replay:legacy ? {full:false} : {},active:0,
    slots:[{slot:1,connection:true,wifi:3,ble:4,cells:1,gps:true,hasOperator:true,hasTransport:true,hasMetered:true,hasIp:true},
      {slot:2,wifi:0,ble:0,cells:0,hasMetered:true}]};
  const state={pkg,revision:4,config:{gps:{},wifi:{},ble:{}},env,...scope};
  const sent=[];
  function request(body){
    const data=JSON.parse(body);
    if(data.op==='apps')return JSON.stringify({apps:[{pkg:'example.target',label:'Test A'},{pkg:'other.app',label:'Outside'}]});
    if(data.op!=='state')sent.push(data);
    if(data.op==='editProfile'){
      state.profile.editPkg=data.editPkg;
      state.profile.mode=data.editPkg ? state.profile.bindings.find(row=>row.pkg===data.editPkg)?.mode || 'follow' : 'shared';
    }
    if(data.op==='capture'){
      if(data.captureId){
        delete state.capturePause;
        env.capturing=true;
      }else if(data.pause)state.capturePause={captureId:'example-capture',active:true,ready:true};
    }
    if(data.op==='select'){
      state.pkg=data.pkg;
      state.revision++;
    }
    if(data.op==='activate'){
      state.revision++;
      env.active=data.slot;
      env.replay=data.replay || {};
    }
    if(data.op==='apply'){
      state.revision++;
      state.config=data.config;
    }
    return JSON.stringify(state);
  }
  let poll,pollDelay;
  const window={addEventListener(){},Signal:web ? undefined : {request}};
  runInNewContext(script,{window,document,AbortController,TextEncoder,clearTimeout(){},
    setTimeout(fn,ms){if(fn.name==='poll'){poll=fn;pollDelay=ms;}},
    fetch:async(_,opts)=>({ok:true,json:async()=>JSON.parse(request(opts.body))})});
  await tick();
  const open=()=>get('env-open').onclick();
  open();
  const toggle=key=>{
    const input=get('replay-'+key);
    assert.equal(input.disabled,false);
    input.checked=!input.checked;
    input.onchange();
  };
  const apply=async(slot=1)=>{
    const button=get('slot-use-'+slot);
    assert.equal(button.disabled,false);
    button.onclick();
    await tick();
    return sent.at(-1).replay;
  };
  return {state,get,poll,open,toggle,apply,sent,pollDelay:()=>pollDelay};
}

test('repeated clicks preserve open dialogs and the pending confirmation',async()=>{
  const {get,open,toggle,apply}=await panel();
  toggle('operator');
  open();
  assert.equal(get('replay-operator').checked,true);
  get('slot-delete-1').onclick();
  assert(get('confirm').open);
  const remove=get('yes').onclick;
  get('slot-delete-2').onclick();
  assert.equal(get('yes').onclick,remove);
  assert.match(get('reason').textContent,/槽位 1/);
  get('confirm').close();
  await apply();
  get('manager').onclick();
  get('manager').onclick();
  assert(get('scope-help').open);
  get('close-help').onclick();
  await Promise.all([get('choose').onclick(),get('choose').onclick()]);
  const other=get('apps').children[1];
  other.onclick();
  assert(get('confirm').open);
  const select=get('yes').onclick;
  other.onclick();
  assert.equal(get('yes').onclick,select);
});
test('the Bluetooth list description handles missing and empty snapshots',async()=>{
  const {get,state,poll}=await panel();
  const description=get('channels').children.find(card=>card.dataset.id==='ble').querySelector('.description');
  state.config.bleList=true;
  for(const slot of [9,2,1]){
    state.env.active=slot;
    state.revision++;
    await poll();
    assert.match(description.textContent,slot===1 ? /记录的 4 个设备/ : /未找到蓝牙设备记录/);
  }
});
test('every target starts with basic fields only, and read-only fields have no inputs',async()=>{
  for(const pkg of ['example.target',probe]){
    const {get,apply}=await panel({pkg,web:pkg!==probe});
    for(const key of ['publicIp','dns','link','available','validated','full'])assert.equal(get('replay-'+key),undefined);
    assert.deepEqual(await apply(),defaults);
  }
});
test('pending choices survive polling but advanced choices do not carry over',async()=>{
  const {get,open,poll,toggle,apply}=await panel();
  for(const key of ['connection','operator','ip','metered','transport'])toggle(key);
  await poll();
  assert.deepEqual(await apply(),{...defaults,connection:false,operator:true,ip:true,metered:true,transport:true});
  open();
  assert.match(get('replay-active').textContent,/运营商/);
  assert.doesNotMatch(get('replay-active').textContent,/WLAN 连接/);
  assert.deepEqual(await apply(),defaults);
});
test('unavailable and unchecked fields cannot silently activate an empty snapshot',async()=>{
  const {get,toggle,apply}=await panel();
  assert.equal(get('slot-use-2').disabled,true);
  for(const key of ['gps','connection','wifi','ble','cells'])toggle(key);
  assert.equal(get('slot-use-1').disabled,true);
  toggle('metered');
  assert.match(get('slot-plan-2').textContent,/计费状态/);
  assert.deepEqual(await apply(2),{...defaults,gps:false,connection:false,wifi:false,ble:false,cells:false,metered:true});
});
test('switching target or reopening after cancel clears pending choices',async()=>{
  const {get,open,poll,state,toggle,apply}=await panel({web:true});
  toggle('operator');
  state.pkg=probe;
  await poll();
  assert.equal(get('replay-operator').checked,false);
  toggle('transport');
  get('env-close').onclick();
  open();
  assert.deepEqual(await apply(),defaults);
});
test('older controllers never receive a full replay request or implicit network defaults',async()=>{
  for(const pkg of [probe,'example.target']){
    const {get,apply}=await panel({legacy:true,pkg});
    assert.equal(get('replay-options').hidden,true);
    assert.deepEqual(await apply(),pkg===probe ? {cells:false,transport:false,ip:false} : undefined);
  }
});

const sharing = ()=>({scopeMode:true,scopeCount:2,scopeOnline:1,scopePackages:['example.target',probe],scopeError:''});
test('scoped apps without labels are searchable by package only',async()=>{
  const {get}=await panel({scope:sharing()});
  get('env-close').onclick();
  await get('choose').onclick();
  get('search').value='undefined';
  get('search').oninput();
  assert.equal(get('apps').children[0].textContent,'没有找到匹配的应用');
  get('search').value='SIGNALPROBE';
  get('search').oninput();
  assert.equal(get('apps').children[0].children[1].textContent,probe);
});
test('shared picker uses the approved list, preserves drafts and does not reset the selected slot',async()=>{
  const {get,state,sent,apply}=await panel({scope:sharing()});
  assert.match(get('scope-summary').textContent,/2 个应用 · 1 个在线/);
  assert.match(get('env-target').textContent,/全部共享应用/);
  await apply();
  get('gps-lat').value='17';
  get('gps-lat').oninput();
  await get('choose').onclick();
  assert.match(get('picker-title').textContent,/查看/);
  const rows=get('apps').children;
  assert.deepEqual(rows.map(row=>row.children[1].textContent),['Test A',probe]);
  await rows[1].onclick();
  assert.deepEqual(sent.at(-1),{op:'select',pkg:probe,scopeMode:true,revision:5});
  assert(!get('confirm').open);
  assert.equal(state.env.active,1);
  assert.equal(get('pkg').textContent,probe);
  assert.equal(get('gps-lat').value,'17');
  assert.equal(get('apply').disabled,false);
  assert.equal(get('dock').hidden,false);
});
test('refresh works without an observer and stale placeholder readings stay hidden',async()=>{
  const {get,state,poll,sent}=await panel({web:true,scope:{...sharing(),scopePackages:[],scopeCount:0,scopeOnline:0}});
  get('env-close').onclick();
  state.online=true;
  state.config.gps.on=true;
  state.revision++;
  await poll();
  assert.equal(get('label').textContent,'暂无应用');
  assert.equal(get('pkg').textContent,'');
  assert.equal(get('online').textContent,'暂无读数');
  assert.equal(get('launch').disabled,true);
  assert.equal(get('reset').disabled,false);
  assert.equal(get('refresh-scope').disabled,false);
  await get('refresh-scope').onclick();
  assert.deepEqual(sent.at(-1),{op:'refreshScope',pkg:state.pkg,revision:5});
  await get('choose').onclick();
  assert.match(get('apps').children[0].textContent,/暂无/);
});
test('a disconnected shared framework suspends delivery and hides old package data',async()=>{
  const {get,state,poll,toggle}=await panel({scope:sharing()});
  toggle('operator');
  Object.assign(state,{scopePackages:[],scopeCount:0,scopeOnline:0,scopeError:'服务未连接'});
  await poll();
  assert.match(get('scope-summary').textContent,/作用域共享 · 暂停分发/);
  assert.equal(get('scope-error').textContent,'服务未连接');
  assert.equal(get('replay-operator').checked,false);
  assert.equal(get('slot-use-1').disabled,false);
  assert.equal(get('launch').disabled,true);
  assert.equal(get('pkg').textContent,'');
  assert.equal(get('refresh-scope').disabled,false);
});
test('moving to a legacy controller closes a stale picker and shows single-app mode',async()=>{
  const {get,state,poll}=await panel({scope:sharing()});
  get('env-close').onclick();
  await get('choose').onclick();
  state.scopeMode=false;
  state.scopeError='示例错误';
  await poll();
  assert.equal(get('picker').open,false);
  assert.equal(get('scope-error').textContent,'示例错误');
  assert.match(get('scope-summary').textContent,/单应用/);
  assert.equal(get('refresh-scope').disabled,false);
  await get('choose').onclick();
  assert.match(get('picker-hint').textContent,/原应用/);
  assert.equal(get('apps').children[1].children[1].textContent,'Outside');
  const old=await panel();
  assert.equal(old.get('scope-bar').hidden,true);
  assert.equal(old.get('target-title').textContent,'目标应用');
  assert.equal(old.get('profiles').hidden,true);
});

const profiles = ()=>({...sharing(),profile:{editPkg:'',mode:'shared',sharedSlot:1,anyGps:true,
  bindings:[{pkg:probe,mode:'location',slot:0},{pkg:'old.app',mode:'snapshot',slot:1}]},
  config:{gps:{on:false,lat:30,lon:0,accuracy:5,fallback:false},wifi:{on:false},ble:{on:false}},
  captureProtocol:2});

test('cold startup waits for a confirmed scope and distinguishes cached settings from live sessions',async()=>{
  const scope={...profiles(),scopePhase:'connecting',scopeCache:'pending',scopeError:'服务未连接，暂停分发',
    scopePackages:[],scopeCount:0,scopeOnline:0,scopeSynced:0};
  const {get,state,poll}=await panel({scope});
  assert.equal(get('scope-error').hidden,true);
  assert.match(get('scope-summary').textContent,/正在连接/);
  assert.doesNotMatch(get('scope-summary').textContent,/暂停|0 个应用/);
  assert.equal(get('online').hidden,true);
  assert.doesNotMatch(get('label').textContent,/暂无应用/);
  assert.equal(get('launch').disabled,true);
  assert.equal(get('choose').disabled,true);
  assert.equal(get('manager').disabled,false);
  assert.equal(get('refresh-scope').disabled,false);
  assert.equal(get('gps-lat').disabled,false);
  await get('refresh-scope').onclick();
  assert.match(get('toast').textContent,/正在连接/);
  Object.assign(state,{scopePhase:'ready',scopeError:''});
  await poll();
  assert.match(get('scope-summary').textContent,/0 个应用/);
  assert.equal(get('label').textContent,'暂无应用');
  assert.match(get('scope-text').textContent,/勾选应用/);
  Object.assign(state,{scopePackages:[state.pkg],scopeCount:1});
  await poll();
  assert.match(get('scope-text').textContent,/正在同步启动配置/);
  state.scopeCache='ready';
  await poll();
  assert.match(get('scope-text').textContent,/启动配置已同步/);
  assert.doesNotMatch(get('scope-summary').textContent,/0 个已同步/);
  assert.equal(get('launch').disabled,false);
  assert.equal(get('choose').disabled,false);
  assert.equal(get('online').hidden,false);
  for (const [cache,hint] of [['failed',/刷新作用域/],['unsupported',/保持信号台运行/]]) {
    state.scopeCache=cache;
    await poll();
    assert.match(get('scope-text').textContent,hint);
    assert.equal(get('gps-lat').disabled,false);
  }
});

test('reconnecting never treats stale membership as authorization or a removal',async()=>{
  const scope={...profiles(),scopePhase:'ready',scopeCache:'ready',online:true};
  Object.assign(scope.profile,{editPkg:probe,mode:'location'});
  const {get,state,poll}=await panel({scope,web:true});
  assert.equal(get('gps-lat').disabled,false);
  await get('choose').onclick();
  Object.assign(state,{scopePhase:'offline',scopeError:'服务未连接，暂停分发'});
  await poll();
  assert.equal(get('picker').open,false);
  assert.equal(get('scope-error').hidden,false);
  assert.doesNotMatch(get('scope-error').textContent,/暂停分发/);
  assert.match(get('scope-text').textContent,/上次同步/);
  assert.match(get('profile-hint').textContent,/确认/);
  assert.match(get('env-block').textContent,/等待作用域/);
  assert.equal(get('profile-select').children.some(row=>row.textContent.includes('作用域外')),false);
  assert.equal(get('profile-select').value,probe);
  assert.equal(get('gps-lat').disabled,true);
  assert.equal(get('slot-use-1').disabled,true);
  assert.equal(get('pkg').textContent,'');
  assert.equal(get('launch').disabled,true);
  Object.assign(state,{scopePhase:'ready',scopeError:'',scopePackages:[],scopeCount:0,scopeOnline:0});
  await poll();
  assert.match(get('profile-hint').textContent,/不在可用作用域/);
  assert.equal(get('profile-select').children.some(row=>row.textContent.includes('作用域外')),true);
  assert.equal(get('gps-lat').disabled,true);
  Object.assign(state,sharing());
  await poll();
  assert.equal(get('scope-error').hidden,true);
  assert.equal(get('gps-lat').disabled,false);
  assert.equal(get('pkg').textContent,state.pkg);
});

test('offline edits save locally and wait for a connection to sync',async()=>{
  const scope={...profiles(),scopePhase:'offline',scopeCache:'pending',scopePackages:[],scopeCount:0,scopeError:'暂停分发'};
  const {get,sent}=await panel({scope});
  get('env-close').onclick();
  get('gps-lat').value='33';
  get('gps-lat').oninput();
  assert.equal(get('apply').disabled,false);
  get('apply').onclick();
  await tick();
  assert.equal(sent.at(-1).op,'apply');
  assert.equal(sent.at(-1).config.gps.lat,33);
  assert.match(get('toast').textContent,/等待连接后同步/);
});

test('observation and profile editing are separate, and only GPS is editable per app',async()=>{
  const {get,sent,open,state,apply}=await panel({scope:profiles(),web:true});
  get('env-close').onclick();
  assert.equal(get('wifi-ssid').disabled,false);
  get('profile-select').value=probe;
  await get('profile-select').onchange();
  assert.deepEqual(sent.at(-1),{op:'editProfile',pkg:'example.target',revision:4,editPkg:probe,expectedEditPkg:''});
  assert.equal(get('pkg').textContent,'example.target');
  assert.equal(get('profile-mode').textContent,'独立定位');
  assert.equal(get('wifi-ssid').disabled,true);
  assert.equal(get('ble-address').disabled,true);
  assert.equal(get('gps-lat').disabled,false);
  get('gps-lat').value='33';
  get('gps-lat').oninput();
  assert.equal(get('profile-select').disabled,true);
  get('apply').onclick();
  await tick();
  const saved=sent.at(-1);
  assert.equal(saved.op,'apply');
  assert.equal(saved.config.gps.lat,33);
  assert.equal(saved.editPkg,probe);
  assert.deepEqual(saved.config.wifi,state.config.wifi);
  open();
  assert.equal(get('slot-use-1').textContent,'绑定');
  assert.match(get('store-hint').textContent,/「绑定」/);
  await apply();
  assert.equal(sent.at(-1).editPkg,probe);
  assert.equal(sent.at(-1).pkg,'example.target');
  await get('profile-current').onclick();
  assert.equal(sent.at(-1).editPkg,'example.target');
  assert.equal(sent.at(-1).expectedEditPkg,probe);
  await get('profile-current').onclick();
  assert.equal(sent.at(-1).editPkg,'');
  assert.equal(sent.at(-1).expectedEditPkg,'example.target');
  assert.equal(get('ble-address').disabled,false);
});

test('out-of-scope bindings can only be cleared, and shared reset stays separate',async()=>{
  const {get,sent}=await panel({scope:profiles()});
  get('env-close').onclick();
  get('profile-select').value='old.app';
  await get('profile-select').onchange();
  assert.equal(get('profile-select').value,'old.app');
  assert.equal(get('gps-lat').disabled,true);
  assert.equal(get('profile-reset-all').disabled,true);
  assert.equal(get('mock-marker').disabled,true);
  assert.equal(get('reset').disabled,false);
  await get('reset').onclick();
  assert.equal(sent.at(-1).op,'follow');
  assert.equal(sent.at(-1).editPkg,'old.app');
  get('profile-select').value='';
  await get('profile-select').onchange();
  await get('reset').onclick();
  assert.equal(sent.at(-1).op,'reset');
  assert.equal(sent.at(-1).editPkg,'');
  get('profile-reset-all').onclick();
  assert.match(get('reason').textContent,/快照不会删除/);
  assert.equal(sent.at(-1).op,'reset');
  get('yes').onclick();
  await tick();
  assert.equal(sent.at(-1).op,'resetAll');
});

test('snapshot warnings list every binding, and a stale confirmation cannot affect a new editor',async()=>{
  const {get,state,sent,poll}=await panel({scope:profiles()});
  get('slot-delete-1').onclick();
  assert.match(get('reason').textContent,/共享配置/);
  assert.match(get('reason').textContent,/old\.app/);
  state.profile.editPkg=probe;
  state.profile.mode='location';
  await poll();
  assert.equal(get('confirm').open,false);
  get('yes').onclick();
  assert(!sent.length);
  get('gps-lat').value='7';
  get('gps-lat').oninput();
  state.profile.editPkg='';
  state.profile.mode='shared';
  await poll();
  assert.equal(get('apply').disabled,true);
  get('apply').onclick();
  assert(!sent.length);
  get('cancel').onclick();
  assert.equal(get('gps-lat').value,'30');
});

test('capture honors GPS on any profile and preserves editPkg through pause handoff',async()=>{
  const scope=profiles();
  scope.profile.editPkg=probe;
  scope.profile.mode='location';
  const {get,sent}=await panel({scope});
  get('capture').onclick();
  assert.equal(get('confirm').open,true);
  get('yes').onclick();
  await tick();
  assert.deepEqual(sent.map(req=>[req.op,req.editPkg,req.pause,req.captureId]),
    [['capture',probe,true,undefined],['capture',probe,true,'example-capture']]);
});

const defaultMotion={mode:'fixed',radius:5,intervalMs:1000,periodMs:10000,focus:2};
function motionScope(motion) {
  const scope=profiles();
  scope.motionVersion=1;
  scope.config.gps.on=true;
  if(motion)scope.config.gps.motion=motion;
  scope.config.wifi={on:false,ssid:'Lab',bssid:'02:00:00:00:00:01',rssi:-60};
  scope.config.ble={on:false,name:'Example',address:'02:00:00:00:00:02',rssi:-70};
  scope.motion={mode:motion?.mode||'fixed',meters:0,tick:0,lat:30,lon:0};
  return scope;
}
function input(get,id,value){
  const el=get(id);
  assert.equal(el.disabled,false);
  el.value=value;
  el.oninput();
}

test('fixed defaults work with saved coordinates, and older hosts receive no motion fields',async()=>{
  for(const supported of [true,false]){
    const scope=motionScope();
    if(!supported)delete scope.motionVersion;
    const {get,apply,sent}=await panel({scope});
    assert.equal(get('gps-motion').hidden,!supported);
    assert.equal(get('snapshot-motion').hidden,!supported);
    assert.equal(get('gps-motion-drift').disabled,!supported);
    assert.equal(get('gps-motion-fixed').getAttribute('aria-pressed'),'true');
    assert.equal(get('dock').hidden,true);
    await apply();
    assert.deepEqual(sent.at(-1).motion,supported ? defaultMotion : undefined);
    input(get,'gps-lon',120);
    get('apply').onclick();
    await tick();
    assert.deepEqual(sent.at(-1).config.gps.motion,supported ? defaultMotion : undefined);
  }
});

test('drift presets, custom radius, timing and concentration round trip for shared and independent edits',async()=>{
  for(const web of [true,false]){
    const scope=motionScope();
    if(!web)Object.assign(scope.profile,{editPkg:probe,mode:'location'});
    const {state,get,poll,sent}=await panel({web,scope});
    get('env-close').onclick();
    get('gps-motion-drift').onclick();
    assert.equal(get('dock').hidden,false);
    assert.equal(get('simulation-map').disabled,true);
    get('gps-motion-radius-3').onclick();
    assert.equal(get('gps-motion-radius').value,'3');
    input(get,'gps-motion-slider',100);
    assert.equal(get('gps-motion-radius').value,'10');
    input(get,'gps-motion-radius',3.5);
    input(get,'gps-motion-intervalMs',0.5);
    input(get,'gps-motion-periodMs',2.032);
    get('gps-motion-focus').value=0;
    get('gps-motion-focus').onchange();
    Object.assign(state.motion,{lat:30.000011,lon:-0.000021,meters:2.456,tick:2});
    await poll();
    assert.equal(get('gps-motion-live').hidden,false);
    assert.equal(get('gps-motion-offset-value').textContent,'偏移 2.46 m');
    assert.equal(get('gps-motion-output').textContent,'30.0000110, -0.0000210');
    assert.equal(get('gps-motion-drift').getAttribute('aria-pressed'),'true');
    assert.equal(get('gps-motion-radius').value,'3.5');
    get('apply').onclick();
    await tick();
    const saved=sent.at(-1);
    assert.equal(saved.editPkg,web ? '' : probe);
    assert.deepEqual(saved.config.gps.motion,{mode:'drift',radius:3.5,intervalMs:500,periodMs:2032,focus:0});
    assert.equal(saved.config.gps.lat,30);
    assert.equal(saved.config.gps.lon,0);
    assert.equal(get('dock').hidden,true);
    assert.equal(get('simulation-map').disabled,false);
  }
});

test('motion validation reveals invalid settings, ignores inactive timings and never resends the seed',async()=>{
  const scope=motionScope({...defaultMotion,mode:'drift',start:5000,seed:77});
  const {get,sent}=await panel({scope});
  get('env-close').onclick();
  for(const [key,value] of [['radius',0.09],['radius',1001],['intervalMs',0.49],
                           ['intervalMs',60.001],['periodMs',120.1],['periodMs',1.99],['periodMs',2.0001]]){
    const id='gps-motion-'+key;
    input(get,id,value);
    get('apply').onclick();
    assert.equal(get(id).getAttribute('aria-invalid'),'true');
    assert.equal(get(id).focused,true);
    assert(!sent.length);
    get('cancel').onclick();
    assert.equal(get('dock').hidden,true);
  }
  input(get,'gps-motion-periodMs',0);
  get('gps-motion-offset').onclick();
  input(get,'gps-motion-radius',0.1);
  get('apply').onclick();
  await tick();
  assert.deepEqual(sent.at(-1).config.gps.motion,{...defaultMotion,mode:'offset',radius:0.1});
  get('gps-motion-fixed').onclick();
  get('apply').onclick();
  await tick();
  assert.equal(sent.at(-1).config.gps.motion.mode,'fixed');
});

test('snapshot binding uses its own pending motion only for a recorded and selected GPS position',async()=>{
  const scope=motionScope({...defaultMotion,mode:'offset',start:7,seed:77});
  Object.assign(scope.profile,{editPkg:probe,mode:'location'});
  const {get,open,poll,toggle,sent,apply}=await panel({scope,web:true});
  assert.match(get('snapshot-motion-summary').textContent,/随机偏移/);
  get('replay-motion-drift').onclick();
  input(get,'replay-motion-radius',1000);
  input(get,'replay-motion-intervalMs',60);
  input(get,'replay-motion-periodMs',120);
  await poll();
  assert.equal(get('dock').hidden,true);
  assert.equal(get('gps-motion-radius').value,'5');
  assert.match(get('snapshot-motion-summary').textContent,/平滑漂移 · 1000 m/);
  await apply();
  assert.equal(sent.at(-1).editPkg,probe);
  assert.deepEqual(sent.at(-1).motion,{...defaultMotion,mode:'drift',radius:1000,intervalMs:60000,periodMs:120000});
  open();
  toggle('gps');
  assert.equal(get('snapshot-motion').hidden,true);
  await apply();
  assert.equal(sent.at(-1).motion,undefined);
  open();
  toggle('metered');
  await apply(2);
  assert.equal(sent.at(-1).motion,undefined);
  open();
  get('replay-motion-drift').onclick();
  input(get,'replay-motion-radius',0);
  get('slot-use-1').onclick();
  await tick();
  assert.equal(sent.length,3);
  assert.equal(get('snapshot-motion').open,true);
  assert.equal(get('replay-motion-radius').focused,true);
  get('env-close').onclick();
  input(get,'gps-lon',120);
  get('apply').onclick();
  await tick();
  assert.deepEqual(sent.at(-1).config.gps.motion,{...defaultMotion,mode:'offset'});
});

test('fast polling updates just the output, pauses for capture and protects stale profile drafts',async()=>{
  const scope=motionScope({...defaultMotion,mode:'drift',intervalMs:500});
  const {get,state,poll,sent,pollDelay}=await panel({scope});
  assert(pollDelay()<=500);
  state.capturePause={active:true};
  await poll();
  assert.equal(get('gps-motion-drift').disabled,true);
  assert.equal(get('gps-motion-live').hidden,true);
  delete state.capturePause;
  await poll();
  assert.equal(get('gps-motion-live').hidden,false);
  get('env-close').onclick();
  input(get,'gps-motion-radius',7);
  state.profile.editPkg=probe;
  state.profile.mode='location';
  state.config.gps.motion.radius=42;
  await poll();
  assert.equal(get('gps-motion-radius').value,'7');
  assert.equal(get('gps-motion-radius').disabled,true);
  get('apply').onclick();
  assert(!sent.length);
  get('cancel').onclick();
  assert.equal(get('gps-motion-radius').value,'42');
});
