// Read-only. Use the already-running local panel, without selecting, launching or changing apps.
import {setTimeout as wait} from 'node:timers/promises';
const origin='http://127.0.0.1:8765';

export function inspect(s) {
  if(s?.scopeMode!==true)throw Error('需要现代版信号台');
  if(s.scopeError)return {ready:false,message:'等待作用域服务连接'};
  const {scopeCount:count,scopeOnline:online,scopeSynced:synced,revision}=s;
  if(![count,online,synced,revision].every(Number.isSafeInteger) || synced<0 || synced>online ||
      online>count || count!==new Set(s.scopePackages).size)throw Error('作用域统计无效，请更新信号台');
  if(count<2)return {ready:false,message:'需要在 LSPosed 里勾选至少两个普通应用'};
  const ready=synced>=2 && synced===online && !s.capturePause?.active && !s.env?.capturing;
  return {ready,revision,online,synced,message:'作用域 '+count+' 个，在线 '+online+' 个，同步当前配置 '+synced+' 个'};
}

export async function verify(read,sleep=wait) {
  let last;
  for(let i=0;i<20;i++){
    if(i)await sleep(1000);
    const current=inspect(await read());
    if(current.ready && last?.ready && current.revision===last.revision && current.online===last.online)
      return current.message;
    last=current;
  }
  throw Error(last.message+'。请确认两款应用已重启并同时保持在线');
}

async function state(){
  const response=await fetch(origin+'/api',{method:'POST',redirect:'error',signal:AbortSignal.timeout(10000),
    headers:{Origin:origin,'Content-Type':'application/json','X-Signal-Lab':'1'},body:JSON.stringify({op:'state'})});
  if(!response.ok)throw Error('无法读取本地信号台');
  return response.json();
}
if(import.meta.main){
  try{console.log('PASS',await verify(state),'。仅验证配置同步，不代表应用已经读取位置。');}
  catch(error){console.error(error.message);process.exitCode=1;}
}
