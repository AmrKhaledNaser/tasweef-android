"""Installs the app on the running emulator, plays a sound through its bridge the way the page's player does, and
records what the phone shows. No account is used: the bridge answers on the sign-in page too."""
import json, os, re, subprocess, sys, time, urllib.request
import websocket

apk, out, variant = sys.argv[1], sys.argv[2], sys.argv[3]
PKG = 'app.web.tasweef.twa'
os.makedirs(out, exist_ok=True)
log = open(f'{out}/report.txt', 'w')


def say(*a):
    print(*a, flush=True)
    print(*a, file=log, flush=True)


def adb(*a, binary=False):
    r = subprocess.run(['adb', *a], capture_output=True, timeout=180)
    return r.stdout if binary else r.stdout.decode(errors='replace') + r.stderr.decode(errors='replace')


def shot(name):
    open(f'{out}/{name}.png', 'wb').write(adb('exec-out', 'screencap', '-p', binary=True))


def nodes():
    adb('shell', 'uiautomator', 'dump', '/sdcard/ui.xml')
    return re.findall(r'<node [^>]*?text="([^"]*)"[^>]*?content-desc="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', adb('shell', 'cat', '/sdcard/ui.xml'))


def tap(*words):
    for text, desc, a, b, c, d in nodes():
        if text in words or desc in words:
            adb('shell', 'input', 'tap', str((int(a) + int(c)) // 2), str((int(b) + int(d)) // 2))
            return True
    return False


say('variant', variant)
say(adb('install', '-r', apk).strip())
if variant == 'before':
    adb('shell', 'pm', 'grant', PKG, 'android.permission.POST_NOTIFICATIONS')
say(adb('shell', 'am', 'start', '-W', '-n', f'{PKG}/.MainActivity').strip())
time.sleep(45)
tap('Wait')  # a slow emulator may say the system is not responding
sock = re.findall(r'webview_devtools_remote_\d+', adb('shell', 'cat', '/proc/net/unix'))
say('debug socket', sock[:1])
adb('forward', 'tcp:9222', f'localabstract:{sock[0]}')
page = [p for p in json.load(urllib.request.urlopen('http://localhost:9222/json')) if p.get('type') == 'page'][0]
ws = websocket.create_connection(page['webSocketDebuggerUrl'], suppress_origin=True, timeout=120)
n = 0


def js(code):
    global n
    n += 1
    ws.send(json.dumps({'id': n, 'method': 'Runtime.evaluate', 'params': {'expression': code, 'awaitPromise': True, 'returnByValue': True}}))
    while True:
        m = json.loads(ws.recv())
        if m.get('id') == n:
            r = m['result']
            return r['result'].get('value') if 'exceptionDetails' not in r else 'ERROR ' + json.dumps(r['exceptionDetails'])[:400]


say('page', js('location.href'), '| bridge', js('typeof window.TasweefApp?.audioState'))
shot('1-open')
say('saved', js('''(() => {
  const rate = 8000, secs = 180, n = rate * secs, b = new Uint8Array(44 + n), v = new DataView(b.buffer);
  const w = (o, s) => [...s].forEach((c, i) => b[o + i] = c.charCodeAt(0));
  w(0, 'RIFF'); v.setUint32(4, 36 + n, true); w(8, 'WAVEfmt '); v.setUint32(16, 16, true); v.setUint16(20, 1, true); v.setUint16(22, 1, true);
  v.setUint32(24, rate, true); v.setUint32(28, rate, true); v.setUint16(32, 1, true); v.setUint16(34, 8, true); w(36, 'data'); v.setUint32(40, n, true);
  for (let i = 0; i < n; i++) b[44 + i] = 128 + 20 * Math.sin(i / 3);
  let s = ''; for (let i = 0; i < b.length; i += 32768) s += String.fromCharCode(...b.subarray(i, i + 32768));
  return TasweefApp.saveFile('tw-test.wav', 'audio/wav', btoa(s));
})()'''))
time.sleep(3)
say('play', js('''(async () => {
  const d = JSON.parse(TasweefApp.downloads()).find(x => x.name.startsWith('tw-test'));
  if (!d) return 'file not listed';
  const a = window.a = new Audio('/__/twdl/' + d.id);
  const tell = () => TasweefApp.audioState(JSON.stringify({ title: 'Test sound', artist: 'Tasweef', art: '', playing: !a.paused,
    pos: Math.round(a.currentTime * 1000), dur: Math.round((a.duration || 0) * 1000), rate: 1 }));
  for (const e of ['play', 'pause', 'playing', 'seeked', 'loadedmetadata']) a.addEventListener(e, tell);
  window.__twMedia = c => { if (c === 'pause') a.pause(); if (c === 'play') a.play(); };
  await a.play();
  return 'playing ' + !a.paused;
})()'''))
time.sleep(6)
shot('2-after-play')
if variant == 'after':
    say('asked for permission and allowed:', tap('Allow'))
    time.sleep(4)

dump = adb('shell', 'dumpsys', 'notification', '--noredact')
mine = [block for block in re.split(r'\n(?= *NotificationRecord)', dump) if block.lstrip().startswith('NotificationRecord') and PKG in block.split('\n')[0]]
say('notifications of the app:', len(mine))
for block in mine:
    say(block.split('\n')[0].strip())
    for line in block.split('\n'):
        if re.search(r'android\.(title|template|mediaSession)=|mImportance=|actions=|\[\d\] "', line):
            say('   ', line.strip()[:160])
say('service:', 'PlaybackService' in adb('shell', 'dumpsys', 'activity', 'services', PKG))

def count(where):
    d = adb('shell', 'dumpsys', 'notification', '--noredact')
    say(where, '| notifications of the app:', len([b for b in re.split(r'\n(?= *NotificationRecord)', d) if b.lstrip().startswith('NotificationRecord') and PKG in b.split('\n')[0]]), '| paused:', js('a.paused'))


adb('shell', 'input', 'keyevent', 'HOME')
time.sleep(3)
adb('shell', 'cmd', 'statusbar', 'expand-notifications')
time.sleep(4)
shot('3-shade')
count('after home')
say('shade texts:', [t or d for t, d, *_ in nodes() if t or d])
say('before pressing pause, paused =', js('a.paused'))
say('pause button found:', tap('إيقاف مؤقت'))
time.sleep(3)
say('after pressing pause, paused =', js('a.paused'))
shot('4-paused')
say('play button found:', tap('تشغيل'))
time.sleep(3)
say('after pressing play, paused =', js('a.paused'))

adb('shell', 'cmd', 'statusbar', 'collapse')
say(adb('shell', 'locksettings', 'set-disabled', 'false').strip())  # the emulator comes with no lock screen
adb('shell', 'input', 'keyevent', 'SLEEP')
time.sleep(3)
adb('shell', 'input', 'keyevent', 'WAKEUP')
time.sleep(4)
shot('5-lock')
count('locked')
time.sleep(90)
count('locked, 90 seconds later')
say('lock screen texts:', [t or d for t, d, *_ in nodes() if t or d])
say('crashes:', [l for l in adb('logcat', '-d', '-b', 'crash').split('\n') if PKG in l or 'FATAL' in l][:10])
open(f'{out}/logcat.txt', 'w').write('\n'.join(l for l in adb('logcat', '-d').split('\n') if re.search('tasweef|PlaybackService|ForegroundService|Notification', l, re.I))[-60000:])
