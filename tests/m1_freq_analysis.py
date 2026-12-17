#!/usr/bin/env python3
"""M1 配置频率变更分析：基于持久化样本证明 60s→30s 生效（同一 db.stat 指标 + 未改族保持 60s）。

用法：python3 m1_freq_analysis.py <base> <db_id> <change_at_iso> <out_json>
"""
import json
import re
import sys
import urllib.request
from datetime import datetime, timedelta, timezone

_ISO = re.compile(r"^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:\d{2})?$")


def iso(text):
    """Parse ISO-8601 with arbitrary fractional seconds (Python 3.7 compatible)."""
    m = _ISO.match(text.strip())
    if not m:
        raise ValueError("bad iso: " + text)
    base, frac, tz = m.group(1), m.group(2), m.group(3)
    if frac:
        frac = (frac + "000000")[:6]
        base = base + "." + frac
    dt = datetime.strptime(base, "%Y-%m-%dT%H:%M:%S.%f" if frac else "%Y-%m-%dT%H:%M:%S")
    if tz == "Z":
        return dt.replace(tzinfo=timezone.utc)
    if tz:
        sign = 1 if tz[0] == "+" else -1
        hh, mm = int(tz[1:3]), int(tz[4:6])
        return dt.replace(tzinfo=timezone(sign * timedelta(minutes=hh * 60 + mm)))
    return dt

BASE = sys.argv[1]
DB_ID = int(sys.argv[2])
CHANGE_AT = sys.argv[3]
OUT = sys.argv[4]
results = []


def check(name, cond, detail=""):
    results.append({"name": name, "pass": bool(cond), "detail": str(detail)[:1200]})
    print(("PASS " if cond else "FAIL ") + name + (" :: " + str(detail)[:400] if detail else ""))


def get(path):
    return json.load(urllib.request.urlopen(BASE + path, timeout=30))


def times_of(metric):
    r = get("/api/samples?resourceType=DB&resourceId=%d&metric=%s&status=OK&limit=1000" % (DB_ID, metric))
    return sorted(s["collectedAt"] for s in r["items"])


def gaps(times):
    out = []
    for i in range(1, len(times)):
        a = iso(times[i - 1])
        b = iso(times[i])
        out.append((times[i - 1], times[i], round((b - a).total_seconds(), 2)))
    return out


def main():
    change = iso(CHANGE_AT)
    # db.stat metric: db.sessions.total (first sample after DB add)
    ts = times_of("db.sessions.total")
    g = gaps(ts)
    before = [(a, b, d) for (a, b, d) in g if iso(b) <= change]
    after = [(a, b, d) for (a, b, d) in g if iso(a) >= change]
    check("db.stat before change (configVersion 3, gather_db_stat_freq=60): gap ~60s observed",
          len(before) >= 1 and any(55 <= d <= 65 for _, _, d in before),
          "before gaps=%s" % [d for _, _, d in before])
    check("db.stat after change (configVersion 4, gather_db_stat_freq=30): >=4 gaps ~30s observed",
          len([1 for _, _, d in after if 25 <= d <= 35]) >= 4,
          "after gap count=%d sample=%s" % (len(after), [d for _, _, d in after][:8]))
    check("db.stat after-change gaps all in 27-34s (steady 30s cadence)",
          len(after) >= 4 and all(27 <= d <= 34 for _, _, d in after),
          "after gaps=%s" % [d for _, _, d in after][:12])
    # unchanged family db.arch (60s) keeps 60s cadence throughout
    ts2 = times_of("db.archived_log.count")
    g2 = gaps(ts2)
    after2 = [d for (a, b, d) in g2 if iso(a) >= change]
    check("unchanged family db.arch stays at ~60s after the change (frequency is per-family/config, not global)",
          len(after2) >= 2 and all(55 <= d <= 65 for d in after2), "after gaps=%s" % after2[:8])
    # ingestion batch config versions: agent picks up v4 on next heartbeat (<= heartbeatInterval 15s)
    batches = get("/api/ingest-batches?limit=500")["items"]
    accepted = sorted([b for b in batches if b["status"] == "ACCEPTED"], key=lambda b: b["receivedAt"])
    cv_before = sorted(set(b["configVersion"] for b in accepted if iso(b["receivedAt"]) <= change))
    cv4 = [b for b in accepted if b.get("configVersion") >= 4]
    first4 = cv4[0] if cv4 else None
    lag = (iso(first4["receivedAt"]) - change).total_seconds() if first4 else None
    check("INGEST_BATCH configVersion changes to 4 after the change point, picked up within 1 heartbeat+report cycle",
          first4 is not None and 0 <= lag <= 40 and all(b.get("configVersion", 0) >= 4 for b in accepted if iso(b["receivedAt"]) >= iso(first4["receivedAt"])),
          "before=%s firstV4At=%s lagSec=%s allAfterV4=%s" % (
              cv_before, first4["receivedAt"] if first4 else None, lag,
              all(b.get("configVersion", 0) >= 4 for b in accepted if first4 and iso(b["receivedAt"]) >= iso(first4["receivedAt"]))))
    cfg = get("/api/collect-config?scopeType=DB&scopeId=%d" % DB_ID)
    row = [x for x in cfg["items"] if x["configKey"] == "gather_db_stat_freq"]
    check("COLLECT_CONFIG persisted gather_db_stat_freq=30 with configVersion=4",
          bool(row) and row[0]["configValue"] == 30 and row[0]["configVersion"] == 4,
          "row=%s currentConfigVersion=%s" % (row, cfg.get("configVersion")))
    summary = {"changeAt": CHANGE_AT, "statTimes": ts,
               "statGapsBefore": [d for _, _, d in before], "statGapsAfter": [d for _, _, d in after],
               "archGapsAfter": after2, "config": cfg,
               "batchConfigVersionBefore": cv_before,
               "firstBatchConfigVersion4At": first4["receivedAt"] if first4 else None,
               "pickupLagSec": lag}
    passed = sum(1 for r in results if r["pass"])
    with open(OUT, "w") as f:
        json.dump({"total": len(results), "passed": passed, "failed": len(results) - passed,
                   "results": results, "summary": summary}, f, ensure_ascii=False, indent=2)
    print("SUMMARY[freq-analysis]: %d/%d passed" % (passed, len(results)))
    sys.exit(0 if passed == len(results) else 1)


if __name__ == "__main__":
    main()
