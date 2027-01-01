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
uid = re.findall(r'uid:(\d+)', adb('shell', 'cmd', 'package', 'list', 'packages', '-U', PKG))[0]


def state(label):
    players = [l.strip() for l in adb('shell', 'dumpsys', 'audio').split('\n') if 'AudioPlaybackConfiguration' in l and f'u/pid:{uid}/' in l]
    playing = sum('state:started' in l for l in players)
    dump = adb('shell', 'dumpsys', 'notification', '--noredact')
    notes = len([l for l in dump.split('\n') if l.strip().startswith('NotificationRecord') and PKG in l])
    say(f'{label}: sounds playing={playing} notifications={notes} process={bool(adb("shell", "pidof", PKG).strip())}')


say('update info readable by the page:', js("fetch('https://amrkhalednaser.github.io/tasweef-android/version.json?t=1',{cache:'no-store'}).then(r=>r.json()).then(j=>j.code).catch(e=>String(e))"))
state('playing in the app')
adb('shell', 'input', 'keyevent', 'HOME')
time.sleep(5)
state('after Home')
adb('shell', 'input', 'keyevent', 'KEYCODE_APP_SWITCH')
time.sleep(4)
shot('2-recents')
for attempt in range(3):  # (the first swipe can be taken by the emulator's tip)
    adb('shell', 'input', 'swipe', '540', '1300', '540', '60', '150')
    time.sleep(5)
    still = any(PKG in l and 'Recent #' in l for l in adb('shell', 'dumpsys', 'activity', 'recents').split('\n'))
    say('swipe', attempt + 1, 'still among the recent apps:', still)
    if not still:
        break
time.sleep(3)
shot('3-swiped')
state('after swiping the app away')
time.sleep(20)
state('20 seconds later')
say(adb('shell', 'am', 'start', '-W', '-n', f'{PKG}/.MainActivity').strip().split('\n')[1])
time.sleep(20)
state('opened again')
shot('4-reopened')
say('crashes:', [l for l in adb('logcat', '-d', '-b', 'crash').split('\n') if PKG in l or 'FATAL' in l][:10])
