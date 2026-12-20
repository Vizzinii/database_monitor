# -*- coding: utf-8 -*-
'''W4.7 合成负载/延迟基线（功能机 2 vCPU/2.9GB，不是容量结论）：并发 /agent/report + 管理查询延迟。
在 W4 fresh 实例本机执行：python3 tests/w4_load.py evidence/W4/w4_load_result.json [batches] [concurrency]'''
import concurrent.futures as cf, datetime as dt, http.cookiejar, json, os, statistics, sys, time, urllib.error, urllib.parse, urllib.request, uuid, random
BASE = os.environ.get('DEMX_W4_BASE', 'http://127.0.0.1:18087').rstrip('/')
ROOT = os.environ.get('DEMX_W4_ROOT', '/home/demxdev/w4-fresh')
OUT = sys.argv[1] if len(sys.argv) > 1 else 'evidence/W4/w4_load_result.json'
N = int(sys.argv[2]) if len(sys.argv) > 2 else 160
CONC = int(sys.argv[3]) if len(sys.argv) > 3 else 4
TZ = dt.timezone(dt.timedelta(hours=8))
def props(p):
    d = {}
    for l in open(p, encoding='utf-8', errors='replace'):
        l = l.strip()
        if l and not l.startswith('#') and '=' in l:
            k, v = l.split('=', 1); d[k.strip()] = v.strip()
    return d
st = props(os.path.join(ROOT, 'agent', 'data', 'state.properties'))
conf = props(os.path.join(ROOT, 'agent', 'conf', 'agent.properties'))
AGENT_ID = st['agent.id']; AGENT_KEY = conf['agent.key']; HOST_ID = int(st['agent.hostId'])
def raw(path, headers=None, data=None, method='GET', timeout=40):
    r = urllib.request.Request(BASE + path, data=data, headers=headers or {}, method=method)
    t0 = time.perf_counter()
    try:
        x = urllib.request.urlopen(r, timeout=timeout); b = x.read(); code = x.status
    except urllib.error.HTTPError as e:
        b = e.read(); code = e.code
    return code, b, (time.perf_counter() - t0) * 1000.0
def pct(v, p):
    if not v: return None
    s = sorted(v); k = min(len(s) - 1, int(round((p / 100.0) * (len(s) - 1))))
    return round(s[k], 2)
def report_one(i):
    now = dt.datetime.now(TZ)
    bid = 'w4load-%s-%d' % (uuid.uuid4().hex[:10], i)
    samples = []
    for m, unit, lo, hi in [('host.cpu.usage_percent', '%', 1, 95), ('host.memory.usage_percent', '%', 20, 80), ('host.swap.usage_percent', '%', 0, 30), ('host.disk.usage_percent', '%', 50, 90), ('host.load.1m', 'count', 0, 4), ('host.load.5m', 'count', 0, 4), ('host.load.15m', 'count', 0, 4), ('host.net.rx_kbps', 'kbit/s', 1, 4000), ('host.net.tx_kbps', 'kbit/s', 1, 4000), ('host.disk.read_kbps', 'KB/s', 0, 3000), ('host.disk.write_kbps', 'KB/s', 0, 3000), ('host.uptime_seconds', 's', 1000, 50000), ('host.disk.read_wait_ms_per_op', 'ms/op', 0, 3), ('host.disk.write_wait_ms_per_op', 'ms/op', 0, 3)]:
        samples.append({'family': 'host.stat', 'resourceType': 'HOST', 'resourceId': HOST_ID, 'metric': m, 'value': round(random.uniform(lo, hi), 2), 'unit': unit, 'status': 'OK'})
    body = {'batchId': bid, 'collectedAt': now.isoformat(timespec='seconds'), 'configVersion': 0, 'samples': samples}
    code, b, ms = raw('/agent/report', {'Content-Type': 'application/json', 'X-Agent-Id': AGENT_ID, 'X-Agent-Key': AGENT_KEY}, json.dumps(body).encode(), 'POST')
    ok = code == 200
    return {'ok': ok, 'code': code, 'ms': ms, 'samples': len(samples) if ok else 0}
