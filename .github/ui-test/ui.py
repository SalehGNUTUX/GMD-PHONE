import subprocess,re,sys,time,os
A='adb'; S=os.environ.get('OUT','out')
def sh(c): return subprocess.run([A,'shell',c],capture_output=True,text=True).stdout
_w,_h=map(int,re.findall(r'(\d+)x(\d+)',sh('wm size'))[-1])
SWIPE=f'input swipe {_w//2} {_h*3//4} {_w//2} {_h//3} 400'
def nodes():
    for _ in range(5):
        sh('uiautomator dump /sdcard/u.xml >/dev/null 2>&1'); x=sh('cat /sdcard/u.xml')
        if "isn't respond" in x or 'isn&apos;t respond' in x or 'isn&#39;t respond' in x:
            m=re.search(r'text="Wait"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x)
            if m: a,b,c,d=map(int,m.groups()); sh(f'input tap {(a+c)//2} {(b+d)//2}'); time.sleep(3); continue
        if '<node' in x: break
        time.sleep(2)
    out=[]
    for m in re.finditer(r'<node [^>]*>',x):
        n=m[0]; g=lambda k:(re.search(k+r'="([^"]*)"',n) or [0,''])[1]
        b=list(map(int,re.findall(r'\d+',g('bounds'))))
        t=g('text') or g('content-desc')
        if (t or g('class')=='android.widget.EditText') and b: out.append((t.replace('&#10;','\n'),(b[0]+b[2])//2,(b[1]+b[3])//2,g('class')))
    return out
def find(t,exact=False):
    for n in nodes():
        if (n[0]==t) if exact else (t in n[0]): return n
def wait(t,s=60,exact=False):
    e=time.time()+s
    while time.time()<e:
        n=find(t,exact)
        if n: return n
        time.sleep(2)
def tap(t,s=40,exact=False,long=False,scroll=0):
    for i in range(scroll+1):
        n=wait(t,s if i==scroll else 4,exact)
        if n: break
        sh(SWIPE); time.sleep(1)
    if not n: print('MISSING',t,[x[0][:30] for x in nodes()][:40]); return False
    sh(f'input swipe {n[1]} {n[2]} {n[1]} {n[2]} 900' if long else f'input tap {n[1]} {n[2]}'); time.sleep(1.5); return True
def shot(n):
    d=subprocess.run([A,'exec-out','screencap','-p'],capture_output=True).stdout; open(f'{S}/{n}.png','wb').write(d)
def texts(): return [n[0] for n in nodes()]
def screen():
    m=re.search(r'cur=(\d+)x(\d+)',sh('dumpsys window displays')); return int(m[1]),int(m[2])
