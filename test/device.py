#!/usr/bin/env python3
"""Drives the real app on a connected phone or emulator and checks the videos it makes.
Needs adb and ffmpeg. Usage: test/device.py ScreenRecorder.apk Tone.apk"""
import json, os, re, subprocess, sys, time
import xml.etree.ElementTree as ET

PKG = 'io.github.chestnumber2lab.screenrecorder'
TILE = f'{PKG}/.RecorderTile'
DIR = '/sdcard/Movies/Screen Recorder'
OUT = 'test/out'
os.makedirs(OUT, exist_ok=True)


def adb(*a, binary=False):
    r = subprocess.run(['adb', *a], capture_output=True, timeout=90)
    return r.stdout if binary else (r.stdout + r.stderr).decode(errors='replace')


def sh(cmd): return adb('shell', cmd)


def shot(name):
    with open(f'{OUT}/{name}.png', 'wb') as f: f.write(adb('exec-out', 'screencap', '-p', binary=True))


def nodes():
    # The counter in the test app never idles, so uiautomator can need several tries.
    for _ in range(6):
        sh('rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml')
        x = sh('cat /sdcard/ui.xml')
        if '<hierarchy' in x: return list(ET.fromstring(x[x.index('<?xml'):]).iter('node'))
        time.sleep(0.5)
    return []


def tap(pattern, wait=15):
    end = time.time() + wait
    seen = []
    while time.time() < end:
        screen = nodes()
        if any("isn't responding" in n.get('text', '') for n in screen): pattern_now = 'wait'  # emulator hiccup
        else: pattern_now = pattern
        for n in screen:
            for s in (n.get('text'), n.get('content-desc')):
                if s: seen.append(s)
                if s and re.fullmatch(pattern_now, s, re.I):
                    x1, y1, x2, y2 = map(int, re.findall(r'\d+', n.get('bounds')))
                    sh(f'input tap {(x1 + x2) // 2} {(y1 + y2) // 2}')
                    if pattern_now == pattern: return
                    end = time.time() + wait
        time.sleep(0.3)
    shot('missing')
    raise SystemExit(f'FAIL: no "{pattern}" on screen. Saw: {sorted(set(seen))}')


def app():
    sh(f'am start -W -n {PKG}/.MainActivity')
    time.sleep(0.8)


def consent(): return tap(r'start now|start|share screen')


def tone():
    sh('am start -n test.tone/.ToneActivity')


def files(): return set(l for l in sh(f'ls "{DIR}"').splitlines() if l.endswith('.mp4') and not l.startswith('.'))


def new_file(before, name):
    for _ in range(60):
        # Android 10 lists the file while it is still being written, so wait for the recorder to finish.
        if 'RecorderService' in sh(f'dumpsys activity services {PKG}'):
            time.sleep(0.5)
            continue
        f = files() - before
        if f: break
        time.sleep(0.5)
    else: raise SystemExit(f'FAIL {name}: no video saved')
    adb('pull', f'{DIR}/{f.pop()}', f'{OUT}/{name}.mp4')
    return f'{OUT}/{name}.mp4'


def recorded_length():
    """Length of the latest recording without its pauses, from the app's log."""
    ev = re.findall(r'^\s*([\d.]+) .*ScreenRecorder: clock (\w+)', adb('logcat', '-d', '-v', 'epoch'), re.M)
    total = since = 0
    print('  clock', [(w, round(float(t) - float(ev[-1][0]), 1)) for t, w in ev[-4:]])
    for t, what in ev:
        t = float(t)
        if what == 'start': total, since = 0, t
        elif what == 'go': since = t
        elif since: total, since = total + t - since, 0
    return total


