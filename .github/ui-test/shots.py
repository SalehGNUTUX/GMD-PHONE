# لقطاتُ الموقعِ والمقطعِ الترويجيّ: كلُّ الأقسامِ بالعربيّة، بالسمةِ الداكنة ثمّ بعضُها بالفاتحة
import sys, os
sys.path.insert(0, os.path.dirname(__file__))
from ui import *
import data
def pic(n, wait_=1.2): time.sleep(wait_); shot(n); print('SHOT', n, flush=True)
def fresh(): data.stop(); data.start(); time.sleep(7); [tap(b, 3, True) for b in ('لاحقاً',) if find(b, True)]
def back(): sh('input keyevent 4'); time.sleep(1.5)
def up(n=1):
    for _ in range(n): sh(SWIPE); time.sleep(.8)
HOST = 'http://media.example' if '1 received' in sh('ping -c1 -W3 media.example') else 'http://10.0.2.2:8000'; print('HOST', HOST)
def typed(text):
    n = next((x for x in nodes() if x[3] == 'android.widget.EditText'), None)
    if n: sh(f'input tap {n[1]} {n[2]}'); time.sleep(1); sh('input keyevent 123'); sh('input keyevent ' + ' '.join(['67'] * 90)); sh(f"input text '{text}'"); time.sleep(.5); sh('input keyevent 111'); time.sleep(1)
    else: print('NO FIELD')
def clean():
    sh('settings put global sysui_demo_allowed 1')
    for a in ('enter', 'clock -e hhmm 1000', 'battery -e level 100 -e plugged false', 'network -e wifi show -e level 4 -e mobile hide', 'notifications -e visible false'):
        sh(f'am broadcast -a com.android.systemui.demo -e command {a}')
def step(f):
    try: f()
    except Exception as e: print('STEP FAILED', f.__name__, repr(e), flush=True)

v, a = data.media('video'), data.media('audio'); print(list(v), list(a))
V = lambda n: (n + '.mp4', v[n + '.mp4']); A = lambda n: (n + '.mp3', a[n + '.mp3'])
H = [data.entry(1, 'غروب على جبال الأطلس', file=V('غروب على جبال الأطلس')), data.entry(2, 'نسيم المساء', audio=True, file=A('نسيم المساء')),
     data.entry(3, 'رحلة في الطبيعة', playlistTitle='رحلة في الطبيعة', playlistRequested=3, playlistSaved=3, savedPath='Movies/GMD/رحلة في الطبيعة', savedBytes=sum(V(n)[1][1] for n in ('01 - قمم الثلج', '02 - بحيرة الفجر', '03 - شفق بنفسجي'))),
     data.entry(4, 'صباح على المحيط', file=V('صباح على المحيط')), data.entry(5, 'ليل الصحراء', 'CANCELLED'), data.entry(6, 'ضوء على النحاس', audio=True, file=A('ضوء على النحاس')), data.entry(7, 'ضباب الغابة', file=V('ضباب الغابة'))]
data.stop(); data.prefs('ar', 'DARK'); data.history(H); clean()

def menu():
    fresh(); pic('menu'); up(2); pic('menu2')
def tasks():
    fresh(); tap('متابعة المهامّ', 20); pic('tasks', 3)
    tap('نسيم المساء', 8, long=True); pic('tasks-select')
    tap('حذف', 8, True); pic('tasks-confirm')
    n = [x for x in nodes() if x[0] == 'حذف']
    if n: sh(f'input tap {n[-1][1]} {n[-1][2]}'); pic('tasks-undo', .8); tap('تراجع', 5, True)
def video():
    fresh(); tap('تنزيل فيديو', 20, scroll=2); typed(HOST + '/watch/atlas'); tap('جلب', 4) ; time.sleep(25); pic('video'); up(1); pic('video2')
def audio():
    fresh(); tap('تنزيل صوت', 20, scroll=2); pic('audio', 2)
def extras():
    fresh(); tap('خيارات إضافية', 20, scroll=2); pic('extras', 2)
def files():
    fresh(); tap('رابط مباشر', 20, scroll=2)
    for f in ('gnu-manifesto.pdf', 'wallpapers.zip', 'debian-logo.png'):
        typed(f'{HOST}/{f}'); tap('تنزيل', 6, True); time.sleep(6)
    pic('files', 2); up(1); pic('files2')
def gallery():
    fresh(); tap('المعرض', 20, scroll=3); pic('gallery', 4); tap('رحلة في الطبيعة', 10, scroll=2); pic('gallery-list', 3)
    tap('02 - ', 10, scroll=1); time.sleep(4); w, h = screen(); sh(f'input tap {w//2} {h//2}'); pic('player-video', .6)
    for _ in range(8):      # القراءةُ تعجزُ والصورةُ تتحرّك، فيُوقَفُ أوّلاً
        sh(f'input tap {w//2} {int(h*.885)}'); time.sleep(.7)
        if find('تشغيل', True): break
    n = find('مستوى الصوت')
    if n:
        sh(f'input tap {n[1]} {n[2]}'); time.sleep(.6); sh(f'input swipe {w//4} {int(h*.35)} {w//4} {int(h*.45)} 500'); sh(f'input tap {w//2} {int(h*.885)}'); pic('player-volume', .3)
    else: print('NO VOLUME', texts()[:12])
    back()
def sounds():
    fresh(); tap('المعرض', 20, scroll=3); tap('الصوتيّات', 10, True); pic('gallery-audio', 3); tap('نسيم المساء', 10, scroll=2); time.sleep(14); pic('bar')
    back(); pic('menu-bar'); up(2); tap('المشغّل', 10, True, scroll=2); pic('player', 3); back(); tap('إغلاق المشغّل', 6, True)
def history(): fresh(); up(2); tap('السجلّ', 20, scroll=2); pic('history', 2)
def trim():
    fresh(); tap('المعرض', 20, scroll=3); tap('غروب على', 10, long=True, scroll=2); tap('اقتصاص', 6); pic('trim', 3)
def shrink(): fresh(); up(2); tap('تقليص الحجم', 20, scroll=2); pic('shrink', 2)
def info(): fresh(); up(2); tap('معلومات الوسائط', 20, scroll=2); typed(HOST + '/watch/atlas'); tap('جلب', 4); time.sleep(20); pic('info')
def settings(): fresh(); up(3); tap('الإعدادات', 20, True, scroll=2); pic('settings', 2)
def light():
    data.stop(); data.prefs('ar', 'LIGHT'); fresh(); pic('light-menu'); tap('المعرض', 20, scroll=3); pic('light-gallery', 4)
def english():
    data.stop(); data.prefs('en', 'DARK'); fresh(); pic('en-menu')
for f in (menu, history, tasks, video, audio, extras, files, gallery, sounds, trim, shrink, info, settings, light, english): step(f)
