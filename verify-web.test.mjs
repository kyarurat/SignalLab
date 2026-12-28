// Exercise the Web bridge without ADB, a listener, or any saved readings.
import assert from 'node:assert/strict';
import test from 'node:test';
import {randomUUID} from 'node:crypto';
import {dispatch,readRequest} from './web.mjs';

function httpRequest(chunks, length) {
  const headers={origin:'http://127.0.0.1:8765','x-signal-lab':'1','content-type':'application/json'};
  if(length!==undefined)headers['content-length']=String(length);
  return Object.assign(chunks,{headers,headersDistinct:{'content-type':['application/json']}});
}
function fullRequest() {
  const body={op:'state',label:'测'.repeat(5300),value:1e20};
  body.label+='a'.repeat(16384-Buffer.byteLength(JSON.stringify(body)));
  return Buffer.from(JSON.stringify(body));
}
test('16 KiB of UTF-8 JSON survives HTTP chunking and the unpadded Base64url bridge',async()=>{
  const raw=fullRequest();
  const req=await readRequest(httpRequest([raw.subarray(0,1024),raw.subarray(1024)],raw.length));
  await dispatch(req,'device',async args=>{
    const encoded=args.at(-1);
    assert.equal(encoded.length,21846);
    assert.deepEqual(Buffer.from(encoded,'base64url'),raw);
    return 'Result: Bundle[{data=e30}]';
  });
});
test('oversized headers, chunked bodies and reserialized JSON are rejected',async()=>{
  const raw=fullRequest();
  await assert.rejects(readRequest(httpRequest([],16385)),{status:413});
  await assert.rejects(readRequest(httpRequest([raw,Buffer.from(' ')])),{status:413});
  const compact=raw.toString().replace(String(1e20),'1e20').replace('测','测a');
  assert(Buffer.byteLength(compact)<16384);
  const req=await readRequest(httpRequest([Buffer.from(compact)]));
  assert.equal(Buffer.byteLength(JSON.stringify(req)),16385);
  await assert.rejects(dispatch(req,'device',()=>assert.fail('oversized payload reached ADB')),{status:413});
});

const pkg='top.kyarurat.signalprobe';
const claim={op:'capture',pkg,revision:7,captureId:randomUUID(),pause:true};
function fixture({ticket=randomUUID(),start,abortFails=false,preparing=false}={}) {
  const calls=[];
  const reply=data=>'Result: Bundle[{data='+Buffer.from(JSON.stringify(data)).toString('base64url')+'}]';
  async function bridge(args,includeStderr) {
    assert.deepEqual(args.slice(0,3),['-s','device','shell']);
    if(args[3]==='am') {
      calls.push('start');
      assert.equal(includeStderr,true);
      assert.deepEqual(args.slice(4),['start','-n','top.kyarurat.signallab/.CaptureActivity','--es','ticket',ticket]);
      return start ? start() : 'Starting: Intent';
    }
    assert.equal(args[3],'content');
    const body=JSON.parse(Buffer.from(args.at(-1),'base64url'));
    calls.push(body.op);
    if(body.op==='capture') {
      return reply({pkg,revision:7,...(preparing?{capturePause:{active:true}}:{ticket})});
    }
    assert.deepEqual(body,{op:'captureAbort',pkg,revision:7,ticket});
    if(abortFails)throw Error('lost connection');
    return reply({pkg,revision:8});
  }
  return {calls,run:()=>dispatch(claim,'device',bridge)};
}
test('capture preparation never starts the activity',async()=>{
  const f=fixture({preparing:true});
  assert((await f.run()).capturePause.active);
  assert.deepEqual(f.calls,['capture']);
});
test('a successful start never returns a private ticket to the client',async()=>{
  const f=fixture();
  assert.deepEqual(await f.run(),{pkg,revision:7});
  assert.deepEqual(f.calls,['capture','start']);
});
test('invalid launch tickets never reach the shell',async()=>{
  const f=fixture({ticket:'not-a-ticket'});
  await assert.rejects(f.run(),/升级/);
  assert.deepEqual(f.calls,['capture']);
});
test('launch errors roll back only the ticket just issued',async()=>{
  for(const message of ['Error: Activity not started','Starting: Intent\nSecurityException',
      'Warning: Activity not started, intent has been delivered']) {
    const f=fixture({start:()=>message});
    await assert.rejects(f.run(),/无法打开采集页面/);
    assert.deepEqual(f.calls,['capture','start','captureAbort']);
  }
});
test('a lost connection still attempts rollback and reports the original failure',async()=>{
  const f=fixture({start(){throw Error('launch timeout');},abortFails:true});
  await assert.rejects(f.run(),/launch timeout/);
  assert.deepEqual(f.calls,['capture','start','captureAbort']);
});
