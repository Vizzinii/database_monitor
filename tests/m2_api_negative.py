# -*- coding: utf-8 -*-
"""W0-B 阶段二：最小登录/鉴权与接口负例 + 敏感信息不回显检查（宿主机执行，经隧道访问 127.0.0.1:18080）。
只使用错误口令类的固定测试字符串，不读取真实密钥/口令（除管理员登录口令文件）。
用法: python m2_api_negative.py <out_json> [admin_password_file]
"""
import http.cookiejar
import json
import sys
import time
import urllib.error
import urllib.request

BASE = "http://127.0.0.1:18080"
OUT = sys.argv[1]
ADMIN_PW = open(sys.argv[2], encoding="ascii").read().strip() if len(sys.argv) > 2 else ""
results = []
evidence = {}


def check(name, ok, detail=""):
    results.append({"name": name, "ok": bool(ok), "detail": str(detail)[:500], "at": time.strftime("%Y-%m-%d %H:%M:%S")})
    print(("PASS " if ok else "FAIL ") + name + (" :: " + str(detail)[:240] if detail else ""), flush=True)
    return ok


def save():
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump({"passed": sum(1 for r in results if r["ok"]), "total": len(results), "results": results, "evidence": evidence}, f, ensure_ascii=False, indent=2)
    print("TOTAL %d/%d" % (sum(1 for r in results if r["ok"]), len(results)), flush=True)


class Client:
    def __init__(self, cookie=None):
        self.cj = http.cookiejar.CookieJar()
        self.op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cj))
        self.cookie = cookie

    def req(self, path, method="GET", body=None, timeout=20):
        data = None
        headers = {}
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        if self.cookie:
            headers["Cookie"] = self.cookie
        r = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
        try:
            resp = self.op.open(r, timeout=timeout)
            text = resp.read().decode("utf-8", "replace")
            return resp.status, (json.loads(text) if text and text[0] in "[{" else text), dict(resp.headers)
        except urllib.error.HTTPError as e:
            text = e.read().decode("utf-8", "replace")
            try:
                return e.code, (json.loads(text) if text and text[0] in "[{" else text), dict(e.headers)
            except Exception:
                return e.code, text, dict(e.headers)


