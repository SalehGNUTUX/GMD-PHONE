# تهيئةُ التطبيقِ من داخلِه (run-as): لغتُه وسمتُه وسجلُّه، بعناوينِ ملفّاتٍ موجودةٍ فعلاً
import base64, json, re, time
from ui import sh
PKG = 'com.gnutux.gmd.debug'
def put(path, text):
    b = base64.b64encode(text.encode()).decode()
    sh(f"echo {b} | base64 -d | run-as {PKG} sh -c 'mkdir -p files shared_prefs; cat > {path}'")
def stop(): sh(f'am force-stop {PKG}')
def start(): sh(f'am start -W -n {PKG}/com.gnutux.gmd.MainActivity')
def prefs(lang, theme): put('shared_prefs/gmd-locale.xml', f'<?xml version="1.0" encoding="utf-8"?><map><string name="ui_language">{lang}</string><string name="ui_theme">{theme}</string></map>')
def media(kind):
    rows = {}
    for m in re.finditer(r'_id=(\d+), _display_name=(.*?), _size=(\d+), duration=(\d+)', sh(f'content query --uri content://media/external/{kind}/media --projection _id:_display_name:_size:duration')):
        rows[m[2].strip()] = (f'content://media/external/{kind}/media/{m[1]}', int(m[3]), int(m[4]))
    return rows
def entry(n, title, outcome='SUCCESS', audio=False, file=None, **more):
    now = int(time.time() * 1000) - n * 1000 * 60 * 47
    e = dict(id=now, url=f'https://example.org/watch/{n}', title=title, isAudio=audio, choice='MP3' if audio else 'P1080', container='MP4', outcome=outcome, timestamp=now)
    if file:
        name, (uri, size, dur) = file
        e |= dict(savedUri=uri, savedName=name, savedPath='Music/GMD/' if audio else 'Movies/GMD/', savedBytes=size, duration='%d:%02d' % (dur // 60000, dur // 1000 % 60))
    return e | more
def history(list_): put('files/history.json', json.dumps(list_, ensure_ascii=False))
