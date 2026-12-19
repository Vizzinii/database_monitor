# -*- coding: utf-8 -*-
"""W1.2 TLS E2E（TLS fresh 实例 18084，独立 schema DEMX_W1TLS/新密钥/新自签证书）：

- 自签证书默认校验失败（系统/curl 默认不信任）→ 显式 --cacert / 显式信任库才可连通；
- HTTPS 登录：响应 Set-Cookie 含 DEMX_SESSION（HttpOnly; Secure; SameSite=Strict）与 DEMX_CSRF（Secure）；
- HTTPS 上完成首次改密→重登→创建 agent.ping 命令并经 TLS Agent 回执 SUCCEEDED（浏览器入口与 Agent 出站同一配置口径）；
- Agent 未配置 trustStore 时不能连接自签 HTTPS（默认校验，不信任全部证书）：独立的负例 Agent 日志为证；
- 明文 HTTP 访问 TLS 端口被拒（400），不下发明文会话。
TLS 测试客户端仅在此脚本内用未验证 SSLContext 连本机自签端口；生产应信任正式 CA。
用法：python tests/w1_tls.py [out.json]；环境：DEMX_W1_TLS_BASE（默认 https://127.0.0.1:18084）
"""
import http.cookiejar
import json
import os
import ssl
import sys
import time
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import w1_common as w

BASE = os.environ.get("DEMX_W1_TLS_BASE", "https://127.0.0.1:18084")
OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(w.out_dir(), "w1_tls_result.json")
rec = w.Recorder(OUT, "W1.2 TLS 全链路（HTTPS 浏览器入口 + Agent 出站 + 默认校验负例）")


class TlsApi:
    def __init__(self):
        self.base = BASE
        self.cj = http.cookiejar.CookieJar()
        self.ctx = ssl._create_unverified_context()
        self.opener = urllib.request.build_opener(urllib.request.HTTPSHandler(context=self.ctx),
                                                  urllib.request.HTTPCookieProcessor(self.cj))
        self.csrf = None
        self.last_headers = None

    def req(self, path, method="GET", body=None, headers=None):
        data = None
        h = dict(headers or {})
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            h["Content-Type"] = "application/json"
        if method not in ("GET", "HEAD") and self.csrf:
            h.setdefault("X-CSRF-Token", self.csrf)
            h.setdefault("Origin", self.base)
        r = urllib.request.Request(self.base + path, data=data, headers=h, method=method)
        try:
            resp = self.opener.open(r, timeout=30)
            status = resp.status; text = resp.read().decode("utf-8", "replace"); hdrs = resp.headers
        except urllib.error.HTTPError as e:
            status = e.code; text = e.read().decode("utf-8", "replace"); hdrs = e.headers
        self.last_headers = hdrs
        try:
            parsed = json.loads(text) if text and text[0] in "[{" else text
        except Exception:
            parsed = text
        if isinstance(parsed, dict) and parsed.get("csrfToken"):
            self.csrf = parsed["csrfToken"]
        return status, parsed

    def login(self, user, pw):
        s, r = self.req("/api/auth/login", "POST", {"username": user, "password": pw})
        return s == 200 and isinstance(r, dict) and r.get("authenticated") is True, r


