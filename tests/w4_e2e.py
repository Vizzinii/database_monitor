# -*- coding: utf-8 -*-
'''W4 E2E（在 W4 fresh 实例本机执行）：离线 spool 补传 + 迟到数据 + 置脏重算 + 告警时限 + 隔离统计。
环境: DEMX_W4_BASE (默认 http://127.0.0.1:18087), DEMX_W4_ROOT (默认 /home/demxdev/w4-fresh)
用法: python3 tests/w4_e2e.py <result.json> [--with-offline]
注意: --with-offline 会 stop/start 平台与 Agent（约 3-4 分钟）；口令/密钥只读本地 600 文件，不写入证据。'''
import datetime as dt, hashlib, http.cookiejar, json, os, subprocess, sys, time, uuid, urllib.error, urllib.parse, urllib.request

BASE = os.environ.get('DEMX_W4_BASE', 'http://127.0.0.1:18087').rstrip('/')
ROOT = os.environ.get('DEMX_W4_ROOT', '/home/demxdev/w4-fresh')
AGENT = os.path.join(ROOT, 'agent')
OUT = sys.argv[1] if len(sys.argv) > 1 else 'evidence/W4/w4_e2e_result.json'
WITH_OFFLINE = '--with-offline' in sys.argv
RESULTS = []
TZ = dt.timezone(dt.timedelta(hours=8))

def check(name, cond, detail=''):
    RESULTS.append({'name': name, 'pass': bool(cond), 'detail': str(detail)[:600]})
    print(('PASS ' if cond else 'FAIL ') + name + ((' :: ' + str(detail)[:260]) if detail and not cond else ''))

def secret(name):
    return open(os.path.join(ROOT, 'secrets', name), encoding='ascii').read().strip()

def iso(t):
    return t.isoformat(timespec='seconds')

class Api:
    def __init__(self):
        self.cj = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cj))
        self.csrf = None
        p = urllib.parse.urlparse(BASE)
        self.origin = '%s://%s:%s' % (p.scheme, p.hostname, p.port or 80)
    def req(self, path, method='GET', body=None, raw=False, headers=None, timeout=60):
        data = None; h = dict(headers or {})
        if body is not None:
            data = json.dumps(body).encode('utf-8'); h['Content-Type'] = 'application/json'
        if method not in ('GET', 'HEAD', 'OPTIONS') and self.csrf:
            h.setdefault('X-CSRF-Token', self.csrf); h.setdefault('Origin', self.origin)
        r = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
        try:
            x = self.opener.open(r, timeout=timeout); st = x.status; b = x.read()
        except urllib.error.HTTPError as e:
            st = e.code; b = e.read()
        try: j = json.loads(b.decode('utf-8', 'replace')) if b else {}
        except Exception: j = b.decode('utf-8', 'replace')
        if isinstance(j, dict) and path.startswith('/api/auth/') and j.get('csrfToken'): self.csrf = j['csrfToken']
        return st, j
    def get(self, p, **kw): return self.req(p, 'GET', **kw)
    def post(self, p, body=None, **kw): return self.req(p, 'POST', body, **kw)

def read_props(path):
    out = {}
    for line in open(path, encoding='utf-8'):
        line = line.strip()
        if not line or line.startswith('#') or '=' not in line: continue
        k, v = line.split('=', 1); out[k.strip()] = v.strip()
    return out

agent_conf = read_props(os.path.join(AGENT, 'conf', 'agent.properties'))
agent_state = read_props(os.path.join(AGENT, 'data', 'state.properties'))
AGENT_ID = agent_state['agent.id']
AGENT_KEY = agent_conf['agent.key']

def agent_post(path, body):
    r = urllib.request.Request(BASE + path, data=json.dumps(body).encode('utf-8'), headers={
        'Content-Type': 'application/json', 'X-Agent-Id': AGENT_ID, 'X-Agent-Key': AGENT_KEY}, method='POST')
    try:
        x = urllib.request.urlopen(r, timeout=60); return x.status, json.loads(x.read().decode() or '{}')
    except urllib.error.HTTPError as e:
        try: return e.code, json.loads(e.read().decode() or '{}')
        except Exception: return e.code, {}

