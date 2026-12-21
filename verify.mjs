import {shell, activity, request, assert, wait, idle, launch, finish} from './test-device.mjs';
function checks(lines) {
  const dump=shell('dumpsys','activity',activity);
  return dump.includes('active=true selftest=true') && lines.every(s=>dump.includes(s));
}
async function expectProbe(lines){
  for(let i=0;i<15;i++) {
    if(checks(lines))return;
    await wait(500);
  }
  throw Error('探针返回值未在限定时间内达到期望，请检查 LSPosed 作用域、前台及权限');
}
const base=await idle({requireMarker:true});
const defaults=['lat=31.230400 lon=121.473700 accuracy=10.0 satellites=8',
  'ssid="ProbeWiFi" bssid=02:11:22:33:44:66 rssi=-55','address=02:11:22:33:44:55 rssi=-62'];
const testConfig={gps:{on:true,lat:39.9042,lon:116.4074,accuracy:4,satelliteLimit:3},
  wifi:{on:true,ssid:'Lab-WiFi',bssid:'02:00:00:00:00:11',rssi:-50},
  ble:{on:true,name:'Lab-BLE',address:'02:00:00:00:00:22',rssi:-60}};
let testRevision;
try{
  launch('--ez','selftest','true');
  await expectProbe(defaults);
  let initial;
  for(let i=0;i<10;i++) {
    initial=await request('state');
    if(initial.online && Object.keys(initial.readings).length===3)break;
    await wait(500);
  }
  assert(initial.online && initial.revision===base.revision,'未连接探针或配置已被更改');
  console.log('PASS  原始固定样本及进程连接');
  const applied=await request('apply',{config:testConfig,revision:initial.revision});
  testRevision=applied.revision;
  await expectProbe(['lat=39.904200 lon=116.407400 accuracy=4.0 satellites=3',
    'ssid="Lab-WiFi" bssid=02:00:00:00:00:11 rssi=-50','address=02:00:00:00:00:22 rssi=-60']);
  console.log('PASS  经纬度、精度、GNSS 上限、Wi-Fi、BLE 返回值');
  await wait(1200);
  const s=await request('state');
  for(const key of ['gps','wifi','ble']) {
    const v=s.readings[key];
    assert(v && v.raw!==v.out && v.ageMs<5000,'读数未同步 '+key);
  }
  console.log('PASS  电脑端原始值与生效值回传');
} finally {
  try {
    if(testRevision!==undefined){
      await request('apply',{config:base.config,revision:testRevision});
      await expectProbe(defaults);
      console.log('PASS  原配置与原始样本恢复');
    }
  } finally {
    await finish();
  }
}
