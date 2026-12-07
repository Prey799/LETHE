package app.lethe.android;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.UserInfo;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;

/** Package-private SSH adapter. It never accepts an unpinned host or prompts for trust. */
final class SshDeployTransport implements DeployManager.Remote {
    private volatile Session session;
    private volatile ChannelExec activeCommand;
    private volatile ChannelSftp sftp;
    private JSch client;
    private final OutputStream discard = new OutputStream() {
        @Override public void write(int value) { }
        @Override public void write(byte[] bytes, int offset, int length) { }
    };

    @Override public JSONObject connect(JSONObject ssh) throws Exception {
        String expected = ssh.optString("hostFingerprint").trim();
        PinRepository pins = new PinRepository(expected);
        client = new JSch();
        client.setHostKeyRepository(pins);
        String user = ssh.getString("sshUser");
        Session connection = client.getSession(user, ssh.getString("sshHost"), ssh.optInt("sshPort", 22));
        session = connection;
        connection.setConfig("StrictHostKeyChecking", "yes");
        // Android's JCA differs from desktop Java. Use JSch's bundled BC adapters
        // for the lightweight Ed25519/X25519 operations, without replacing OS providers.
        connection.setConfig("xdh", "com.jcraft.jsch.bc.XDH");
        connection.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519");
        connection.setConfig("ssh-ed448", "com.jcraft.jsch.bc.SignatureEd448");
        connection.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA");
        connection.setConfig("kex", "curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group14-sha256");
        connection.setConfig("server_host_key", "ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256");
        connection.setConfig("PreferredAuthentications", expected.isEmpty() ? "none" :
                ("key".equals(ssh.optString("authMode")) ? "publickey" : "password"));
        connection.setServerAliveInterval(15_000);
        connection.setServerAliveCountMax(3);
        connection.setTimeout(45_000);
        if (!expected.isEmpty()) {
            if ("key".equals(ssh.optString("authMode"))) {
                byte[] key = ssh.getString("privateKey").getBytes(StandardCharsets.UTF_8);
                byte[] passphrase = ssh.optString("keyPassphrase").getBytes(StandardCharsets.UTF_8);
                try { client.addIdentity("LETHE imported key", key, null, passphrase.length == 0 ? null : passphrase); }
                catch (JSchException failed) { throw new IOException("Не удалось прочитать SSH-ключ. Проверьте формат и пароль ключа."); }
                finally { Arrays.fill(key, (byte) 0); Arrays.fill(passphrase, (byte) 0); }
            } else {
                byte[] password = ssh.optString("sshPassword").getBytes(StandardCharsets.UTF_8);
                try { connection.setPassword(password); } finally { Arrays.fill(password, (byte) 0); }
            }
        }
        try {
            connection.connect(20_000);
            if (!pins.accepted) throw new IOException("SSH-ключ сервера не подтверждён.");
            return null;
        } catch (JSchException failed) {
            if (pins.observed != null && !pins.accepted) {
                boolean first = expected.isEmpty();
                return new JSONObject().put("status", first ? "host_key_required" : "host_key_mismatch")
                        .put("fingerprint", pins.observed).put("keyType", pins.keyType)
                        .put("message", first ? "Сверьте SHA256 ключа с консолью VPS перед сохранением."
                                : "SSH-ключ VPS изменился. Соединение отклонено; сверка с консолью провайдера обязательна.");
            }
            throw new IOException("Не удалось подключиться по SSH. Проверьте сеть, адрес, порт и данные входа.");
        }
    }

    @Override public void upload(byte[] bytes, String remotePath) throws Exception {
        Session connection = session;
        if (connection == null || !connection.isConnected()) throw new IOException("SSH-соединение закрыто.");
        ChannelSftp channel = sftp;
        if (channel == null || !channel.isConnected()) {
            channel = (ChannelSftp) connection.openChannel("sftp");
            sftp = channel;
            channel.connect(20_000);
        }
        try (ByteArrayInputStream input = new ByteArrayInputStream(bytes)) {
            channel.put(input, remotePath, ChannelSftp.OVERWRITE);
            channel.chmod(0600, remotePath);
        } catch (Exception failed) {
            throw new IOException("Не удалось передать файлы на VPS по SFTP.");
        }
    }

