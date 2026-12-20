package com.southgrid.demx.agent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * W4.2 受控本地进程执行器：仅以 argv 数组启动（绝不经 shell 拼接参数），最小环境变量，
 * stdout/stderr 分别有界（按字符上限，UTF-8 码点安全截断）并带截断标识；超时/中断时杀整棵进程树。
 *
 * <p>script.run 使用 {@code /bin/sh -c <script> demx-script <args...>}：script 内容原样作为 -c 的单个 argv，
 * 用户 args 作为独立的 argv 传给 sh（脚本里是 $1..$N；$0=demx-script），不会被再次解析为 shell 语法。
 * process.* 使用 {@code [systemctl, action, service]} 的 argv，无 shell。
 */
final class ScriptExecutor {
    private ScriptExecutor() {
    }

    /** status ∈ SUCCESS | FAILED | TIMEOUT | CANCELLED；exitCode=-1 表示未正常退出；error 为简短原因（不含敏感信息）。 */
    record Result(String status, int exitCode, String stdout, String stderr,
                  boolean stdoutTruncated, boolean stderrTruncated, boolean timedOut, String error) {
    }

    static Result runScript(String script, List<String> args, Path cwd, Map<String, String> extraEnv,
                            int timeoutMs, int outputLimit) {
        List<String> argv = new ArrayList<>();
        argv.add("/bin/sh");
        argv.add("-c");
        argv.add(script);
        argv.add("demx-script");
        if (args != null) {
            argv.addAll(args);
        }
        return runArgv(argv, cwd, extraEnv, timeoutMs, outputLimit);
    }

    /** 通用 argv 执行（不经 shell）。caller 负责校验 argv 的每个元素来自白名单/受控构造。 */
    static Result runArgv(List<String> argv, Path cwd, Map<String, String> extraEnv, int timeoutMs, int outputLimit) {
        int cap = Math.max(256, Math.min(3000, outputLimit));
        int rawCap = cap * 4 + 64;
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.redirectErrorStream(false);
            Map<String, String> env = pb.environment();
            env.clear();
            env.putAll(minimalEnvironment(extraEnv));
            if (cwd != null) {
                pb.directory(cwd.toFile());
            }
            proc = pb.start();
            try {
                proc.getOutputStream().close();
            } catch (IOException ignored) {
                // stdin 关闭失败不影响执行
            }
            BoundedBuffer out = new BoundedBuffer(rawCap);
            BoundedBuffer err = new BoundedBuffer(rawCap);
            Thread to = pump(proc.getInputStream(), out);
            Thread te = pump(proc.getErrorStream(), err);
            boolean finished;
            try {
                finished = proc.waitFor(Math.max(100, timeoutMs), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                killTree(proc);
                awaitQuiet(proc);
                join(to, 400);
                join(te, 400);
                return build("CANCELLED", -1, out.text(cap), err.text(cap), false, "interrupted");
            }
            if (!finished) {
                killTree(proc);
                awaitQuiet(proc);
                join(to, 400);
                join(te, 400);
                return build("TIMEOUT", -1, out.text(cap), err.text(cap), true, "timeout");
            }
            join(to, 600);
            join(te, 600);
            int exit = proc.exitValue();
            return build(exit == 0 ? "SUCCESS" : "FAILED", exit, out.text(cap), err.text(cap), false,
                exit == 0 ? null : "exit=" + exit);
        } catch (Exception e) {
            if (proc != null) {
                killTree(proc);
            }
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new Result("FAILED", -1, "", "", false, false, false,
                msg.length() > 500 ? msg.substring(0, 500) : msg);
        }
    }

    private static Result build(String status, int exitCode, Text stdout, Text stderr, boolean timedOut,
                                String error) {
        return new Result(status, exitCode, stdout.value(), stderr.value(), stdout.truncated(),
            stderr.truncated(), timedOut, error);
    }

    /** 最小环境变量：只保留 PATH/LANG/HOME + 调用方白名单内的少量覆盖项（不透传 Agent 进程的密钥/凭据）。 */
    static Map<String, String> minimalEnvironment(Map<String, String> extra) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        env.put("LANG", "C.UTF-8");
        String home = System.getProperty("user.home");
        if (home != null) {
            env.put("HOME", home);
        }
        if (extra != null) {
            env.putAll(extra);
        }
        return env;
    }

    private record Text(String value, boolean truncated) {
    }

    private static Text outText(byte[] raw, boolean dropped, int maxChars) {
        String s = new String(raw, StandardCharsets.UTF_8);
        int cps = s.codePointCount(0, s.length());
        if (cps <= maxChars) {
            return new Text(s, dropped);
        }
        int end = s.offsetByCodePoints(0, maxChars);
        return new Text(s.substring(0, end), true);
    }

    /** 有界字节缓冲：超出上限后继续读取丢弃并置 dropped。 */
    private static final class BoundedBuffer {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        private final int limit;
        private boolean dropped;

        BoundedBuffer(int limit) {
            this.limit = limit;
        }

        synchronized void append(byte[] b, int n) {
            int room = limit - buf.size();
            if (room > 0) {
                buf.write(b, 0, Math.min(room, n));
            }
            if (n > room) {
                dropped = true;
            }
        }

        synchronized Text text(int maxChars) {
            return outText(buf.toByteArray(), dropped, maxChars);
        }
    }

    private static Thread pump(InputStream in, BoundedBuffer out) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[4096];
            try (InputStream is = in) {
                int n;
                while ((n = is.read(buf)) > 0) {
                    out.append(buf, n);
                }
            } catch (Exception ignored) {
                // 进程被杀/流关闭：结束读取
            }
        });
        t.setDaemon(true);
        t.setName("demx-script-pump");
        t.start();
        return t;
    }

    private static void join(Thread t, long ms) {
        try {
            t.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitQuiet(Process p) {
        try {
            p.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 杀整棵进程树（先后代再父进程，多次重试以覆盖 fork 竞态）；只 destroy /bin/sh 会留下子进程。 */
    static void killTree(Process proc) {
        if (proc == null) {
            return;
        }
        for (int round = 0; round < 3; round++) {
            try {
                List<ProcessHandle> hs = proc.toHandle().descendants().toList();
                for (ProcessHandle h : hs) {
                    try {
                        h.destroyForcibly();
                    } catch (Exception ignored) {
                        // 已退出
                    }
                }
            } catch (Exception ignored) {
                // handle 不可用
            }
            try {
                proc.destroyForcibly();
            } catch (Exception ignored) {
                // 已退出
            }
            if (!proc.isAlive()) {
                break;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }
}