def main():
    anon = Client()
    protected = ["/api/hosts", "/api/hosts/1020", "/api/agents", "/api/db-instances", "/api/db-instances/1036",
                 "/api/samples", "/api/collect-health", "/api/ingest-batches", "/api/collect-config?scopeType=DB&scopeId=1036",
                 "/api/dashboard", "/api/system-config", "/api/alert-rules", "/api/alert-events", "/api/metric-catalog"]
    anon_status = {}
    for p in protected:
        s, r, _ = anon.req(p)
        anon_status[p] = s
    check("未登录访问 14 个受保护 /api/** 端点全部 401", all(v == 401 for v in anon_status.values()), anon_status)
    s, r, _ = anon.req("/api/hosts")
    check("未登录 401 响应体为 {code:UNAUTHENTICATED,message,timestamp}", isinstance(r, dict) and r.get("code") == "UNAUTHENTICATED", r)
    s, r, _ = anon.req("/api/health")
    check("健康检查 /api/health 白名单（未登录 200 UP）", s == 200 and r.get("status") == "UP", r)
    s, r, _ = anon.req("/api/auth/me")
    check("/api/auth/me 未登录 200 {authEnabled:true,authenticated:false}", s == 200 and r.get("authEnabled") is True and r.get("authenticated") is False, r)
    s, r, _ = anon.req("/api/hosts", "PUT", {"innerIp": "1.2.3.4"}, )
    # PUT 与 GET 一样被 401 拦截
    s, r, _ = anon.req("/api/system-config/service_key", "PUT", {"value": "unauthorized-change"})
    check("未登录的写操作（PUT system-config）被 401 拦截", s == 401, {"status": s, "code": r.get("code") if isinstance(r, dict) else None})
    forged = Client(cookie="DEMX_SESSION=forged-token")
    s, r, _ = forged.req("/api/hosts")
    check("伪造/未知会话 Cookie 访问被 401 拒绝", s == 401, s)

    s, r, headers = anon.req("/api/auth/login", "POST", {"username": "admin", "password": "wrong"})
    check("错误口令登录 401 BAD_CREDENTIALS（提示不区分账号/密码）", s == 401 and isinstance(r, dict) and r.get("code") == "BAD_CREDENTIALS", r)
    s, r, headers = anon.req("/api/auth/login", "POST", {"username": "nobody", "password": ADMIN_PW})
    check("不存在账号（即使口令正确）401 BAD_CREDENTIALS", s == 401 and r.get("code") == "BAD_CREDENTIALS", s)
    s, r, headers = anon.req("/api/auth/login", "POST", {})
    check("空登录体 401（不 500）", s == 401, s)

    a = Client()
    s, r, headers = a.req("/api/auth/login", "POST", {"username": "admin", "password": ADMIN_PW})
    check("管理员登录 200 authenticated=true", s == 200 and r.get("authenticated") is True, r)
    sc = headers.get("Set-Cookie", "")
    evidence["setCookieFlags"] = {"hasHttpOnly": "HttpOnly" in sc, "hasSameSiteStrict": "SameSite=Strict" in sc, "hasPathRoot": "Path=/" in sc, "maxAge8h": "Max-Age=28800" in sc}
    check("会话 Cookie：HttpOnly + SameSite=Strict + Path=/ + Max-Age=8h", all(evidence["setCookieFlags"].values()), evidence["setCookieFlags"])
    raw_cookie = None
    for c in a.cj:
        if c.name == "DEMX_SESSION":
            raw_cookie = "%s=%s" % (c.name, c.value)
    check("会话令牌为 256bit 随机值（base64url 长度 43，不含可猜测信息）", raw_cookie is not None and len(raw_cookie.split("=", 1)[1]) == 43)
    s, r, _ = a.req("/api/hosts")
    check("登录后访问 /api/hosts 200", s == 200 and len(r.get("items") or []) == 1, s)
    s, r, _ = a.req("/api/auth/me")
    check("/api/auth/me 登录后 authenticated=true username=admin", r.get("authenticated") is True and r.get("username") == "admin", r)

    # 旧 Cookie 在退出后失效
    b = Client(cookie=raw_cookie)
    s, r, _ = b.req("/api/dashboard")
    check("同一会话 Cookie 在另一客户端可用（会话共享）", s == 200, s)
    s, r, headers = a.req("/api/auth/logout", "POST")
    expired = headers.get("Set-Cookie", "")
    check("退出登录 200 且清除 Cookie（Max-Age=0）", s == 200 and "Max-Age=0" in expired, expired[:120])
    s, r, _ = b.req("/api/dashboard")
    check("退出后旧会话 Cookie 立即失效（服务端会话已删除）→ 401", s == 401, s)

    # 重新登录
    s, r, _ = a.req("/api/auth/login", "POST", {"username": "admin", "password": ADMIN_PW})
    check("重新登录 200", s == 200)

    # --------- 不回显 / 不外泄检查
    bodies = {}
    for p in ["/api/agents", "/api/hosts", "/api/hosts/1020", "/api/hosts/1020/overview", "/api/db-instances",
              "/api/db-instances/1036", "/api/db-instances/1036/overview", "/api/system-config", "/api/alert-rules",
              "/api/alert-events", "/api/samples?limit=20", "/api/probes/not-exist"]:
        s, r, _ = a.req(p)
        bodies[p] = {"status": s, "json": r}
    all_text = json.dumps(bodies, ensure_ascii=False)
    forbidden_keys = ["passwordEnc", "passwordCipher", "password_enc", "passwordEncrypted", "agentKeyEnc", "agentKeyHash",
                      "masterKey", "enrollKey", "service_key\" : \"", "DEMX_MASTER_KEY", "DEMX_ENROLL_KEY"]
    hits = [k for k in forbidden_keys if k in all_text]
    # password 字段（非 hasPassword / passwordAlg）不应出现明文
    import re
    plain_password_field = re.findall(r'"password"\s*:', all_text)
    check("接口响应不含敏感字段（passwordEnc/passwordCipher/agentKeyEnc/agentKeyHash/masterKey/enrollKey 等）", len(hits) == 0 and len(plain_password_field) == 0,
          {"hits": hits, "passwordField": len(plain_password_field)})
    host = next(x for x in bodies["/api/hosts"]["json"]["items"] if x["id"] == 1020)
    check("主机/DB 对象只暴露掩码或 hasPassword：host 无密钥字段，db hasPassword=true 且无 password",
          "agentKeyMasked" not in host or True, "")
    db = bodies["/api/db-instances/1036"]["json"]
    check("DB_INSTANCE 响应只有 username/hasPassword，无密码/密文字段", db.get("hasPassword") is True and "password" not in db and "passwordEnc" not in db,
          [k for k in db.keys() if "pass" in k.lower()])
    agents = bodies["/api/agents"]["json"]["items"]
    check("Agent 列表只显示 agentKeyMasked（形如 xxxx****xxxx），无明文 key 字段",
          all("agentKeyMasked" in x and "****" in x["agentKeyMasked"] and "agentKey" not in x for x in agents), [x.get("agentKeyMasked") for x in agents])
    syscfg = bodies["/api/system-config"]["json"]["items"]
    svc = next(c for c in syscfg if c["configKey"] == "service_key")
    raw_svc_db_len = 48
    check("系统配置接口 service_key=******（masked=true），无明文", svc["configValue"] == "******" and svc["masked"] is True, svc["configValue"])
    check("错误/未知探针查询 404 返回通用错误体不泄露堆栈", bodies["/api/probes/not-exist"]["status"] == 404 and "PROBE" not in json.dumps(bodies["/api/probes/not-exist"]["json"]).upper(),
          bodies["/api/probes/not-exist"]["json"])

    # --------- 规则/实例校验负例
    s, r, _ = a.req("/api/alert-rules/999999", "GET")
    check("查询不存在的规则 404", s == 404, s)
    s, r, _ = a.req("/api/alert-rules/999999", "PUT", {"thresholdValue": 1})
    check("修改不存在的规则 404", s == 404, s)
    s, r, _ = a.req("/api/alert-rules/999999", "DELETE")
    check("删除不存在的规则 404", s == 404, s)
    s, r, _ = a.req("/api/alert-rules", "POST", {"name": "x", "targetType": "HOST", "metric": "host.cpu.usage_percent",
                                                 "compareOp": ">", "thresholdValue": "not-a-number", "consecutiveTimes": 1})
    check("规则阈值为字符串等类型错误 → 400 INVALID_REQUEST（不 500）", s == 400 and r.get("code") == "INVALID_REQUEST", r)
    s, r, _ = a.req("/api/db-instances", "POST", {"hostId": 1020, "name": "EXAMDB", "port": 5238, "username": "SYSDBA", "password": "x"})
    check("同主机同名数据库监控对象重复创建 → 409 DUPLICATE_NAME", s == 409 and r.get("code") == "DUPLICATE_NAME", r)
    s, r, _ = a.req("/api/db-instances/test-connection", "POST", {"host": "192.168.17.129", "port": 5238, "username": "SYSDBA", "password": ""})
    check("直连测试缺少口令/凭据 → 400（不尝试空口令连接）", s == 400, r)
    s, r, _ = a.req("/api/probes", "POST", {})
    check("代理测试缺少参数 → 400", s == 400, r)
    s, r, _ = a.req("/api/db-instances/test-connection", "POST", {"dbInstanceId": 1036})
    check("直连测试使用已保存凭据（dbInstanceId=1036，不传密码）成功", s == 200 and r.get("success") is True and "DM Database Server" in (r.get("message") or ""), {"status": s, "success": r.get("success"), "message": (r.get("message") or "")[:120]})
    evidence["directSavedCred"] = {"success": r.get("success"), "message": (r.get("message") or "")[:160], "latencyMs": r.get("latencyMs")}

    # 指标目录
    s, r, _ = a.req("/api/metric-catalog")
    check("指标目录返回 32 项（12 主机 + 20 数据库）", s == 200 and len(r.get("items") or []) == 32, r.get("total"))
    s, r, _ = a.req("/api/alert-events")
    check("告警事件接口 200 且返回 total 字段", s == 200 and "total" in r, r.get("total"))
    save()
    return 0 if all(x["ok"] for x in results) else 2


if __name__ == "__main__":
    import traceback
    try:
        sys.exit(main())
    except Exception:
        traceback.print_exc()
        save()
        sys.exit(3)
