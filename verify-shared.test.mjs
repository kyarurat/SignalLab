import {test} from 'node:test';
import assert from 'node:assert/strict';
import {inspect,verify} from './verify-shared.mjs';
const base={scopeMode:true,scopeCount:2,scopePackages:['example.a','example.b'],scopeOnline:2,scopeSynced:2,revision:5};
const noWait=async()=>{};
test('shared diagnostics require two online apps at the same stable revision',async()=>{
  const rows=[{scopeSynced:1},{revision:4},{},{},{}];
  const message=await verify(async()=>({...base,...rows.shift()}),noWait);
  assert.equal(rows.length,1);
  assert(!message.includes('example'));
});
test('shared diagnostics reject single-app mode, inconsistent counts, offline and partial sync',async()=>{
  assert.throws(()=>inspect({...base,scopeMode:false}));
  assert.throws(()=>inspect({...base,scopeOnline:1}));
  for(const patch of [{scopeSynced:1},{scopeOnline:1,scopeSynced:1},{scopeError:'unavailable'},
      {env:{capturing:true}},{capturePause:{active:true}}])
    await assert.rejects(verify(async()=>({...base,...patch}),noWait));
});