def check(path, name, sound):
    want = recorded_length()
    p = json.loads(subprocess.check_output(
        ['ffprobe', '-v', 'error', '-count_frames', '-show_streams', '-show_format', '-of', 'json', path]))
    st = {s['codec_type']: s for s in p['streams']}
    v = st['video']; dur = float(v['start_time']) + float(v['duration'])
    err = subprocess.run(['ffmpeg', '-v', 'error', '-i', path, '-f', 'null', '-'], capture_output=True).stderr.decode()
    # ffmpeg's null output complains when frames are closer than its own clock step; that is not a file error
    err = '\n'.join(l for l in err.splitlines() if 'monotonically' not in l and 'Last message repeated' not in l)
    times = [float(x) for x in subprocess.check_output(
        ['ffprobe', '-v', 'error', '-select_streams', 'v', '-show_entries', 'packet=pts_time', '-of', 'csv=p=0', path]
    ).decode().replace(',', '').split()]
    gap, at = max([(b - a, a) for a, b in zip(times, times[1:])] or [(0, 0)])
    print(f"{name}: {v['width']}x{v['height']} {dur:.1f}s frames={v['nb_read_frames']} longest gap {gap:.2f}s at {at:.1f}s "
          f"streams={sorted(st)} audio={st.get('audio', {}).get('duration')}")
    bad = []
    if err: bad.append('decode errors: ' + err[:300])
    if abs(dur - want) > 0.4: bad.append(f'length {dur:.1f}s, expected {want:.1f}')
    if name == 'tile':  # the counter runs throughout, so the picture must keep moving
        log = adb('logcat', '-d')
        stalls = [int(x) / 1000 for x in re.findall(r'Tone\s*: stall (\d+)', log[log.rfind('clock start'):])]
        print('  emulator stalls', stalls, 'frames per second',
              [sum(i <= t < i + 1 for t in times) for i in range(int(dur))])
        if gap > max(stalls + [0]) + 1.5: bad.append(f'picture froze for {gap:.1f}s')
    if at == 0 and gap > 1.8: bad.append(f'no picture for the first {gap:.1f}s')
    if bool(sound) != ('audio' in st): bad.append('wrong tracks')
    if 'audio' in st:
        if abs(float(st['audio']['duration']) - dur) > 0.4: bad.append('sound and picture differ in length')
        if sound == 'tone':
            vol = {}
            for label, f in (('all', 'anull'), ('1kHz', 'bandpass=f=1000:width_type=h:w=60')):
                e = subprocess.run(['ffmpeg', '-i', path, '-af', f + ',volumedetect', '-vn', '-f', 'null', '-'],
                                   capture_output=True).stderr.decode()
                vol[label] = float(re.search(r'mean_volume: ([-\d.]+)', e)[1])
            print('  volume', vol)
            if vol['1kHz'] < -40 or vol['all'] - vol['1kHz'] > 6: bad.append('phone sound missing')
    if bad: raise SystemExit(f'FAIL {name}: ' + '; '.join(bad))


def record_from_app(sound, name, pause):
    before = files()
    app(); tap(sound); time.sleep(0.4)
    if pause: shot('1-idle')
    tap('start recording')
    if pause: film = subprocess.Popen(['adb', 'shell', 'screenrecord --size 360x780 --time-limit 12 /sdcard/film.mp4'])
    consent()
    if pause:
        film.wait()
        adb('pull', '/sdcard/film.mp4', f'{OUT}/film.mp4')
        subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', f'{OUT}/film.mp4', '-vf',
                        'fps=2,scale=120:-1,tile=8x2', '-frames:v', '1', f'{OUT}/film.png'])
    else: time.sleep(1.6)
    tone()
    time.sleep(6)
    if pause:
        app(); shot('3-recording')
        tap('pause'); time.sleep(6); shot('4-paused'); tap('resume')
        tone(); time.sleep(3)
        sh('cmd statusbar expand-notifications'); time.sleep(1.5); shot('5-notification')
        sh('cmd statusbar collapse')
    app()
    tap('stop recording')
    path = new_file(before, name)
    check(path, name, None if sound == 'None' else 'any' if sound == 'Mic' else 'tone')


print('Android', sh('getprop ro.build.version.release').strip())
for apk in sys.argv[1:]:
    r = adb('install', '-r', '-g', apk)
    if 'Success' not in r: raise SystemExit('FAIL install: ' + r)
time.sleep(20)  # a freshly booted emulator is still busy
sh('settings put global hide_error_dialogs 1')
sh('settings put system screen_off_timeout 1800000; input keyevent 82; media volume --stream 3 --set 10')
adb('logcat', '-c')
try:
    record_from_app('Phone', 'phone', True)
    record_from_app('Both', 'both', False)
    record_from_app('Mic', 'mic', False)
    record_from_app('None', 'silent', False)

    for i in range(6): record_from_app('None', f'start{i}', False)

    before = files()
    sh(f'cmd statusbar add-tile {TILE}'); time.sleep(2)
    tone(); time.sleep(1)
    sh(f'cmd statusbar click-tile {TILE}')
    consent()
    time.sleep(14)
    sh('cmd statusbar expand-settings'); time.sleep(2); shot('6-tile'); sh('cmd statusbar collapse'); time.sleep(1)
    sh(f'cmd statusbar click-tile {TILE}')
    check(new_file(before, 'tile'), 'tile', None)
    log = adb('logcat', '-d')
    if re.search(r'FATAL EXCEPTION[\s\S]{0,300}' + re.escape(PKG), log): raise SystemExit('FAIL: the app crashed')
    print('ALL PASSED')
finally:
    log = adb('logcat', '-d')
    with open(f'{OUT}/logcat.txt', 'w') as f: f.write(log)
    print('\n'.join('APPLOG ' + l[:240] for l in log.splitlines()
                    if re.search(r'ScreenRecorder: |Tone +: stall|FATAL|ANR in', l)))