    @Override public int execute(String command, int timeoutSeconds, DeployManager.Lines lines) throws Exception {
        Session connection = session;
        if (connection == null || !connection.isConnected()) throw new IOException("SSH-соединение закрыто.");
        ChannelExec channel = (ChannelExec) connection.openChannel("exec");
        activeCommand = channel;
        channel.setCommand(command);
        channel.setPty(false);
        channel.setInputStream(null);
        // Retain structured protocol only. Third-party stdout/stderr can contain secrets.
        channel.setErrStream(discard, true);
        long deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L;
        try (InputStream output = channel.getInputStream()) {
            channel.connect(20_000);
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int lineCount = 0;
            int totalBytes = 0;
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Ожидание SSH прервано.");
                if (System.nanoTime() >= deadline) throw new IOException("Истекло время ожидания VPS. Выполните проверку заново.");
                while (output.available() > 0) {
                    int count = output.read(buffer, 0, Math.min(output.available(), buffer.length));
                    if (count < 0) break;
                    totalBytes += count;
                    if (totalBytes > 33_554_432) throw new IOException("VPS превысил допустимый размер отчёта.");
                    for (int index = 0; index < count; index++) {
                        int b = buffer[index] & 255;
                        if (b == '\n') {
                            if (++lineCount > 2000) throw new IOException("Слишком много строк в отчёте VPS.");
                            if (lines != null) lines.onLine(new String(line.toByteArray(), StandardCharsets.UTF_8));
                            line.reset();
                        } else if (b != '\r') {
                            if (line.size() >= 16_384) throw new IOException("Слишком длинная строка в отчёте VPS.");
                            line.write(b);
                        }
                    }
                }
                if (channel.isClosed() && output.available() == 0) break;
                if (!connection.isConnected()) throw new IOException("Связь с VPS прервалась. Выполните проверку заново.");
                Thread.sleep(40);
            }
            if (line.size() > 0 && lines != null) lines.onLine(new String(line.toByteArray(), StandardCharsets.UTF_8));
            return channel.getExitStatus();
        } finally {
            channel.disconnect();
            if (activeCommand == channel) activeCommand = null;
        }
    }

    @Override public void close() {
        ChannelExec command = activeCommand;
        ChannelSftp files = sftp;
        Session connection = session;
        if (command != null) command.disconnect();
        if (files != null) files.disconnect();
        if (connection != null) connection.disconnect();
        if (client != null) {
            try { client.removeAllIdentity(); } catch (JSchException ignored) { }
        }
        activeCommand = null;
        sftp = null;
        session = null;
    }

    static final class PinRepository implements HostKeyRepository {
        private final String expected;
        String observed;
        String keyType = "SSH";
        boolean accepted;
        PinRepository(String expected) { this.expected = expected; }

        @Override public int check(String host, byte[] key) {
            accepted = false;
            try {
                observed = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(key));
                keyType = new HostKey(host, key).getType();
                accepted = !expected.isEmpty() && MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.US_ASCII), observed.getBytes(StandardCharsets.US_ASCII));
                return accepted ? OK : (expected.isEmpty() ? NOT_INCLUDED : CHANGED);
            } catch (Exception invalidKey) { return CHANGED; }
        }
        @Override public void add(HostKey key, UserInfo userInfo) { /* Trust changes belong to an explicit UI action. */ }
        @Override public void remove(String host, String type) { }
        @Override public void remove(String host, String type, byte[] key) { }
        @Override public String getKnownHostsRepositoryID() { return "LETHE pinned SHA256"; }
        @Override public HostKey[] getHostKey() { return new HostKey[0]; }
        @Override public HostKey[] getHostKey(String host, String type) { return new HostKey[0]; }
    }
}