def main():
    cj = http.cookiejar.CookieJar(); op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj)); csrf = [None]
    def api(path, method='GET', body=None):
        h = {'Content-Type': 'application/json'}
        if method != 'GET' and csrf[0]: h.update({'X-CSRF-Token': csrf[0], 'Origin': BASE})
        req = urllib.request.Request(BASE + path, data=None if body is None else json.dumps(body).encode(), headers=h, method=method)
        t0 = time.perf_counter()
        try:
            x = op.open(req, timeout=40); c = x.status; b = x.read()
        except urllib.error.HTTPError as e:
            c = e.code; b = e.read()
        ms = (time.perf_counter() - t0) * 1000.0
        j = json.loads(b.decode('utf-8', 'replace') or '{}') if b[:1] in b'[{ ' else b.decode('utf-8', 'replace')
        if isinstance(j, dict) and path.startswith('/api/auth/') and j.get('csrfToken'): csrf[0] = j['csrfToken']
        return c, j, ms
    pw = open(os.path.join(ROOT, 'secrets', 'admin.pass'), encoding='ascii').read().strip()
    c, r, _ = api('/api/auth/login', 'POST', {'username': 'admin', 'password': pw}); assert c == 200 and r.get('authenticated') is True, (c, r)
    c, st0, _ = api('/api/ingest/stats'); before = st0.get('accepted', 0)
    t0 = time.time(); lat = []; okc = 0; samples = 0; fails = {}
    with cf.ThreadPoolExecutor(max_workers=CONC) as ex:
        for r in ex.map(report_one, range(N)):
            lat.append(r['ms'])
            if r['ok']: okc += 1; samples += r['samples']
            else: fails[str(r['code'])] = fails.get(str(r['code']), 0) + 1
    ingest_elapsed = time.time() - t0
    time.sleep(3)
    c, st1, _ = api('/api/ingest/stats'); accepted_delta = st1.get('accepted', 0) - before
    # management query latencies
    q = {}
    for name, path in [('hosts', '/api/hosts'), ('samples', '/api/samples?limit=100'), ('ingestStats', '/api/ingest/stats'), ('metricQuery24h', '/api/metrics/query?resourceType=HOST&resourceId=%d&metric=host.cpu.usage_percent&from=%s&to=%s&step=5m' % (HOST_ID, urllib.parse.quote((dt.datetime.now(TZ) - dt.timedelta(hours=24)).isoformat(timespec='seconds')), urllib.parse.quote(dt.datetime.now(TZ).isoformat(timespec='seconds'))))]:
        ls = []
        for _ in range(12):
            c, j, ms = api(path); ls.append(ms)
        q[name] = {'p50': pct(ls, 50), 'p95': pct(ls, 95), 'max': round(max(ls), 2), 'status': c}
    out = {'suite': 'w4_load', 'note': 'Functional VM 2 vCPU/2.9GB shared with 2 Agents and one DM8 instance; NOT a capacity conclusion (target environment 8 vCPU/16GB is unavailable).',
           'time': time.strftime('%Y-%m-%dT%H:%M:%S'), 'batches': N, 'concurrency': CONC, 'samplesPerBatch': 14,
           'reportOk': okc, 'reportFailed': fails, 'reportLatencyMs': {'p50': pct(lat, 50), 'p95': pct(lat, 95), 'p99': pct(lat, 99), 'max': round(max(lat), 2)},
           'ingestElapsedSec': round(ingest_elapsed, 2), 'reportsPerSec': round(okc / ingest_elapsed, 2), 'samplesAccepted': samples,
           'acceptedDeltaByStats': accepted_delta, 'queryLatencyMs': q}
    os.makedirs(os.path.dirname(os.path.abspath(OUT)), exist_ok=True)
    json.dump(out, open(OUT, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print(json.dumps(out, ensure_ascii=False, indent=1))
    sys.exit(0 if okc == N and accepted_delta == N else 1)
if __name__ == '__main__': main()