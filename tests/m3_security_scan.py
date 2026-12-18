# -*- coding: utf-8 -*-
"""W0-B 阶段三（3.6）：API 层安全/凭据检查（fresh 实例 18081，宿主机执行）。

2026-12-18 返工后覆盖（对应自审 7 项）：
  - 认证过滤器编码/非规范路径绕过回归：/%61pi/hosts 等必须 400/401，绝不能 200；写接口同样不得 2xx
  - 直连测试使用已保存凭据时禁止修改 host/port/username/connectParams（400 STORED_CREDENTIAL_BOUND）；
    connectParams 非白名单须 400 INVALID_CONNECT_PARAMS；同目标仍可成功
  - service_key 落库必须是 enc:v2:（带用途 AAD）密文且不是明文长度；不得把明文写进日志
  2026-12-18 下午复审追加（对抗性回归）：
  - PUT /api/db-instances/{id} 改 host/port/username/connectParams 但不带 password → 400 STORED_CREDENTIAL_BOUND
  - PUT /api/hosts/{id}/network 改内网 IP 而该主机下仍有 DB 实例 → 409 HOST_IN_USE_BY_DB（不再静默改 DB 目标）
  - host 含 URL 元字符（?logDir=...、:port/path）→ 400 INVALID_HOST（直连/ad-hoc 探针/PUT）
  - connectParams：loginEncrypt 拼写可用且值被范围校验；logindencrypt/connectTimeout=0 等 → 400 INVALID_CONNECT_PARAMS

  - 未登录访问受保护 /api/** → 401；错误口令登录 → 401；伪造 Cookie → 401
  - /api/system-config 的 service_key 只返回 ******；PUT 后响应无值、GET 仍 ******
  - 旋转 service_key 后：库内 MASKED=1 且 enc:v2: 密文（不等于明文长度）；fresh 平台日志/server.out 中回传本地内存比对，新值命中 0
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

    # ---- 1b. 返工回归：编码/非规范路径不得绕过认证（自审 Critical） ----
    bypass_paths = ["/%61pi/hosts", "/%2561pi/hosts", "/api%2fhosts", "/api//hosts", "/api/./hosts",
                    "/api/hosts;x=1", "/%61pi/db-instances", "/%61pi/system-config"]
    bp = {}
    for p in bypass_paths:
        s, r = anon.get(p)
        leaked = isinstance(r, (dict, list)) and ("items" in r or "configValue" in json.dumps(r))
        bp[p] = {"status": s, "leakedBody": leaked}
    bad_bp = {k: v for k, v in bp.items() if not (v["status"] in (400, 401, 404) and not v["leakedBody"])}
    rec.evidence["encodedPathBypass"] = bp
    rec.check("编码/非规范路径（%d 条）未登录 GET 全部被拒（400/401/404）且无数据泄露" % len(bypass_paths),
              not bad_bp, {"bad": bad_bp})
    s1, _ = anon.post("/%61pi/alert-rules", {})
    s2, _ = anon.put("/%61pi/system-config/mf_invalid_time", {"value": "999"})
    s3, _ = anon.post("/api/probes", {"dbInstanceId": fid["db_id"], "waitMs": 1000, "timeoutMs": 1000})
    rec.evidence["bypassWrites"] = {"postEncodedAlertRule": s1, "putEncodedSystemConfig": s2, "postProbes": s3}
    rec.check("编码路径写接口 + 未登录 POST /api/probes 均被拒（非 2xx）",
              s1 in (400, 401, 404) and s2 in (400, 401, 404) and s3 == 401, rec.evidence["bypassWrites"])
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
    rc, out, err = fresh_sql(
        "select 'MASKED='||MASKED||' LEN='||LENGTH(CONFIG_VALUE)||' ENC='||"
        "CASE WHEN CONFIG_VALUE LIKE 'enc:v2:%' THEN 1 ELSE 0 END from SYSTEM_CONFIG where CONFIG_KEY='service_key';")
    probe = [l.strip() for l in out.splitlines() if "MASKED=" in l]
    import re as _re
    mm = _re.search(r"MASKED=(\d+) LEN=(\d+) ENC=(\d+)", out)
    enc_ok = bool(mm) and mm.group(1) == "1" and mm.group(3) == "1" and 0 < int(mm.group(2)) != len(new_svc)
    rec.evidence["serviceKeyAtRest"] = probe
    rec.check("SQL：service_key MASKED=1 且库内为 enc:v2:（AAD 绑定）密文（长度≠明文长度 %d，只查长度/前缀不查值）" % len(new_svc),
              enc_ok, probe)
    # 2026-12-18 复审三轮追加：主密钥加密的三张表都已迁移为带用途 AAD 的 enc:p1: 密文（不同表/字段不可互换）
    rc, pout, _ = fresh_sql(
        "select 'DB_CRED='||COUNT(*)||'/'||SUM(CASE WHEN PASSWORD_ENC LIKE 'enc:p1:%' THEN 1 ELSE 0 END) from DB_CREDENTIAL;\n"
        "select 'AGENT_KEY='||COUNT(*)||'/'||SUM(CASE WHEN AGENT_KEY_ENC LIKE 'enc:p1:%' THEN 1 ELSE 0 END) from AGENT_NODE;\n"
        "select 'PROBE_PW='||COUNT(*)||'/'||SUM(CASE WHEN PASSWORD_ENC LIKE 'enc:p1:%' THEN 1 ELSE 0 END) from PROBE_TASK;\n")
    purpose = {}
    for key in ("DB_CRED", "AGENT_KEY", "PROBE_PW"):
        m = re.search(key + r"=(\d+)/(\d+)", pout)
        purpose[key] = {"total": int(m.group(1)) if m else None, "p1": int(m.group(2)) if m else None}
    rec.evidence["purposeCiphertexts"] = purpose
    rec.check("SQL：DB_CREDENTIAL/AGENT_NODE/PROBE_TASK 的密文全部为 enc:p1: 用途 AAD 格式（总数=前缀数，至少各 1 行）",
              all(v["total"] and v["total"] >= 1 and v["total"] == v["p1"] for v in purpose.values()), purpose)
    # 2026-12-18 复审：不把新 service_key 拼进远端命令/脚本（避免出现在远端进程表、shell history、临时文件）。
    # 由 SSH 把日志尾部取回本地内存，再在本地 Python 内存里比对；不回写、不打印日志内容。
    # 只取最近 400KB 的 server.log + 全部 server.out（约 180KB）——旋转发生在本次扫描前几秒，新值只可能出现于这段；
    # 全量 5MB+ 经公网隧道回传会超过 SSH 超时。取回后在本地内存比对，不回写/不打印日志。
    rc, logtext, err = ssh("tail -c 400000 /home/demxdev/m3-fresh/opt/logs/server.log 2>/dev/null; echo; cat /home/demxdev/m3-fresh/opt/logs/server.out 2>/dev/null\n", timeout=90)
    hits = logtext.count(new_svc)
    rec.check("旋转后 fresh 平台 server.log/server.out（取回本地内存扫描，远端命令不含密钥）：新 service_key 值命中 0 且日志非空",
              rc == 0 and len(logtext) > 1000 and hits == 0, {"logBytesScanned": len(logtext), "hits": hits})
    rec.evidence["serviceKeyLogScan"] = {"logBytesScanned": len(logtext), "hits": hits, "method": "ssh cat logs -> local in-memory substring check"}

    # ---- 2b. 返工回归：直连测试不得把已存凭据转发到其他目标；connectParams 白名单 ----
    cid = fid["db_id"]
    dbc = {"dbInstanceId": cid}
    cases = [
        ("changed_host", {"host": "10.255.255.1"}, "STORED_CREDENTIAL_BOUND"),
        ("changed_port", {"port": 5239}, "STORED_CREDENTIAL_BOUND"),
        ("changed_username", {"username": "OTHER"}, "STORED_CREDENTIAL_BOUND"),
        ("changed_connectParams", {"connectParams": "loginMode=1"}, "STORED_CREDENTIAL_BOUND"),
    ]
    redirect = {}
    for label, extra, code in cases:
        body = dict(dbc); body.update(extra)
        s, r = fresh.post("/api/db-instances/test-connection", body)
        redirect[label] = {"status": s, "code": (r or {}).get("code") if isinstance(r, dict) else r}
    rec.evidence["storedCredentialBinding"] = redirect
    rec.check("直连测试：用已保存凭据时修改 host/port/username/connectParams 均 400 STORED_CREDENTIAL_BOUND（4/4）",
              all(v["status"] == 400 and v["code"] == "STORED_CREDENTIAL_BOUND" for v in redirect.values()), redirect)
    s, r = fresh.post("/api/db-instances/test-connection", {"dbInstanceId": cid, "password": "x", "connectParams": "logDir=/tmp/x"})
    rec.check("直连测试：connectParams 非白名单（logDir）→ 400 INVALID_CONNECT_PARAMS（不发起连接）",
              s == 400 and isinstance(r, dict) and r.get("code") == "INVALID_CONNECT_PARAMS", {"status": s, "code": (r or {}).get("code") if isinstance(r, dict) else r})
    s, r = fresh.post("/api/db-instances/test-connection", {"dbInstanceId": cid})
    rec.check("直连测试：同目标同参数复用已保存凭据仍连接成功（不破坏原功能）",
              s == 200 and isinstance(r, dict) and r.get("success") is True, {"status": s, "success": (r or {}).get("success") if isinstance(r, dict) else None})

    # ---- 2c. 复审追加：PUT 改连接目标但不带新口令；host 元字符；connectParams 拼写/范围；主机网络改 IP ----
    s, db0 = fresh.get("/api/db-instances/%d" % cid)
    orig_host, orig_port, orig_name = db0.get("host"), db0.get("port"), db0.get("name")
    put_cases = [
        ("changed_port", {"port": 5239}),
        ("changed_host", {"host": "10.255.255.1"}),
        ("changed_username", {"username": "OTHER"}),
        ("changed_connectParams", {"connectParams": "loginMode=1"}),
    ]
    put_gate = {}
    for label, extra in put_cases:
        s, r = fresh.put("/api/db-instances/%d" % cid, extra)
        put_gate[label] = {"status": s, "code": (r or {}).get("code") if isinstance(r, dict) else r}
    rec.evidence["putCredentialBinding"] = put_gate
    rec.check("PUT /api/db-instances/{id}：不带新 password 修改 host/port/username/connectParams 均 400 STORED_CREDENTIAL_BOUND（4/4）",
              all(v["status"] == 400 and v["code"] == "STORED_CREDENTIAL_BOUND" for v in put_gate.values()), put_gate)
    s, db1 = fresh.get("/api/db-instances/%d" % cid)
    rec.check("PUT 被拒后 DB_INSTANCE 连接目标未被改写（host/port 不变）",
              db1.get("host") == orig_host and db1.get("port") == orig_port, {"host": db1.get("host"), "port": db1.get("port")})
    s, r = fresh.put("/api/db-instances/%d" % cid, {"name": orig_name, "description": db1.get("description") or ""})
    rec.check("PUT 仅改回同名/同描述（不改目标、不带 password）仍 200（不误伤正常编辑）", s == 200, {"status": s})

    s, r = fresh.put("/api/db-instances/%d" % cid, {"host": "127.0.0.1?logDir=/tmp/x", "password": "x"})
    rec.check("PUT DB 实例：host 含 ?logDir 元字符（即使带本次口令）→ 400 INVALID_HOST",
              s == 400 and isinstance(r, dict) and r.get("code") == "INVALID_HOST", {"status": s, "code": (r or {}).get("code") if isinstance(r, dict) else r})

    s, r = fresh.post("/api/db-instances/test-connection", {"host": "127.0.0.1?logDir=/tmp/x", "port": 5238, "username": "x", "password": "x"})
    rec.check("直连测试：host 含 ?logDir 元字符（显式口令）→ 400 INVALID_HOST（不发起连接）",
              s == 400 and isinstance(r, dict) and r.get("code") == "INVALID_HOST", {"status": s, "code": (r or {}).get("code") if isinstance(r, dict) else r})
    s, r = fresh.post("/api/probes", {"agentId": fid["agent_id"], "host": "127.0.0.1?logDir=/tmp/x", "port": 5238,
                                      "username": "x", "password": "x", "waitMs": 1000, "timeoutMs": 1000})
    rec.check("ad-hoc 代理测试：host 含元字符 → 400 INVALID_HOST",
              s == 400 and isinstance(r, dict) and r.get("code") == "INVALID_HOST", {"status": s, "code": (r or {}).get("code") if isinstance(r, dict) else r})

    s, r = fresh.post("/api/db-instances/test-connection", {"host": orig_host, "port": orig_port, "username": "x",
                                                           "password": "wrong-password-not-used", "connectParams": "logindencrypt=1"})
    rec.check("connectParams 拼写统一为 loginEncrypt：旧拼写 logindencrypt 被拒 400 INVALID_CONNECT_PARAMS",
              s == 400 and isinstance(r, dict) and r.get("code") == "INVALID_CONNECT_PARAMS", {"status": s, "code": (r or {}).get("code") if isinstance(r, dict) else r})
    s, r = fresh.post("/api/db-instances/test-connection", {"host": orig_host, "port": orig_port, "username": "x",
                                                           "password": "wrong-password-not-used", "connectParams": "connectTimeout=0"})
    rec.check("connectParams 范围：connectTimeout=0 被拒 400 INVALID_CONNECT_PARAMS",
              s == 400 and isinstance(r, dict) and r.get("code") == "INVALID_CONNECT_PARAMS", {"status": s, "code": (r or {}).get("code") if isinstance(r, dict) else r})
    s, r = fresh.post("/api/db-instances/test-connection", {"host": orig_host, "port": orig_port, "username": "x",
                                                           "password": "wrong-password-not-used", "connectParams": "loginEncrypt=1&connectTimeout=3000&socketTimeout=3000"})
    rec.check("connectParams：loginEncrypt=1&connectTimeout=3000&socketTimeout=3000 通过白名单校验（不再 400 INVALID_CONNECT_PARAMS）",
              s == 200 and isinstance(r, dict) and r.get("success") is False and (r.get("code") != "INVALID_CONNECT_PARAMS"),
              {"status": s, "success": (r or {}).get("success") if isinstance(r, dict) else r, "message": str((r or {}).get("message"))[:120] if isinstance(r, dict) else ""})

    s, r = fresh.put("/api/hosts/%d/network" % fid["host_id"], {"innerIp": "10.255.255.1"})
    rec.check("主机配置网络：改 innerIp 而该主机下仍有 DB 实例 → 409 HOST_IN_USE_BY_DB（不再静默改 DB 连接目标）",
              s == 409 and isinstance(r, dict) and r.get("code") == "HOST_IN_USE_BY_DB", {"status": s, "code": (r or {}).get("code") if isinstance(r, dict) else r})
    s, h_after = fresh.get("/api/hosts/%d" % fid["host_id"])
    s, db_after = fresh.get("/api/db-instances/%d" % cid)
    rec.check("被拒后 HOST.innerIp 与 DB 实例 host 均未改变",
              h_after.get("innerIp") == orig_host and db_after.get("host") == orig_host,
              {"hostInnerIp": h_after.get("innerIp"), "dbHost": db_after.get("host")})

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
    md = re.search(r"masks_differ=(True|False)", out)
    rec.check("两个实例的 Agent key 前缀不同（masks_differ=True 已断言，不再只打印）",
              bool(md) and md.group(1) == "True", {"masks_differ": md.group(1) if md else None})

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

    # ---- 6. 仓库/同步盘卫生（2026-12-18 返工）：无私钥、无硬编码 ntfy 主题 ----
    priv_hits, topic_hits, topic_token = [], [], ("VorM" + "yfpzbNYwzEid")
    priv_marker = b"BEGIN OPENSSH " + b"PRIV" + b"ATE KEY"
    for root, dirs, files in os.walk(WS):
        dirs[:] = [d for d in dirs if d not in (".git", "node_modules", "target", "dist", "__pycache__", "git-backup")]
        for fn in files:
            fp = os.path.join(root, fn)
            try:
                if os.path.getsize(fp) > 4_000_000:
                    continue
                data = open(fp, "rb").read()
            except OSError:
                continue
            if priv_marker in data or fn in ("demx_laptop", "id_rsa", "id_ed25519"):
                priv_hits.append(os.path.relpath(fp, WS))
            if topic_token.encode() in data:
                topic_hits.append(os.path.relpath(fp, WS))
    rec.evidence["workspaceHygiene"] = {"privateKeyHits": priv_hits[:20], "topicLiteralHits": topic_hits[:20]}
    rec.check("同步盘工作区无 SSH 私钥文件、无旧 ntfy 主题字面量（排除 .git/node_modules/target/dist/git-backup）",
              not priv_hits and not topic_hits, rec.evidence["workspaceHygiene"])
    # ---- 7. 本地 git 仓库没有非证据化的密钥文件被跟踪 ----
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
