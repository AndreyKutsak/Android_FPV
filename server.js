const http  = require('http');
const https = require('https');
const dgram = require('dgram');
const fs    = require('fs');
const os    = require('os');
const path  = require('path');
const { X509Certificate } = require('crypto');
const WebSocket  = require('ws');
const selfsigned = require('selfsigned');
const crsf = require('./lib/crsf');
const { Boxer, toChannels } = require('./lib/boxer');
const { RadioLog } = require('./lib/radio-log');
const { PhoneLink } = require('./lib/phone-link');
const { LatencyMeter, MicrosClock } = require('./lib/latency');

const HTTP_PORT  = 3000; // PC page
const WS_PORT    = 3001; // PC page WebSocket
const HTTPS_PORT = 3443; // phone: app or page over HTTPS + WebSocket; the same UDP port for finding this PC

const CERT_DIR = path.join(__dirname, 'certs');
const APK = path.join(__dirname, 'android', 'app', 'build', 'outputs', 'apk', 'release', 'app-release.apk');
const LOG_DIR = path.join(__dirname, 'logs');
const COMMAND_MIN_GAP_MS = 6;
const STATE_MS = 40;

// ─── Pages ────────────────────────────────────────────────────────────────────
function servePage(file) {
  return (req, res) => {
    fs.readFile(path.join(__dirname, 'public', file), (err, data) => {
      if (err) { res.writeHead(404); res.end('Not found'); return; }
      res.writeHead(200, {
        'Content-Type': 'text/html; charset=utf-8',
        'Cache-Control': 'no-store',
      });
      res.end(data);
    });
  };
}

