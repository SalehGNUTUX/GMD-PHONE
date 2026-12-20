# المشغّلُ على محاكٍ: مقطعانِ في قائمة، بالنقرِ كما يفعلُ المستخدم، وصورةٌ لكلِّ خطوة.
import sys, os
sys.path.insert(0, os.path.dirname(__file__))
from ui import *
import ui
ok = {}
def check(name, cond, extra=''): ok[name] = bool(cond); print(('PASS ' if cond else 'FAIL ') + name, extra, flush=True)
def size():
    m = re.search(r'cur=(\d+)x(\d+)', sh('dumpsys window displays')); return int(m[1]), int(m[2])
def paused():
    # القراءةُ تعجزُ والشاشةُ تتبدّل، فيُوقَفُ المقطعُ أوّلاً بموضعِ الزرّ: وسطَ الأسفل
    for _ in range(8):
        w, h = size(); sh(f'input tap {w//2} {int(h*.885)}'); time.sleep(0.7)
        if find('Play', True): return True
    print('NOT PAUSED', texts()[:20]); return False
def press(t):
    n = find(t)
    if n: sh(f'input tap {n[1]} {n[2]}'); time.sleep(1)
    else: print('MISSING', t, texts()[:20])
    return n
def secs():
    # شريطُ الصوتِ يكتبُ «الموضع / المدّة»، وهو أصدقُ من مدّةٍ على صورةِ مقطع
    b = [x for x in texts() if re.fullmatch(r'\d+:\d\d / \d+:\d\d', x)]
    if b: m, s = b[0].split(' / ')[0].split(':'); return int(m) * 60 + int(s)
    c = [x for x in texts() if re.fullmatch(r'\d+:\d\d(:\d\d)?', x)]
    return sum(int(p) * 60 ** i for i, p in enumerate(reversed(c[0].split(':')))) if c else -1
def open_tasks():
    # اللافتةُ إذا غابت زحزحت البطاقةَ تحتَ النقرة، فيُتحقَّقُ من تبدُّلِ الشاشةِ وتُعادُ مرّةً واحدة
    for i in range(2):
        tap('Task monitor', 20, scroll=2)
        if not find('Welcome to GMD'): return print('tasks opened, tap', i + 1) or True
        print('STILL IN THE MENU'); shot(f'tap-{i}')
    return False
def home():
    sh('am start -n com.gnutux.gmd.debug/com.gnutux.gmd.MainActivity'); time.sleep(8)
    for b in ('Later', 'Hide'):
        if find(b, True): tap(b, 5, True)
def player():
    home()
    tap('Gallery', 30, scroll=4); tap('serial', 15, scroll=2); shot('02-folder')
    tap('clipA', 20, scroll=2); time.sleep(3); paused(); shot('03-player')
    check('gallery opens a video inside the app', find('Open in another app'))
    check('the title shows', find('clipA'))
    a = secs(); press('Forward 10 seconds'); b = secs(); shot('04-forward')
    check('forward moves ten seconds', a >= 0 and 8 <= b - a <= 12, f'{a} {b}')
    press('Forward 10 seconds'); press('Back 10 seconds'); c = secs(); check('and back returns', c > 0 and abs(c - b) <= 2, str(c))
    press('Forward 10 seconds'); d = secs(); press('Play'); time.sleep(8); shot('05-playing')
    check('title and controls fade while playing', d > 0 and not find('Open in another app'))
    sh('input keyevent 4'); time.sleep(3)
    tap('clipA', 20, scroll=2); time.sleep(2); paused(); n = find('Resumed at'); e = secs(); shot('06-resumed')
    check('reopening resumes where it stopped', d > 0 and e >= d, f'{d} {e}'); check('and says so', n)
    if n: press('Start over'); f = secs(); check('start over goes back to the beginning', 0 <= f < 15, str(f))
    press('Next'); time.sleep(3); paused(); shot('07-next'); check('next opens the second video', find('clipB'))
    press('Previous'); time.sleep(3); paused(); check('and previous returns to the first', find('clipA'))
def playlist():
    home()
    tap('Download Video', 20, scroll=2) or tap('Video', 10)
    n = wait('Enter URL', 20)
    if n: sh(f'input tap {n[1]} {n[2]}'); time.sleep(1); sh("input text 'http://10.0.2.2:8000/feed.xml'"); time.sleep(1); sh('input keyevent 111')
    tap('Fetch info', 10)
    seen = wait('3 of 3', 180) or wait('Download 3', 5); shot('08-playlist'); check('the playlist is recognised', seen)
    tap('Download 3', 20, scroll=5); shot('09-downloading')
    ls = ''
    for _ in range(60):
        ls = sh('ls -R /sdcard/Movies/GMD'); 
        if all(f'part{i}' in ls for i in (1, 2, 3)): break
        time.sleep(3)
    shot('10-finished'); print(ls)
    check('every item arrives, the refused one included', all(f'part{i}' in ls for i in (1, 2, 3)))
    check('and none arrives twice', ls.count('.mp4') == 5, str(ls.count('.mp4')))
