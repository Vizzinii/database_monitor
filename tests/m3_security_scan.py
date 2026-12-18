# -*- coding: utf-8 -*-
"""W0-B 阶段三（3.6）：API 层安全/凭据检查（fresh 实例 18081，宿主机执行）。

  - 未登录访问受保护 /api/** → 401；错误口令登录 → 401；伪造 Cookie → 401
  - /api/system-config 的 service_key 只返回 ******；PUT 后响应无值、GET 仍 ******
  - 旋转 service_key 后：库内 MASKED=1 且长度=新值长度；fresh 平台日志/server.out 中新值命中 0
  - 各 API 响应无 passwordEnc/agentKeyEnc/masterKey 等敏感字段
  - 跨实例交叉鉴权：fresh Agent 的身份到 main 平台 / main Agent 身份到 fresh 平台 → 401（互不通用），
    各自匹配 → 200；两个实例 agentKeyMasked 不同
  - 本地（宿主机）仓库/证据/文档明文扫描：真实口令/密钥命中 0
用法：python tests/m3_security_scan.py
"""
import glob
import json
import os
import re
import sys
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from m3_common import Api, Recorder, REPO, WS, admin_pw, fresh_sql, ids, out_dir, ssh  # noqa: E402

OUT_DIR = out_dir()
rec = Recorder(os.path.join(OUT_DIR, "security_scan_result.json"), "W0-B M3 零依赖与安全扫描（API/凭据/交叉鉴权）")
fresh = Api()


