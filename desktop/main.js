const { app, BrowserWindow, ipcMain, shell, safeStorage } = require('electron');
const path = require('path');
const fs = require('fs');
const { Readable } = require('stream');
const { execFile } = require('child_process');
const ftp = require('basic-ftp');

if (!app.requestSingleInstanceLock()) app.quit();
let win;

function createWindow() {
  win = new BrowserWindow({
    width: 1280, height: 900, minWidth: 380, autoHideMenuBar: true, backgroundColor: '#1240e0',
    icon: path.join(__dirname, 'app', 'icon.png'),
    webPreferences: { preload: path.join(__dirname, 'preload.js'), contextIsolation: true, nodeIntegration: false, sandbox: true }
  });
  win.loadFile(path.join(__dirname, 'app', 'index.html'));
  win.webContents.setWindowOpenHandler(({ url }) => { if (/^(https?|mailto|tel):/i.test(url)) shell.openExternal(url); return { action: 'deny' }; });
  win.webContents.on('will-navigate', (e, url) => { if (!url.startsWith('file:')) { e.preventDefault(); if (/^(https?|mailto|tel):/i.test(url)) shell.openExternal(url); } });
}
app.on('second-instance', () => { if (win) { if (win.isMinimized()) win.restore(); win.focus(); } });
app.whenReady().then(createWindow);
app.on('window-all-closed', () => app.quit());

/* ---- Einstellungen (Passwort verschlüsselt) ---- */
const cfgFile = () => path.join(app.getPath('userData'), 'nas.json');
function readCfg() {
  try {
    const c = JSON.parse(fs.readFileSync(cfgFile(), 'utf8'));
    if (c.passEnc && safeStorage.isEncryptionAvailable()) c.pass = safeStorage.decryptString(Buffer.from(c.passEnc, 'base64'));
    delete c.passEnc;
    return c;
  } catch { return {}; }
}
function writeCfg(c) {
  const o = { ...c };
  if (o.pass && safeStorage.isEncryptionAvailable()) { o.passEnc = safeStorage.encryptString(o.pass).toString('base64'); delete o.pass; }
  fs.mkdirSync(path.dirname(cfgFile()), { recursive: true });
  fs.writeFileSync(cfgFile(), JSON.stringify(o));
}
const clean = s => String(s || '').replace(/\\/g, '/').replace(/^\/+|\/+$/g, '');
const errText = e => { const m = (e && (e.message || e.code)) ? String(e.message || e.code) : String(e); return /certificate|self.signed|CERT_/i.test(m) ? m + ' – in den Einstellungen „Zertifikat der FritzBox nicht prüfen“ einschalten' : /ENOTFOUND|EAI_AGAIN/.test(m) ? 'Adresse nicht gefunden (' + m + ')' : /ETIMEDOUT|ECONNREFUSED|EHOSTUNREACH/.test(m) ? 'Keine Verbindung (' + m + ') – FTP-Zugriff in der FritzBox an? Bei Netzwerkordner: VPN an?' : m; };

ipcMain.handle('nas:get', () => { const c = readCfg(); const o = { ...c, hasPass: !!c.pass }; delete o.pass; return o; });
ipcMain.handle('nas:set', (e, o) => { const c = readCfg(); const n = { mode: o.mode || 'ftps', host: String(o.host || '').trim(), port: String(o.port || '').trim(), share: String(o.share || '').trim(), dir: clean(o.dir), user: String(o.user || '').trim(), insecure: !!o.insecure, pass: o.pass ? String(o.pass) : c.pass || '' }; writeCfg(n); netUsed = false; return true; });

/* ---- FTPS (FritzBox über Internet) ---- */
async function withFtp(c, fn) {
  const client = new ftp.Client(30000);
  try {
    await client.access({ host: c.host, port: parseInt(c.port, 10) || 21, user: c.user, password: c.pass, secure: true, secureOptions: { rejectUnauthorized: !c.insecure, servername: c.host } });
    return await fn(client);
  } finally { client.close(); }
}
/* ---- Netzwerkordner (SMB, zu Hause oder mit VPN) ---- */
let netUsed = false;
function netUse(c) {
  return new Promise(res => {
    if (netUsed || !c.user) return res();
    execFile('net', ['use', `\\\\${c.host}\\${c.share}`, c.pass || '', `/user:${c.user}`, '/persistent:no'], { windowsHide: true }, () => { netUsed = true; res(); });
  });
}
const uncBase = c => path.join(`\\\\${c.host}\\${c.share}`, ...clean(c.dir).split('/').filter(Boolean));

ipcMain.handle('nas:test', async () => {
  const c = readCfg();
  try {
    if (c.mode === 'smb') { await netUse(c); await fs.promises.mkdir(uncBase(c), { recursive: true }); await fs.promises.readdir(uncBase(c)); }
    else await withFtp(c, async cl => { const d = clean(c.dir); if (d) await cl.ensureDir('/' + d); else await cl.pwd(); });
    return { ok: true, msg: '' };
  } catch (e) { return { ok: false, msg: errText(e) }; }
});
ipcMain.handle('nas:put', async (e, rel, b64) => {
  const c = readCfg();
  const buf = Buffer.from(b64, 'base64');
  const r = clean(rel);
  try {
    if (c.mode === 'smb') {
      await netUse(c);
      const full = path.join(uncBase(c), ...r.split('/'));
      await fs.promises.mkdir(path.dirname(full), { recursive: true });
      await fs.promises.writeFile(full, buf);
    } else {
      await withFtp(c, async cl => {
        const parts = r.split('/'); const name = parts.pop();
        const dir = [clean(c.dir), ...parts].filter(Boolean).join('/');
        if (dir) await cl.ensureDir('/' + dir); else await cl.cd('/');
        await cl.uploadFrom(Readable.from(buf), name);
      });
    }
    return { ok: true, msg: '' };
  } catch (err) { return { ok: false, msg: errText(err) }; }
});

/* ---- Dateien speichern (Downloads\Rechnung-PDF) ---- */
ipcMain.handle('file:save', async (e, name, b64) => {
  try {
    const dir = path.join(app.getPath('downloads'), 'Rechnung-PDF');
    await fs.promises.mkdir(dir, { recursive: true });
    const safe = String(name).replace(/[\\/:*?"<>|]/g, '-');
    let full = path.join(dir, safe), n = 2;
    const ext = path.extname(safe), stem = safe.slice(0, safe.length - ext.length);
    while (fs.existsSync(full) && !/^Sicherung/.test(safe)) full = path.join(dir, `${stem} (${n++})${ext}`);
    await fs.promises.writeFile(full, Buffer.from(b64, 'base64'));
    shell.showItemInFolder(full);
    return { ok: true, msg: full };
  } catch (err) { return { ok: false, msg: errText(err) }; }
});