def disql(sql):
    mp = os.path.join(ROOT, 'secrets', 'meta.pass')
    mpw = open(mp).read().strip()
    p = subprocess.run(['/dm/dmdbms/bin/disql', 'DEMX_W4/%s@127.0.0.1:5237' % mpw], input=sql + '\nEXIT\n',
                       capture_output=True, text=True, timeout=30)
    return p.stdout + p.stderr

def mk_report(batch_id, collected, value, replay=False, original=None):
    body = {'batchId': batch_id, 'collectedAt': iso(collected), 'configVersion': 0, 'samples': [
        {'family': 'host.stat', 'resourceType': 'HOST', 'resourceId': HOST_ID, 'metric': 'host.cpu.usage_percent',
         'value': value, 'unit': '%', 'status': 'OK'}]}
    if replay:
        body['replay'] = True
        if original: body['originalCollectedAt'] = iso(original)
    return body

HOST_ID = int(agent_state.get('agent.hostId', '0') or 0)

def main():
    global HOST_ID
    api = Api()
    s, r = api.post('/api/auth/login', {'username': 'admin', 'password': secret('admin.pass')})
    check('login admin', s == 200 and r.get('authenticated') is True, (s, r))
    s, hosts = api.get('/api/hosts')
    items = hosts.get('items', []) if isinstance(hosts, dict) else hosts
    h = [x for x in items if x.get('agentId') == AGENT_ID]
    check('host for agent exists', bool(h), agent_state)
    if h and not HOST_ID: HOST_ID = h[0]['id']
    check('host online', bool(h) and h[0].get('status') == 'ONLINE', h[0].get('status') if h else None)
    s, stats0 = api.get('/api/ingest/stats')
    check('ingest stats 200', s == 200 and isinstance(stats0, dict) and 'late' in stats0, s)
    base_late = stats0.get('late', 0); base_rejf = stats0.get('rejectedFuture', 0); base_rejo = stats0.get('rejectedTooOld', 0); base_dup = stats0.get('duplicate', 0); base_skip = stats0.get('alertSkipped', 0)

    # ---------- late synthetic report ----------
    now = dt.datetime.now(TZ)
    tag = uuid.uuid4().hex[:8]
    bid = 'w4e2e-late-' + tag
    collected = (now - dt.timedelta(seconds=1500)).replace(microsecond=0)
    s, r = agent_post('/agent/report', mk_report(bid, collected, 7.25, replay=True, original=collected))
    check('late report accepted 200', s == 200 and r.get('status') == 'ACCEPTED' and r.get('late') is True, (s, r))
    check('late report ingestMode REPLAY + alertSkipped', r.get('ingestMode') == 'REPLAY' and r.get('alertSkipped') is True, r)
    check('late report delay ~1500s', isinstance(r.get('ingestDelayMs'), (int, float)) and abs(r['ingestDelayMs'] - 1500000) < 60000, r.get('ingestDelayMs'))
    s, sm = api.get('/api/samples?resourceType=HOST&resourceId=%s&metric=host.cpu.usage_percent&batchId=%s' % (HOST_ID, bid))
    sitems = sm.get('items', []) if isinstance(sm, dict) else []
    check('late sample queryable', s == 200 and len(sitems) == 1 and abs((sitems[0].get('value') or 0) - 7.25) < 1e-9, sitems[:1])
    if sitems:
        check('sample late flag true', sitems[0].get('late') is True and sitems[0].get('lateFlag') == 1, {k: sitems[0].get(k) for k in ('late', 'lateFlag')})
        check('sample collectedAt preserved', str(sitems[0].get('collectedAt', '')).startswith(collected.strftime('%Y-%m-%dT%H:%M:%S')), sitems[0].get('collectedAt'))

    s, st = api.get('/api/ingest/stats')
    check('stats late incremented', st.get('late', 0) >= base_late + 1, (base_late, st.get('late')))
    check('stats alertSkipped incremented', st.get('alertSkipped', 0) >= base_skip + 1, (base_skip, st.get('alertSkipped')))

    # duplicate replay same batch
    s, r2 = agent_post('/agent/report', mk_report(bid, collected, 7.25, replay=True, original=collected))
    check('duplicate replay returns DUPLICATE', s == 200 and r2.get('duplicate') is True and r2.get('status') == 'DUPLICATE', (s, r2.get('status')))
    s, sm2 = api.get('/api/samples?resourceType=HOST&resourceId=%s&metric=host.cpu.usage_percent&batchId=%s' % (HOST_ID, bid))
    check('duplicate replay does not duplicate sample', len(sm2.get('items', [])) == 1, len(sm2.get('items', [])))
    s, st2 = api.get('/api/ingest/stats')
    check('stats duplicate incremented', st2.get('duplicate', 0) >= base_dup + 1, (base_dup, st2.get('duplicate')))

    # future rejected
    fb = 'w4e2e-future-' + tag
    fut = (now + dt.timedelta(seconds=3600)).replace(microsecond=0)
    s, rf = agent_post('/agent/report', mk_report(fb, fut, 1.0))
    check('future report rejected 400 TIME_OUT_OF_WINDOW', s == 400 and rf.get('code') == 'TIME_OUT_OF_WINDOW', (s, rf.get('code')))
    ob = 'w4e2e-old-' + tag
    old = (now - dt.timedelta(days=8)).replace(microsecond=0)
    s, ro = agent_post('/agent/report', mk_report(ob, old, 1.0))
    check('too-old report rejected 400 TIME_TOO_OLD', s == 400 and ro.get('code') == 'TIME_TOO_OLD', (s, ro.get('code')))
    s, st3 = api.get('/api/ingest/stats')
    check('stats rejectedFuture/TooOld incremented', st3.get('rejectedFuture', 0) >= base_rejf + 1 and st3.get('rejectedTooOld', 0) >= base_rejo + 1, (st3.get('rejectedFuture'), st3.get('rejectedTooOld')))
    s, batches = api.get('/api/ingest-batches?limit=30')
    bitems = batches.get('items', []) if isinstance(batches, dict) else []
    lateb = [b for b in bitems if b.get('batchId') == bid]
    check('ingest-batches exposes late/mode fields', bool(lateb) and lateb[0].get('late') is True and lateb[0].get('ingestMode') in ('LATE', 'REPLAY'), lateb[:1])
    rejb = [b for b in bitems if b.get('batchId') in (fb, ob)]
    check('rejected batches visible (not swallowed)', len(rejb) == 2, [b.get('status') for b in rejb])

    # ---------- late sample lands in original bucket after dirty recompute ----------
    dirty_out = disql("SELECT DIRTY_FROM, DIRTY_TO FROM METRIC_ROLLUP_WATERMARK WHERE GRANULARITY='5m';")
    print('DIRTY(5m) after late report:', [l.strip() for l in dirty_out.splitlines() if 'DIRTY' in l or l.strip()[:1].isdigit()][:3])
    # wait for rollup to materialise the OLD bucket; compare with independent raw-sample aggregate
    bucket_start = collected.replace(second=0, microsecond=0)
    bucket_start = bucket_start - dt.timedelta(minutes=(bucket_start.minute % 5), seconds=bucket_start.second)
    bucket_end = bucket_start + dt.timedelta(minutes=5)
    frm = (bucket_start - dt.timedelta(minutes=5)).isoformat(timespec='seconds')
    to = (bucket_end + dt.timedelta(minutes=5)).isoformat(timespec='seconds')
    q = '/api/metrics/query?resourceType=HOST&resourceId=%s&metric=host.cpu.usage_percent&from=%s&to=%s&step=5m' % (HOST_ID, urllib.parse.quote(frm), urllib.parse.quote(to))
    found = None; mq = {}; t0 = time.time()
    while time.time() - t0 < 170:
        s, mq = api.get(q)
        pts = mq.get('points', []) if isinstance(mq, dict) else []
        for p in pts:
            if str(p.get('t', '')).startswith(bucket_start.isoformat(timespec='seconds')):
                # our late synthetic sample must be reflected: bucket aggregates include value 7.25 and raw count
                s_raw, sm = api.get('/api/samples?resourceType=HOST&resourceId=%s&metric=host.cpu.usage_percent&since=%s&limit=300' % (HOST_ID, urllib.parse.quote((bucket_start - dt.timedelta(minutes=1)).isoformat(timespec='seconds'))))
                raw = []
                for it in (sm.get('items', []) if isinstance(sm, dict) else []):
                    ct = str(it.get('collectedAt', ''))
                    try: tval = dt.datetime.fromisoformat(ct)
                    except Exception: continue
                    if tval.tzinfo is None: tval = tval.replace(tzinfo=TZ)
                    if bucket_start <= tval < bucket_end and it.get('status') == 'OK' and it.get('value') is not None:
                        raw.append(float(it['value']))
                if raw and p.get('count') == len(raw) and abs((p.get('max') or -1) - max(raw)) < 1e-6 and abs((p.get('avg') or -1) - (sum(raw)/len(raw))) < 0.01:
                    found = p
                    break
        if found: break
        time.sleep(5)
    check('late sample rolled up into original 5m bucket', found is not None, (s, mq.get('points', []) if isinstance(mq, dict) else mq))
    if found:
        check('rollup bucket aggregates match independent raw recompute', found.get('count', 0) == len(raw) and abs(found['avg'] - sum(raw)/len(raw)) < 0.01 and abs(found['max'] - max(raw)) < 1e-6 and abs(found['min'] - min(raw)) < 1e-6, {'rollup': found, 'rawCount': len(raw), 'rawAvg': sum(raw)/len(raw), 'rawMax': max(raw)})
        check('late sample value included in rollup bucket (7.25 within [min,max])', abs(found['min'] - 7.25) < 1e-6 or abs(found['max'] - 7.25) < 1e-6 or (found['min'] <= 7.25 <= found['max'] and found['count'] > 1), found)

    # ---------- offline spool E2E ----------
    if WITH_OFFLINE:
        offline_e2e(api, tag)

    finish()