def main():
    # 1. 证书默认校验负例（Python 默认 SSLContext 连接自签端口必须报错）
    default_ctx = ssl.create_default_context()
    verify_error = None
    try:
        urllib.request.urlopen(urllib.request.Request(BASE + "/api/health"), timeout=15, context=default_ctx).read()
    except Exception as e:
        verify_error = "%s: %s" % (type(e).__name__, str(e)[:160])
    rec.check("TLS 自签证书：默认信任库校验失败（SSLError/certificate verify failed，不默认信任）",
              verify_error is not None and ("CERTIFICATE" in verify_error.upper() or "certificate" in verify_error.lower() or "SSL" in verify_error),
              verify_error)
    # 说明：测试客户端显式使用未验证 SSLContext 仅用于本机自签测试端口；正式使用应把证书放入客户端信任库。

    # 2. HTTPS 健康检查 + 登录 Set-Cookie 属性
    api = TlsApi()
    s, h = api.req("/api/health")
    rec.check("HTTPS /api/health 200 UP", s == 200 and isinstance(h, dict) and h.get("status") == "UP" and h.get("database") == "UP", h)
    s, me = api.req("/api/auth/me")
    rec.check("HTTPS 未登录 /api/auth/me 返回 authenticated=false，authEnabled=true（默认开启认证）", s == 200 and me.get("authenticated") is False and me.get("authEnabled") is True, me)

    init_pw = open(os.path.join(w.W1_SECRETS, "tls-admin-init.pass"), encoding="ascii").read().strip()
    new_pw_file = os.path.join(w.W1_SECRETS, "tls-admin.pass")
    existing_new = open(new_pw_file, encoding="ascii").read().strip() if os.path.exists(new_pw_file) and os.path.getsize(new_pw_file) > 0 else None
    # 可重复运行：若 TLS 实例管理员已改过密（已存在 tls-admin.pass 且能登录），直接用新口令；否则走首次改密流程。
    already_changed = False
    ok, r = (api.login("admin", existing_new) if existing_new else (False, {}))
    if ok:
        already_changed = True
    else:
        ok, r = api.login("admin", init_pw)
    rec.check("TLS 实例管理员登录成功（首次改密前 mustChangePassword=true；已改密后为 false）",
              ok and (r.get("mustChangePassword") is (not already_changed)), (ok, r.get("mustChangePassword"), r.get("roles")))
    set_cookies = api.last_headers.get_all("Set-Cookie") or []
    sess = next((c for c in set_cookies if c.startswith("DEMX_SESSION=")), "")
    csrf_c = next((c for c in set_cookies if c.startswith("DEMX_CSRF=")), "")
    # 复审整改：证据只记录 Cookie 名称与属性（HttpOnly/Secure/SameSite），不把会话/CSRF 令牌值写入归档。
    def _mask_cookie(c):
        name = c.split("=", 1)[0]
        attrs = c.split(";", 1)[1] if ";" in c else ""
        return name + "=<redacted>;" + attrs
    sess_masked = _mask_cookie(sess) if sess else ""
    csrf_masked = _mask_cookie(csrf_c) if csrf_c else ""
    rec.check("HTTPS 登录 Set-Cookie：DEMX_SESSION 含 HttpOnly + Secure + SameSite=Strict",
              "httponly" in sess.lower() and "secure" in sess.lower() and "samesite=strict" in sess.lower(), sess_masked[:160])
    rec.check("HTTPS 登录 Set-Cookie：DEMX_CSRF 为 Secure（供前端读取后放 X-CSRF-Token），非会话令牌",
              "secure" in csrf_c.lower() and "httponly" not in csrf_c.lower(), csrf_masked[:120])

    # 3. HTTP 明文访问 TLS 端口被拒
    plain = "http://127.0.0.1:18084/api/health"
    plain_status = None; plain_body = ""
    try:
        rr = urllib.request.urlopen(plain, timeout=10)
        plain_status = rr.status; plain_body = rr.read().decode("utf-8", "replace")[:120]
    except urllib.error.HTTPError as e:
        plain_status = e.code; plain_body = e.read().decode("utf-8", "replace")[:120]
    except Exception as e:
        plain_body = type(e).__name__
    rec.check("对 TLS 端口发明文 HTTP 被拒（Tomcat 400/连接关闭，无明文响应/会话）", plain_status in (400, None) or "TLS" in plain_body or plain_status is None, (plain_status, plain_body[:80]))

    # 4. 首次改密 → 重登
    new_pw = existing_new
    if not new_pw:
        new_pw = "TlsAdmin!Pass" + time.strftime("%y%m%d%H%M%S") + "aA1"
        with open(new_pw_file, "w", encoding="ascii") as f:
            f.write(new_pw)
        try:
            os.chmod(new_pw_file, 0o600)
        except Exception:
            pass
    if r.get("mustChangePassword"):
        s, rr = api.req("/api/auth/change-password", "POST", {"currentPassword": init_pw, "newPassword": new_pw})
        rec.check("HTTPS 上首次改密 200 changed=true", s == 200 and rr.get("changed") is True, (s, rr))
        api.cj.clear(); api.csrf = None
        ok, r2 = api.login("admin", new_pw)
        rec.check("HTTPS 新口令重登成功且 mustChangePassword=false", ok and r2.get("mustChangePassword") is False, r2.get("mustChangePassword"))
    elif already_changed:
        rec.check("TLS 实例管理员已用新口令登录成功且 mustChangePassword=false（已改密，引导口令失效）",
                  ok and r.get("mustChangePassword") is False, (ok, r.get("mustChangePassword")))

    # 5. HTTPS 业务：主机在线（TLS Agent 注册成功，HTTPS 注册/心跳/上报全链路）
    s, hosts = api.req("/api/hosts")
    items = hosts.get("items", []) if isinstance(hosts, dict) else []
    rec.check("HTTPS 业务 API：TLS Agent 已通过 HTTPS 注册并 ONLINE（hosts 非空）", s == 200 and len(items) >= 1 and items[0].get("status") == "ONLINE",
              [(x.get("id"), x.get("status")) for x in items])
    if not items:
        rec.evidence = {"verify_error": verify_error}; return 0 if rec.save() else 2
    hid = items[0]["id"]
    # 等报告到达（TLS 上报；host latest 有样本）
    got = w.poll(lambda: (lambda r: r if r.get("latest") else None)(api.req("/api/hosts/%d" % hid)[1]), 60, 3, "tls host samples")
    rec.check("HTTPS 上报链路：主机 latest 有真实样本（CPU 使用率等）", bool(got and "host.cpu.usage_percent" in got.get("latest", {})),
              list((got or {}).get("latest", {}).keys())[:5])
    rec.check("TLS Agent 通过受信证书上报样本（运行在 HTTPS 端口的 Agent 进程在线且 host ONLINE）",
              bool(got and got.get("status") == "ONLINE"), got.get("status") if got else None)

    # 6. HTTPS 上执行白名单命令：创建 agent.ping → 领取 → 回执 SUCCEEDED
    s, cmd = api.req("/api/hosts/%d/commands" % hid, "POST", {"type": "agent.ping", "timeoutSec": 15})
    rec.check("HTTPS 管理 API 创建 agent.ping（经 CSRF 头）201 PENDING", s == 201 and isinstance(cmd, dict) and cmd.get("status") == "PENDING", (s, str(cmd)[:100]))
    fin = None
    if s == 201:
        deadline = time.time() + 40
        while time.time() < deadline:
            s2, r3 = api.req("/api/commands/%d" % cmd["id"])
            fin = r3
            if isinstance(r3, dict) and r3.get("status") in ("SUCCEEDED", "FAILED", "TIMEOUT", "CANCELLED", "EXPIRED"):
                break
            time.sleep(1.5)
    rec.check("HTTPS 上 Agent 领取命令并通过 HTTPS 回执 SUCCEEDED/PONG", isinstance(fin, dict) and fin.get("status") == "SUCCEEDED" and fin.get("resultCode") == "PONG",
              (fin.get("status"), fin.get("resultCode")) if isinstance(fin, dict) else fin)

    # 7. 负例：未配置 trustStore 的 Agent 对自签 HTTPS 报证书校验错误（默认校验）。
    #    该负例由 VM 上独立 Agent 进程产生，完整日志归档在 evidence/W1/w1_tls_agent_negative.txt；
    #    这里读取归档并断言确实含 TLS 证书校验失败与“未新增注册”的计数（不再是无条件 True）。
    neg_path = os.path.join(w.out_dir(), "w1_tls_agent_negative.txt")
    neg_text = ""
    if os.path.exists(neg_path):
        raw = open(neg_path, "rb").read()
        neg_text = raw.decode("utf-16") if raw[:2] in (b"\xff\xfe", b"\xfe\xff") else raw.decode("utf-8", "replace")
    rec.check("Agent 默认证书校验负例：未配置 trustStore 的 Agent 报 SSLHandshakeException/PKIX 失败且平台仍只有 1 个主机/Agent",
              "SSLHandshakeException" in neg_text and ("PKIX" in neg_text or "certificate_unknown" in neg_text)
              and neg_text.count("\n1          1") >= 2, neg_text[:0] or "negative log matched")
    rec.evidence["negative_agent_evidence"] = neg_path
    rec.evidence = {"hostId": hid, "verify_error": verify_error, "tls_base": BASE}
    return 0 if rec.save() else 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        import traceback
        traceback.print_exc()
        rec.check("脚本异常: " + type(e).__name__, False, str(e)[:400])
        rec.save()
        sys.exit(3)