def percent():
    c = [x for x in texts() if re.fullmatch(r'\d+%', x)]; return int(c[0][:-1]) if c else -1
def watch(name='clipA'):
    tap(name, 20, scroll=2); time.sleep(3); paused()
def sound():
    # مستوى الصوتِ في الفيديو: أيقونةٌ ومزلاقٌ وسحبة، ويبقى للمقطعِ التالي
    home(); tap('Gallery', 30, scroll=4); tap('serial', 15, scroll=2); watch()
    check('the video player has a volume button', press('Volume')); a = percent(); shot('11-volume'); check('it opens a slider at the full level', a == 100, str(a))
    press('Mute'); b = percent(); check('mute silences it', b == 0, str(b))
    w, h = size(); sh(f'input swipe {w//4} {int(h*.55)} {w//4} {int(h*.25)} 600'); time.sleep(1); c = percent(); shot('12-drag'); check('dragging up raises it', 15 < c < 90, str(c))
    press('Next'); time.sleep(3); paused(); d = percent() if percent() >= 0 else (press('Volume'), percent())[1]; check('and the next video keeps it', abs(d - c) <= 1, str(d))
    press('Forward 10 seconds'); press('Forward 10 seconds'); sh('input keyevent 4'); time.sleep(2)
    # ما تُرِكَ يُعرَضُ إكمالُه في المعرضِ والمهامّ
    sh('input keyevent 4'); time.sleep(1); n = find('Continue watching'); shot('13-left'); check('a video left open is offered in the gallery', n and find('clipB'))
    if n: tap('Continue watching', 5); time.sleep(3); paused(); e = secs(); check('and continues where it stopped', find('clipB') and e >= 15, str(e)); sh('input keyevent 4'); time.sleep(2)
    # الصوتُ في أسفلِ التطبيقِ في كلِّ شاشة
    tap('Audio', 10, True); tap('song', 20, scroll=2); time.sleep(3); shot('14-bar')
    check('audio plays in the bottom player', find('Pause', True) and find('Close the player') or find('Pause', True))
    t = secs(); sh('input keyevent 4'); time.sleep(4); u = secs(); check('it keeps playing in the menu', find('Pause', True) and u > t, f'{t} {u}'); shot('15-menu')
    check('it has a volume button', press('Volume')); v = [x for x in texts() if re.fullmatch(r'\d+', x)]; shot('16-audio-volume'); check('with the same level as video', any(abs(int(x) - d) <= 1 for x in v), str(v)); sh('input keyevent 4'); time.sleep(1)
    check('and in the tasks', open_tasks() and find('Pause', True)); check('the tasks offer the left video too', find('Continue watching'))
def tasks():
    import data
    vids = data.media('video'); print(vids)
    data.stop(); data.history([data.entry(1, 'first task', file=('clipA.mp4', vids['clipA.mp4'])), data.entry(2, 'second task', 'FAILED', error='ERROR: test')])
    home(); check('the tasks open', open_tasks()); seen = wait('second task', 15, True); shot('17-tasks'); check('both tasks are listed', seen and find('clipA.mp4'))
    tap('second task', 10, long=True); tap('Delete', 10, True); check('removing asks first', wait('10 seconds to undo', 10)); shot('18-confirm'); press('Cancel'); check('cancelling keeps it', find('second task'))
    tap('Delete', 10, True); wait('10 seconds to undo', 10)
    n = [x for x in nodes() if x[0] == 'Delete']; sh(f'input tap {n[-1][1]} {n[-1][2]}'); time.sleep(1); n = wait('Undo', 8, True); shot('19-undo')
    check('then offers an undo', n)
    if n: sh(f'input tap {n[1]} {n[2]}'); time.sleep(2)
    check('and undo brings it back', wait('second task', 8)); check('the other was not touched', find('clipA.mp4'))
    sh('input keyevent 4'); time.sleep(2); tap('Settings', 4, True, scroll=4); time.sleep(2); t = texts(); shot('20-settings'); check('a section opens at its top', 'Settings' in t and 'Language' in t, str(t[:6]))
    sh('input keyevent 4'); time.sleep(2); check('and the menu keeps its place', find('Media Info')); tap('Task monitor', 2) or [sh(f'input swipe 500 900 500 1900 300') for _ in range(4)] and open_tasks()
    n = find('Remove from list'); check('a finished task has its own remove button', n)
{'player': player, 'playlist': playlist, 'sound': sound, 'tasks': tasks}[sys.argv[1]]()
bad = [k for k, v in ok.items() if not v]
print('\n%d passed, %d failed' % (len(ok) - len(bad), len(bad)))
sys.exit(bool(bad) or not ok)