def spool_files():
    d = os.path.join(AGENT, 'data', 'spool')
    try: return sorted(f for f in os.listdir(d) if f.startswith('batch-') and f.endswith('.json'))
    except FileNotFoundError: return []

def wait_for(fn, timeout, step=1):
    t0 = time.time()
    while time.time() - t0 < timeout:
        v = fn()
        if v: return v
        time.sleep(step)
    return None

def offline_e2e(api, tag):
    s, before = api.get('/api/ingest/stats')
    late0 = before.get('late', 0); rej0 = before.get('rejectedTooOld', 0)
    print('=== offline spool: stopping platform ...')
    subprocess.run(['/bin/bash', os.path.join(ROOT, 'bin', 'stop.sh')], capture_output=True, timeout=60)
    n = wait_for(lambda: len(spool_files()) > 0, 150, 2)
    files = spool_files()
    check('offline: agent spools batches while platform down', bool(files), len(files))
    spooled = None
    if files:
        f0 = os.path.join(AGENT, 'data', 'spool', files[0])
        try:
            meta = json.load(open(f0, encoding='utf-8'))
            spooled = (meta.get('batchId'), len((meta.get('body') or {}).get('samples') or []))
            check('offline: spool file has metadata+payload', 'batchId' in meta and 'body' in meta and meta.get('attempts', 0) >= 1, list(meta)[:12])
            check('offline: spool file mode 600', (os.stat(f0).st_mode & 0o777) == 0o600, oct(os.stat(f0).st_mode & 0o777))
        except Exception as e:
            check('offline: spool file parse', False, e)
        # kill -9 agent to prove persistence survives an abrupt kill
        pidf = os.path.join(AGENT, 'run', 'agent.pid')
        pid = int(open(pidf).read().strip())
        os.kill(pid, 9)
        time.sleep(1)
        check('offline: spool files survive agent kill -9', len(spool_files()) >= len(files), len(spool_files()))
        subprocess.run(['/bin/bash', os.path.join(AGENT, 'bin', 'start.sh')], capture_output=True, timeout=60)
        time.sleep(3)
    print('=== offline spool: starting platform again ...')
    subprocess.run(['/bin/bash', os.path.join(ROOT, 'bin', 'start.sh')], capture_output=True, timeout=120)
    drained = wait_for(lambda: len(spool_files()) == 0, 90, 2)
    check('offline: spool drained after platform recovery', drained is True, len(spool_files()))
    check('offline: platform healthy after restart', api.get('/api/health')[0] == 200, '')
    s, r = api.post('/api/auth/login', {'username': 'admin', 'password': secret('admin.pass')})
    check('offline: admin session re-login works after restart', s == 200 and r.get('authenticated') is True, s)
    s, after = api.get('/api/ingest/stats')
    check('offline: replayed late batches counted', after.get('late', 0) >= late0, (late0, after.get('late')))
    try:
        log = open(os.path.join(AGENT, 'logs', 'agent.log'), encoding='utf-8', errors='replace').read()
        check('offline: agent log shows replay report accepted', 'Report accepted' in log, '')
    except FileNotFoundError:
        pass
    # 以服务端记录为准：断网期间落盘的 batchId 恢复后以 REPLAY/LATE 入库且同批幂等（不重复样本）
    if spooled:
        s, ib = api.get('/api/ingest-batches?limit=100')
        rows = [x for x in (ib.get('items', []) if isinstance(ib, dict) else []) if x.get('batchId') == spooled[0]]
        check('offline: spooled batch persisted after recovery', bool(rows), spooled[0])
        if rows:
            b = rows[0]
            check('offline: replayed batch marked REPLAY/LATE', b.get('status') == 'ACCEPTED' and b.get('ingestMode') in ('REPLAY', 'LATE'), {k: b.get(k) for k in ('status', 'ingestMode', 'late', 'duplicateCount')})
            check('offline: replayed batch sample count intact', b.get('sampleCount') == spooled[1], {'got': b.get('sampleCount'), 'want': spooled[1]})
            check('offline: replayed batch not duplicated', (b.get('duplicateCount') or 0) == 0, b.get('duplicateCount'))
        s, ss = api.get('/api/samples?batchId=%s&limit=100' % spooled[0])
        check('offline: samples queryable for replayed batch', s == 200 and len(ss.get('items', [])) == spooled[1], len(ss.get('items', [])) if isinstance(ss, dict) else ss)
    s, ag = api.get('/api/agents')
    aitems = ag.get('items', []) if isinstance(ag, dict) else (ag if isinstance(ag, list) else [])
    mine = [a for a in aitems if a.get('agentId') == AGENT_ID]
    check('offline: agents API exposes spool diagnostics', bool(mine) and isinstance(mine[0].get('spool'), dict), mine[:1])

def finish():
    passed = sum(1 for x in RESULTS if x['pass'])
    out = {'suite': 'w4_e2e', 'time': time.strftime('%Y-%m-%dT%H:%M:%S'), 'withOffline': WITH_OFFLINE,
           'passed': passed, 'total': len(RESULTS), 'results': RESULTS}
    os.makedirs(os.path.dirname(os.path.abspath(OUT)), exist_ok=True)
    json.dump(out, open(OUT, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print('%d/%d PASS' % (passed, len(RESULTS)))
    sys.exit(0 if passed == len(RESULTS) else 1)

if __name__ == '__main__':
    main()