# قائمةٌ محلّيّةٌ من ثلاثةِ مقاطع، والثاني منها يُرفَضُ أوّلَ مرّةٍ يُطلَب
import http.server, json, os, sys
hits = {}
class H(http.server.SimpleHTTPRequestHandler):
    def do_GET(self):
        n = hits[self.path] = hits.get(self.path, 0) + 1
        print(n, self.path, flush=True)
        if self.path == '/feed.xml':
            b = ('<?xml version="1.0"?><rss version="2.0"><channel><title>serialtest</title>' + ''.join(
                f'<item><title>part{i}</title><link>http://10.0.2.2:8000/v{i}.mp4</link></item>' for i in (1, 2, 3)) + '</channel></rss>').encode()
            self.send_response(200); self.send_header('Content-Type', 'application/rss+xml'); self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b); return
        if self.path == '/watch/atlas':
            b = '<!DOCTYPE html><html><head><meta charset="utf-8"><title>غروب على جبال الأطلس</title><script type="application/ld+json">' + json.dumps({'@context': 'https://schema.org', '@type': 'VideoObject', 'name': 'غروب على جبال الأطلس', 'description': 'مشهد هادئ للشمس وهي تغيب خلف قمم الأطلس.', 'duration': 'PT2M30S', 'width': 1920, 'height': 1080, 'author': {'@type': 'Person', 'name': 'قناة الطبيعة'}, 'contentUrl': f'http://{self.headers["Host"]}/atlas.mp4', 'interactionStatistic': {'@type': 'InteractionCounter', 'interactionType': 'https://schema.org/WatchAction', 'userInteractionCount': 128400}}) + '</script></head><body></body></html>'
            b = b.encode()
            self.send_response(200); self.send_header('Content-Type', 'text/html; charset=utf-8'); self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b); return
        if self.path == '/v2.mp4' and n == 1: self.send_error(404); return
        super().do_GET()
    do_HEAD = http.server.SimpleHTTPRequestHandler.do_HEAD
os.chdir(sys.argv[1]); http.server.ThreadingHTTPServer(('0.0.0.0', int(sys.argv[2]) if len(sys.argv) > 2 else 8000), H).serve_forever()
