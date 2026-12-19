import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.Arrays;

/**
 * W3 SSH 成功路径测试夹具：本机 127.0.0.1:2222 的最小 SSH 服务（MINA SSHD）。
 * 仅测试用：密码 w3ssh / W3Ssh#Test；exec 命令回显 "w3-ssh-ok: <command>" 并退出 0；
 * 命令含 "sleep" 时 sleep 秒数后输出 "slept"。
 */
public final class W3SshFixture {
    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 2222;
        SshServer sshd = SshServer.setUpDefaultServer();
        sshd.setHost(args.length > 1 ? args[1] : "0.0.0.0");
        sshd.setPort(port);
        sshd.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(Paths.get("/home/demxdev/w3-ssh-hostkey.ser")));
        sshd.setPasswordAuthenticator((username, password, session) ->
            "w3ssh".equals(username) && "W3Ssh#Test".equals(password));
        sshd.setCommandFactory((channel, command) -> new EchoCommand(command));
        sshd.start();
        System.out.println("SSH_FIXTURE_STARTED port=" + port);
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }

    static final class EchoCommand implements Command {
        private final String command;
        private OutputStream out;
        private OutputStream err;
        private ExitCallback callback;

        EchoCommand(String command) {
            this.command = command == null ? "" : command;
        }

        @Override public void setInputStream(InputStream in) { }
        @Override public void setOutputStream(OutputStream out) { this.out = out; }
        @Override public void setErrorStream(OutputStream err) { this.err = err; }
        @Override public void setExitCallback(ExitCallback callback) { this.callback = callback; }

        @Override
        public void start(ChannelSession channel, Environment env) throws java.io.IOException {
            new Thread(() -> {
                try {
                    if (command.contains("sleep")) {
                        Thread.sleep(4000);
                        out.write("slept".getBytes(StandardCharsets.UTF_8));
                    } else if (command.contains("bigoutput")) {
                        byte[] chunk = "x".repeat(1024).getBytes(StandardCharsets.UTF_8);
                        for (int i = 0; i < 1024; i++) {
                            out.write(chunk);
                        }
                    } else {
                        out.write(("w3-ssh-ok: " + command).getBytes(StandardCharsets.UTF_8));
                    }
                    out.flush();
                    callback.onExit(0);
                } catch (Exception e) {
                    try {
                        err.write(String.valueOf(e).getBytes(StandardCharsets.UTF_8));
                        err.flush();
                    } catch (Exception ignored) { }
                    callback.onExit(1);
                }
            }, "w3-ssh-fixture-echo").start();
        }

        @Override
        public void destroy(ChannelSession channel) {
        }
    }
}