// The phone downloads the app from here
function serveApp(res) {
  fs.stat(APK, (err, file) => {
    if (err) { res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' }); res.end('Додаток ще не зібрано'); return; }
    res.writeHead(200, {
      'Content-Type': 'application/vnd.android.package-archive',
      'Content-Disposition': 'attachment; filename="boxer-fpv.apk"',
      'Content-Length': file.size,
    });
    fs.createReadStream(APK).pipe(res);
  });
}

// Self-signed and kept on disk, so the phone has to accept it only once.
async function loadCertificate() {
  const keyFile  = path.join(CERT_DIR, 'key.pem');
  const certFile = path.join(CERT_DIR, 'cert.pem');
  try {
    const key  = fs.readFileSync(keyFile, 'utf8');
    const cert = fs.readFileSync(certFile, 'utf8');
    if (new Date(new X509Certificate(cert).validTo) > new Date()) return { key, cert };
  } catch { /* no usable certificate yet */ }

  const notAfterDate = new Date();
  notAfterDate.setFullYear(notAfterDate.getFullYear() + 2);
  const pems = await selfsigned.generate([{ name: 'commonName', value: 'boxer-fpv' }], {
    algorithm: 'sha256',
    notAfterDate,
    extensions: [
      { name: 'basicConstraints', cA: false },
      { name: 'subjectAltName', altNames: [{ type: 2, value: 'localhost' }] },
    ],
  });
  fs.mkdirSync(CERT_DIR, { recursive: true });
  fs.writeFileSync(keyFile, pems.private);
  fs.writeFileSync(certFile, pems.cert);
  return { key: pems.private, cert: pems.cert };
}

function phoneUrls() {
  const urls = [];
  for (const [name, addresses] of Object.entries(os.networkInterfaces())) {
    for (const a of addresses) {
      if (a.family === 'IPv4' && !a.internal && !a.address.startsWith('169.254.')) {
        urls.push({ name, url: `https://${a.address}:${HTTPS_PORT}`, app: `http://${a.address}:${HTTP_PORT}/app.apk` });
      }
    }
  }
  return urls;
}

// ─── Commands: Boxer → phone → ESP32 → flight controller ─────────────────────
// Whenever something is wrong we send nothing. The flight controller then sees
// a lost receiver and runs its own failsafe.
let viewer = null; // WebSocket of the PC page
let phone  = null; // WebSocket of the phone page
let lastPhonePage = null; // tells a reloaded page from one that only reconnected

const boxer = new Boxer();
const link  = new PhoneLink((data) => send(phone, { type: 'signal', link: 'control', ...data }));
const control = { enabled: false, sentAt: -Infinity };

boxer.on('input', (input) => {
  const now = performance.now();
  if (!control.enabled || !link.alive || now - control.sentAt < COMMAND_MIN_GAP_MS) return;
  if (link.send(crsf.encodeChannels(toChannels(input)))) control.sentAt = now;
});

// After the handler above, so that a command leaves before its row is written
new RadioLog(boxer, LOG_DIR);

// While no commands are flowing, bare stamps keep measuring the delay
setInterval(() => { if (link.alive && ago(control.sentAt) > 100) link.send(); }, 50);

// ─── Telemetry: phone sensors, ESP32 and flight controller → PC ──────────────
// Intervals use performance.now(): the system clock may jump when Windows syncs it.
// "Never" is -Infinity, which reaches the page as null.
const ago = (time) => performance.now() - time;

let report = null, reportAt = -Infinity;           // from the phone itself
const bridge = { at: -Infinity, commandRate: 0, badFrames: 0, previous: null };
const fc = { at: -Infinity, battery: null, batteryAt: -Infinity, mode: null };

link.on('report', (r) => { report = r; reportAt = performance.now(); });

// PC ↔ ESP32: the whole way a command travels. PC ↔ phone is measured by the link itself.
const droneLatency = new LatencyMeter();
let droneClock = new MicrosClock();

function onStampReply({ number, micros }, now) {
  const sent = link.sentAt.get(number);
  if (sent === undefined) return;
  link.sentAt.delete(number);
  const time = droneClock.toMs(micros);
  droneLatency.add(sent, time, time, now);
}

let latency = { phone: null, drone: null }, quality = null;
setInterval(() => {
  const now = performance.now();
  latency = { phone: link.latency.summary(now), drone: droneLatency.summary(now) };
  quality = link.quality.summary(now, (latency.drone ?? latency.phone)?.up.typical);
  link.grade = quality && quality.grade;
}, 500);

const parser = new crsf.Parser((type, payload) => {
  const now = performance.now();
  if (type === crsf.TYPE.STAMP_REPLY) return onStampReply(crsf.decodeStampReply(payload), now);
  if (type === crsf.TYPE.BRIDGE) {
    const status = crsf.decodeBridge(payload);
    const { previous } = bridge;
    // A smaller counter means the ESP32 has restarted
    if (previous && status.commands >= previous.commands && now > bridge.at) {
      bridge.commandRate = Math.round((status.commands - previous.commands) * 1000 / (now - bridge.at));
    } else {
      bridge.commandRate = 0;
    }
    bridge.badFrames = status.badFrames;
    bridge.previous = status;
    bridge.at = now;
    return;
  }
  fc.at = now;
  if (type === crsf.TYPE.BATTERY) { fc.battery = crsf.decodeBattery(payload); fc.batteryAt = now; }
  if (type === crsf.TYPE.FLIGHT_MODE) fc.mode = crsf.decodeFlightMode(payload);
});
link.on('bytes', (bytes) => parser.push(bytes));

function currentState() {
  return {
    type: 'state',
    boxer: { problem: boxer.problem, rate: boxer.rate, ...boxer.input },
    control: { enabled: control.enabled, sending: ago(control.sentAt) < 300 },
    phone: { online: !!phone, page: phone?.page ?? null, urls: phoneUrls() },
    link: { alive: link.alive },
    latency,
    quality,
    report: report && { ...report, age: ago(reportAt) },
    bridge: { age: ago(bridge.at), commandRate: bridge.commandRate, badFrames: bridge.badFrames },
    fc: { age: ago(fc.at), battery: fc.battery, batteryAge: ago(fc.batteryAt), mode: fc.mode },
  };
}
setInterval(() => send(viewer, currentState()), STATE_MS);
setInterval(() => { if (phone) link.keep(); }, 500);

// ─── WebSocket: setup and PC page ─────────────────────────────────────────────
// Video goes phone → PC page directly; here the two only find each other.
const clients = new Set();

function send(ws, message) {
  if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(message));
}