def main():
    rec.save()
    ok, r = fresh.login()
    rec.check("fresh 管理员登录成功", ok, r)
    fid = ids(fresh)

    # ---- 1. 未登录 / 错误凭据 / 伪造 Cookie ----
    anon = Api()
    protected = ["/api/hosts", "/api/hosts/%d" % fid["host_id"], "/api/agents", "/api/db-instances", "/api/db-instances/%d" % fid["db_id"],
                 "/api/samples", "/api/collect-health", "/api/ingest-batches", "/api/dashboard", "/api/alert-rules",
                 "/api/alert-events", "/api/system-config", "/api/metric-catalog", "/api/collect-config?scopeType=DB&scopeId=%d" % fid["db_id"],
                 "/api/db-instances/%d/overview" % fid["db_id"]]
    codes = {}
    for p in protected:
        s, _ = anon.get(p)
        codes[p] = s
    bad = {k: v for k, v in codes.items() if v != 401}
    rec.check("未登录访问 %d 个受保护 /api/** 端点全部 401" % len(protected), not bad, {"non401": bad})
    s, r = anon.post("/api/auth/login", {"username": "admin", "password": "wrong-password"})
    rec.check("错误口令登录 → 401 BAD_CREDENTIALS", s == 401 and isinstance(r, dict) and r.get("code") == "BAD_CREDENTIALS", {"status": s})
    s, r = anon.post("/api/auth/login", {"username": "root", "password": admin_pw()})
    rec.check("不存在的账号（非 admin）→ 401", s == 401, {"status": s})
    s, r = anon.put("/api/system-config/service_key", {"value": "x" * 12})
    rec.check("未登录 PUT 写操作 → 401（不能改配置）", s == 401, {"status": s})
    # 伪造 Cookie
    import urllib.request
    req = urllib.request.Request(fresh.base + "/api/hosts", headers={"Cookie": "DEMX_SESSION=forged-cookie-value-1234567890"})
    try:
        urllib.request.urlopen(req, timeout=10)
        forged_status = 200
    except urllib.error.HTTPError as e:
        forged_status = e.code
    rec.check("伪造 DEMX_SESSION Cookie → 401", forged_status == 401, {"status": forged_status})

    # ---- 2. service_key 旋转：掩码/不回显/日志无明文 ----
    s, sc = fresh.get("/api/system-config")
    svc = next(c for c in sc["items"] if c["configKey"] == "service_key")
    rec.check("GET /api/system-config：service_key configValue/defaultValue 均为 ******、masked=true",
              svc["configValue"] == "******" and svc.get("defaultValue") == "******" and svc.get("masked") is True, svc)
    new_svc = "M3SvcKey" + uuid.uuid4().hex[:24]
    s, pr = fresh.put("/api/system-config/service_key", {"value": new_svc})
    rec.check("PUT service_key：200，响应 {configKey,masked:true,saved:true,updatedAt}，不含 configValue/新值",
              s == 200 and pr.get("masked") is True and pr.get("saved") is True and new_svc not in json.dumps(pr) and "configValue" not in pr, pr)
    s, sc2 = fresh.get("/api/system-config")
    svc2 = next(c for c in sc2["items"] if c["configKey"] == "service_key")
    rec.check("PUT 后 GET：service_key 仍为 ******，响应不含新值", svc2["configValue"] == "******" and new_svc not in json.dumps(sc2), svc2["configValue"])
    rc, out, err = fresh_sql("select 'MASKED='||MASKED||' LEN='||LENGTH(CONFIG_VALUE) from SYSTEM_CONFIG where CONFIG_KEY='service_key';")
    rec.check("SQL：库内 service_key MASKED=1 且长度=新值长度（%d），只查长度不查值" % len(new_svc),
              ("MASKED=1 LEN=%d" % len(new_svc)) in out, [l.strip() for l in out.splitlines() if "MASKED=" in l])
    rc, out, err = ssh("grep -c -F '%s' /home/demxdev/m3-fresh/opt/logs/server.log /home/demxdev/m3-fresh/opt/logs/server.out 2>/dev/null || true\n" % new_svc)
    counts = [l.strip() for l in out.splitlines() if ":" in l]
    rec.check("旋转后查 fresh 平台 server.log/server.out：新 service_key 值命中 0", len(counts) >= 1 and all(l.endswith(":0") for l in counts), counts)
    rec.evidence["serviceKeyLogScan"] = counts

    # ---- 3. 响应敏感字段扫描 ----
    def walk_keys(obj, out_keys):
        if isinstance(obj, dict):
            for k, v in obj.items():
                out_keys.add(k)
                walk_keys(v, out_keys)
        elif isinstance(obj, list):
            for x in obj:
                walk_keys(x, out_keys)
    all_keys = set()
    for p in ["/api/agents", "/api/hosts", "/api/hosts/%d" % fid["host_id"], "/api/db-instances", "/api/db-instances/%d" % fid["db_id"],
              "/api/db-instances/%d/overview" % fid["db_id"], "/api/system-config", "/api/samples?limit=5"]:
        s, body = fresh.get(p)
        walk_keys(body, all_keys)
    sensitive = [k for k in all_keys if k.lower() in ("password", "passwordenc", "passwordcipher", "agentkeyenc", "agentkeyhash", "masterkey", "enrollkey", "plainpassword")]
    rec.check("7 个 API 响应字段级扫描：无明文 password/passwordEnc/passwordCipher/agentKeyEnc/agentKeyHash/masterKey/enrollKey",
              len(sensitive) == 0, {"sensitiveKeys": sensitive, "keysScanned": len(all_keys)})
    s, ag = fresh.get("/api/agents")
    a0 = (ag.get("items") or [{}])[0]
    rec.check("Agent 列表只返回 agentKeyMasked（形如 xxxx****xxxx）", "****" in (a0.get("agentKeyMasked") or ""), a0.get("agentKeyMasked"))
    s, db = fresh.get("/api/db-instances/%d" % fid["db_id"])
    rec.check("数据库实例只返回 username/hasPassword=true，无 password 字段", db.get("hasPassword") is True and db.get("username") == "SYSDBA" and "password" not in json.dumps(db).lower().replace("haspassword", ""))

    # ---- 4. 跨实例交叉鉴权（密钥一致/不一致两条路径） ----
    script = r'''
set -e
python3 - <<'PYEOF'
import json, urllib.request, urllib.error
def props(p):
    d = {}
    for line in open(p, encoding="utf-8"):
        s = line.strip()
        if s and not s.startswith("#") and "=" in s:
            k, v = s.split("=", 1); d[k.strip()] = v.strip()
    return d
fm = props("/home/demxdev/demx-agent/conf/agent.properties")
fs = props("/home/demxdev/m3-fresh/agent/conf/agent.properties")
print("masks_differ=" + str((fm.get("agent.key","")[:8] != fs.get("agent.key","")[:8])))
def state(p):
    d = {}
    for line in open(p, encoding="utf-8"):
        s = line.strip()
        if s and not s.startswith("#") and "=" in s:
            k, v = s.split("=", 1); d[k.strip()] = v.strip()
    return d
main_id = state("/home/demxdev/demx-agent/data/state.properties").get("agent.id")
fresh_id = state("/home/demxdev/m3-fresh/agent/data/state.properties").get("agent.id")
def hb(base, aid, key):
    r = urllib.request.Request(base + "/agent/heartbeat", data=b'{"status":"RUNNING"}', method="POST",
        headers={"Content-Type":"application/json", "X-Agent-Id": aid, "X-Agent-Key": key})
    try:
        p = urllib.request.urlopen(r, timeout=15); return p.status
    except urllib.error.HTTPError as e:
        return e.code
out = {
 "fresh_own_key_on_fresh": hb("http://127.0.0.1:18081", fresh_id, fs["agent.key"]),
 "fresh_key_on_main": hb("http://127.0.0.1:18080", fresh_id, fs["agent.key"]),
 "main_id_main_key_on_fresh": hb("http://127.0.0.1:18081", main_id, fm["agent.key"]),
 "main_own_key_on_main": hb("http://127.0.0.1:18080", main_id, fm["agent.key"]),
}
print("CROSS=" + json.dumps(out))
PYEOF
'''
    rc, out, err = ssh(script, timeout=90)
    m = re.search(r"CROSS=(\{.*\})", out)
    cross = json.loads(m.group(1)) if m else {}
    rec.evidence["crossAuth"] = cross
    rec.check("交叉鉴权：fresh 自己的 agentId+key → 18081 200；同一身份到 main(18080) → 401",
              cross.get("fresh_own_key_on_fresh") == 200 and cross.get("fresh_key_on_main") == 401, cross)
    rec.check("交叉鉴权：main 的 agentId+key → main 200；到 fresh(18081) → 401（实例间密钥互不通用）",
              cross.get("main_own_key_on_main") == 200 and cross.get("main_id_main_key_on_fresh") == 401, cross)

    # ---- 5. 本地（宿主机）仓库/证据/文档明文扫描 ----
    secrets = []
    lab = os.path.join(os.path.expanduser("~"), ".dem-lab")
    for name in ("demx-admin.pass", "m3-admin.pass"):
        p = os.path.join(lab, name)
        if os.path.exists(p):
            secrets.append(("local." + name, open(p, encoding="ascii").read().strip()))
    cred = os.path.join(lab, "lab-credentials.md")
    if os.path.exists(cred):
        txt = open(cred, encoding="utf-8").read()
        mm = re.search(r"EXAMDB SYSDBA：([^\s（(]+)", txt)
        if mm:
            secrets.append(("examdb.password", mm.group(1)))
        mm = re.search(r"登录：admin / ([^\s（(]+)", txt)
        if mm:
            secrets.append(("main.admin.pass(from notes)", mm.group(1)))
    secrets = [(k, v) for k, v in secrets if v and len(v) >= 8]
    paths = [os.path.join(REPO, d) for d in ("evidence", "docs", "apps", "agents", "deploy", "scripts", "tests", "README.md")]
    hits = {}
    scanned = 0
    for p in paths:
        if os.path.isfile(p):
            files = [p]
        else:
            files = []
            for root, dirs, fs in os.walk(p):
                dirs[:] = [d for d in dirs if d not in ("node_modules", "target", "dist", ".git")]
                files += [os.path.join(root, f) for f in fs]
        for fp in files:
            try:
                if os.path.getsize(fp) > 12_000_000:
                    continue
                data = open(fp, "rb").read()
            except OSError:
                continue
            scanned += 1
            for name, val in secrets:
                if val.encode("utf-8") in data:
                    hits[name] = hits.get(name, 0) + 1
    rec.evidence["localSecretScan"] = {"patterns": len(secrets), "filesScanned": scanned, "hits": hits or "NONE"}
    rec.check("本地仓库/证据/文档扫描（%d 个真实口令模式 × %d 个文件）：命中 0" % (len(secrets), scanned),
              not hits and scanned > 100, {"hits": hits or "NONE", "filesScanned": scanned})

    # ---- 6. 本地 git 仓库没有非证据化的密钥文件被跟踪 ----
    rec.evidence["note"] = "端口/官方进程/Agent 监听/权限/jar 内容/SBOM/VM 侧明文扫描见 evidence/M3/scan_vm.txt 与 SBOM 清单"
    ok = rec.save()
    return 0 if ok else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:
        import traceback
        traceback.print_exc()
        rec.save()
        sys.exit(3)
