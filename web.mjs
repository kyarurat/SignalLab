// Run in the foreground with Node 24. No device access until a panel API request.
import { execFile } from 'node:child_process';
import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { pathToFileURL } from 'node:url';
import { promisify } from 'node:util';

const ADDRESS = '127.0.0.1';
const PORT = 8765;
const HOST = `${ADDRESS}:${PORT}`;
const ORIGIN = `http://${HOST}`;
const MAX_REQUEST_BYTES = 16 * 1024; // UTF-8 JSON, at most 21,846 unpadded Base64url characters.
const FILES = new Map([
  ['/', ['index.html', 'text/html']],
  ['/index.html', ['index.html', 'text/html']],
  ['/app.js', ['app.js', 'text/javascript']],
  ['/style.css', ['style.css', 'text/css']],
]);
const OPS = new Set(['state', 'apps', 'select', 'apply', 'reset', 'launch', 'manager','refreshScope',
  'mark', 'capture', 'captureCancel', 'discard', 'store', 'activate', 'delete',
  'editProfile', 'follow', 'resetAll']);
const PACKAGE = /^[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+$/;
const utf8 = new TextDecoder('utf-8', { fatal: true });
const run = promisify(execFile);

class PanelError extends Error {
  constructor(status, message) {
    super(message);
    this.status = status;
  }
}

function checkRequestSize(bytes) {
  if (bytes > MAX_REQUEST_BYTES) throw new PanelError(413, '请求内容过大。');
}

async function adb(args, includeStderr = false) {
  try {
    const { stdout, stderr } = await run('adb', args, {
      shell: false, windowsHide: true, encoding: 'utf8', timeout: 8000, maxBuffer: 2 * 1024 * 1024,
    });
    return includeStderr ? `${stdout}\n${stderr}` : stdout;
  } catch (e) {
    if (e.code === 'ENOENT') throw new PanelError(503, '找不到 adb，请检查电脑上的平台工具和 PATH。');
    if (e.killed) throw new PanelError(504, '手机响应超时，请检查 USB 连接。');
    throw new PanelError(502, 'ADB 操作失败，请检查手机连接和授权。');
  }
}

// Each process chooses its own device from the local ADB inventory. A request
// can assert a match but can never supply a serial for the server to select.
export function deviceSelector(configured = process.env.ANDROID_SERIAL) {
  const wanted = configured?.trim();
  let pinned;
  return (listing, expected) => {
    const online = listing.split(/\r?\n/).map(line => line.trim().split(/\s+/))
      .filter(([serial, state]) => state === 'device' && (!wanted || serial === wanted));
    if (!online.length) throw new PanelError(503, wanted ?
      'ANDROID_SERIAL 指定的设备未在线或未授权。' : '未找到已授权的在线设备，请检查 ADB 连接。');
    if (online.length !== 1) throw new PanelError(409, '请只连接一台在线设备，或设置唯一的 ANDROID_SERIAL。');
    const [serial, , ...attrs] = online[0];
    if (!serial || /^\?+$/.test(serial)) throw new PanelError(409, '无法识别设备序列号。');
    if (pinned && serial !== pinned) throw new PanelError(409, '设备已改变，请重新启动服务和测试脚本。');
    // The diagnostic header identifies this connection without logging the
    // serial. It is a mismatch guard, not a client authentication credential.
    const transport = attrs.find(s => /^transport_id:\d+$/.test(s)) || '';
    const proof = createHash('sha256').update(JSON.stringify([serial, transport])).digest('hex');
    if (expected !== undefined && expected !== proof) {
      throw new PanelError(409, '测试脚本与控制台未连接同一设备，请检查两端的 ANDROID_SERIAL。');
    }
    pinned = serial;
    return { serial, proof };
  };
}

const selectDevice = deviceSelector();

export async function dispatch(request, serial, runAdb = adb) {
  // JSON.stringify may expand compact numeric literals such as 1e20.
  const body = Buffer.from(JSON.stringify(request), 'utf8');
  checkRequestSize(body.length);
  const prefix = ['-s', serial, 'shell'];
  if (request.op === 'manager') {
    // adb joins the remote command arguments. Quote only this fixed su command.
    await runAdb([...prefix, 'su', '-c', "'sh /data/adb/modules/zygisk_lsposed/action.sh'"]);
    return { ok: true };
  }
  const output = await runAdb([...prefix, 'content', 'call', '--uri', 'content://top.kyarurat.signallab.control',
    '--method', 'admin', '--arg', body.toString('base64url')]);
  const encoded = output.match(/Bundle\[\{data=([A-Za-z0-9_-]+)\}\]/)?.[1];
  if (!encoded) throw new PanelError(502, '无法连接信号台，请确认手机已安装并打开模块。');
  let result;
  try {
    result = JSON.parse(utf8.decode(Buffer.from(encoded, 'base64url')));
    if (!result || typeof result !== 'object') throw new Error();
  } catch {
    throw new PanelError(502, '手机返回的数据格式无效，请检查模块版本。');
  }
  if (request.op === 'capture' && !result.error) {
    // A capture that first has to pause location simulation returns a progress
    // object without a ticket. Only claim/start once the phone has issued one.
    if (result.ticket !== undefined) {
      const { ticket, pkg, revision } = result;
      delete result.ticket;
      if (typeof ticket !== 'string' || !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(ticket)) {
        throw new PanelError(409, '请先升级手机端信号台。');
      }
      try {
        const started = await runAdb([...prefix, 'am', 'start', '-n',
          'top.kyarurat.signallab/.CaptureActivity', '--es', 'ticket', ticket], true);
        if (/^\s*(Error\b|Failure\b|Warning: Activity not started)|Exception occurred|SecurityException|Permission Denial/im.test(started)) {
          throw new PanelError(502, '无法打开采集页面，请检查手机。');
        }
      } catch (err) {
        // Only the issuing request holds this launch ticket. If the Activity
        // already started, the phone rejects the abort. A lost USB link is
        // covered by the phone's independent launch timeout.
        const guard = request.probeOnly === true ? {probeOnly:true} : {};
        if (typeof request.editPkg === 'string') guard.editPkg = request.editPkg;
        await dispatch({ op: 'captureAbort', pkg, revision, ticket, ...guard }, serial, runAdb).catch(() => {});
        throw err;
      }
    } else if (!result.capturePause?.active) {
      throw new PanelError(409, '请先升级手机端信号台。');
    }
  }
  if (request.op === 'launch' && !result.error) {
    const pkg = result.pkg;
    if (result.ok !== true || typeof pkg !== 'string' || pkg.length > 255 || !PACKAGE.test(pkg) ||
        (Object.hasOwn(request, 'pkg') && pkg !== request.pkg)) {
      throw new PanelError(409, '目标应用未通过验证，请重新选择。');
    }
    const started = await runAdb([...prefix, 'am', 'start', '-a', 'android.intent.action.MAIN',
      '-c', 'android.intent.category.LAUNCHER', '-p', pkg]);
    if (/^Error\b|Exception occurred/im.test(started)) throw new PanelError(502, '无法打开目标应用，请确认它有可用的启动入口。');
  }
  return result;
}

export async function readRequest(req) {
  const h = req.headers;
  if (h.origin !== ORIGIN || h['x-signal-lab'] !== '1' ||
      (h['sec-fetch-site'] && h['sec-fetch-site'] !== 'same-origin')) {
    throw new PanelError(403, '请从本机信号台页面操作。');
  }
  if (req.headersDistinct['content-type']?.length !== 1 ||
      !/^application\/json(?:\s*;\s*charset=utf-8)?$/i.test(h['content-type']) || h['content-encoding']) {
    throw new PanelError(415, '仅接受 UTF-8 JSON 请求。');
  }
  checkRequestSize(Number(h['content-length']));
  const chunks = [];
  let length = 0;
  for await (const chunk of req) {
    length += chunk.length;
    checkRequestSize(length);
    chunks.push(chunk);
  }
  let request;
  try {
    request = JSON.parse(utf8.decode(Buffer.concat(chunks)));
  } catch {
    throw new PanelError(400, 'JSON 请求格式不正确。');
  }
  if (!OPS.has(request?.op)) throw new PanelError(400, '不支持此操作。');
  return request;
}

function json(res, status, value) {
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(JSON.stringify(value));
}

const server = createServer({ maxHeaderSize: 8192, headersTimeout: 5000, requestTimeout: 10000 }, async (req, res) => {
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('Cross-Origin-Resource-Policy', 'same-origin');
  res.setHeader('Content-Security-Policy', "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
  try {
    if (req.headersDistinct.host?.length !== 1 || req.headers.host !== HOST) throw new PanelError(403, '主机地址无效。');
    if (req.url === '/api' || req.url === '/api/test') {
      if (req.method !== 'POST') throw new PanelError(405, '接口只接受 POST 请求。');
      const request = await readRequest(req);
      const expected = req.headers['x-signal-device'];
      // A distinct route prevents older servers from accepting unguarded
      // test writes. The regular panel does not send this header.
      if (req.url === '/api/test' && !expected) throw new PanelError(403, '缺少测试设备标识。');
      const device = selectDevice(await adb(['devices', '-l']), expected);
      if (expected) {
        res.setHeader('X-Signal-Device', device.proof);
        res.setHeader('X-Signal-Capture', '2');
      }
      return json(res, 200, await dispatch(request, device.serial));
    }
    const file = FILES.get(req.url);
    if (!file) throw new PanelError(404, '找不到此页面。');
    if (!['GET', 'HEAD'].includes(req.method) || req.headers['transfer-encoding'] || Number(req.headers['content-length']) > 0) {
      throw new PanelError(405, '只允许读取页面资源。');
    }
    const data = await readFile(new URL(`./module/assets/panel/${file[0]}`, import.meta.url));
    res.writeHead(200, { 'Content-Type': `${file[1]}; charset=utf-8`, 'Content-Length': data.length });
    res.end(req.method === 'HEAD' ? undefined : data);
  } catch (e) {
    if (res.destroyed || res.headersSent) return;
    if (!req.complete) res.setHeader('Connection', 'close');
    const err = e instanceof PanelError ? e : new PanelError(500, '本机信号台暂时无法处理此请求。');
    json(res, err.status, { error: err.message });
  }
});
server.on('error', e => {
  console.error(e.code === 'EADDRINUSE' ? '本机 8765 端口已被占用。' : '无法启动本机信号台。');
  process.exitCode = 1;
});
if (import.meta.main ?? (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url)) {
  server.listen(PORT, ADDRESS, () => console.log(`信号台已启动  ${ORIGIN}/  ·  按 Ctrl+C 停止`));
}