// Watching and flying is allowed from this PC only: the ports are open to the network.
function mayView(req) {
  const ip = req.socket.remoteAddress;
  const local = ip === '127.0.0.1' || ip === '::1' || ip === '::ffff:127.0.0.1';
  return local && [`http://localhost:${HTTP_PORT}`, `http://127.0.0.1:${HTTP_PORT}`].includes(req.headers.origin);
}

function onViewer(ws) {
  if (viewer && viewer !== ws) send(viewer, { type: 'replaced' });
  viewer = ws;
}

function onPhone(ws, { device, page }) {
  // Another phone must not take over from the one that is flying
  if (phone && phone.device !== device) { ws.close(4002, 'busy'); return; }
  const samePage = phone?.page === page || lastPhonePage === page;
  if (phone && phone !== ws) phone.close(4001, 'replaced');
  phone = ws;
  phone.device = device;
  phone.page = page;
  lastPhonePage = page;
  if (!samePage) link.quality.reset();
  console.log('Phone connected');
  // The same page only lost its WebSocket; its direct link may well be alive
  if (!samePage || !link.alive) link.open();
}

function onMessage(ws, req, message) {
  if (message.type === 'hello') {
    if (message.role === 'viewer' && mayView(req)) onViewer(ws);
    if (message.role === 'phone' && message.device && message.page) onPhone(ws, message);
  } else if (message.type === 'signal') {
    if (ws === viewer) send(phone, message);
    else if (ws === phone && message.link === 'control') link.signal(message);
    else if (ws === phone) send(viewer, message);
  } else if (message.type === 'control' && ws === viewer) {
    control.enabled = message.enabled === true;
    console.log(`Control ${control.enabled ? 'ON' : 'OFF'}`);
  }
}

function onConnection(ws, req) {
  clients.add(ws);
  ws.alive = true;
  ws.on('pong', () => { ws.alive = true; });
  ws.on('message', (data) => {
    try { onMessage(ws, req, JSON.parse(data)); }
    catch (e) { console.error('Bad message:', e.message); }
  });
  ws.on('close', () => {
    clients.delete(ws);
    if (ws === viewer) viewer = null;
    if (ws === phone) { phone = null; console.log('Phone disconnected'); }
  });
  ws.on('error', (e) => console.error('WS error:', e.message));
}

// A phone that lost Wi-Fi never closes its socket, so check for silence.
setInterval(() => {
  for (const ws of clients) {
    if (!ws.alive) { ws.terminate(); continue; }
    ws.alive = false;
    ws.ping();
  }
}, 3000);

// ─── Start ────────────────────────────────────────────────────────────────────
async function start() {
  const limits = { maxPayload: 256 * 1024 };
  const page = servePage('index.html');
  http.createServer((req, res) => (req.url === '/app.apk' ? serveApp(res) : page(req, res))).listen(HTTP_PORT);
  new WebSocket.Server({ port: WS_PORT, ...limits }).on('connection', onConnection);

  const httpsServer = https.createServer(await loadCertificate(), servePage('phone.html'));
  new WebSocket.Server({ server: httpsServer, ...limits }).on('connection', onConnection);
  // The app asks the whole network where this PC is
  const finder = dgram.createSocket('udp4');
  finder.on('message', (message, from) => {
    if (message.toString() === 'boxer-fpv?') finder.send('boxer-fpv!', from.port, from.address);
  });
  finder.on('error', (e) => console.error('Discovery:', e.message));
  finder.bind(HTTPS_PORT);

  httpsServer.listen(HTTPS_PORT, () => {
    console.log(`PC     → http://localhost:${HTTP_PORT}`);
    for (const { name, url } of phoneUrls()) console.log(`Phone  → ${url}  (${name})`);
    console.log('\nPhone and PC must be on the same network, or both in Tailscale.\n');
  });
}

start().catch((e) => { console.error(e); process.exit(1); });
