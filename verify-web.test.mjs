// Exercise the Web bridge without ADB, a listener, or any saved readings.
import assert from 'node:assert/strict';
import test from 'node:test';
import {randomUUID} from 'node:crypto';
import {dispatch} from './web.mjs';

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
