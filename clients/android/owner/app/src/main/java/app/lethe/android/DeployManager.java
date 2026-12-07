package app.lethe.android;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/** Executes the same staged, ownership-checked backend used by the Windows client.
 * Call on a worker thread and keep one manager for a deployment dialog.
 * No command is run against a host before its exact SHA256 key is pinned.
 */
public final class DeployManager {
    public interface Progress { void onProgress(String message); }
    interface Assets { byte[] read(String name) throws Exception; }
    interface Lines { void onLine(String line) throws Exception; }
    interface Remote {
        /** null on authenticated success; otherwise host_key_required/host_key_mismatch. */
        JSONObject connect(JSONObject ssh) throws Exception;
        int execute(String command, int timeoutSeconds, Lines lines) throws Exception;
        void upload(byte[] bytes, String path) throws Exception;
        void close();
    }
    interface RemoteFactory { Remote create(); }
    interface Clock { long now(); }

    private static final long FRESH_MILLIS = 300_000;
    private static final String[] SERVER_FILES = {
        "deploy.py", "removal.py", "udp_sidecar.py", "firewall_manager.py", "autodeploy.py"
    };
    private final JSONObject profile;
    private final Assets assets;
    private final RemoteFactory remoteFactory;
    private final Clock clock;
    private volatile Remote activeRemote;
    private volatile boolean cancelled;
    private JSONObject lastStatus;
    private JSONObject removalPlan;
    private long statusTime;
    private long planTime;
    private String rememberedKey = "";

    public DeployManager(Context context, JSONObject profile) {
        this(profile, name -> {
            try (InputStream input = context.getApplicationContext().getAssets().open("server/" + name)) {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (data.size() + count > 2_097_152) throw new IOException("Слишком большой файл сервера.");
                    data.write(buffer, 0, count);
                }
                return data.toByteArray();
            }
        }, SshDeployTransport::new, () -> System.nanoTime() / 1_000_000L);
    }

    DeployManager(JSONObject profile, Assets assets, RemoteFactory remoteFactory, Clock clock) {
        this.profile = profile;
        this.assets = assets;
        this.remoteFactory = remoteFactory;
        this.clock = clock;
    }

    /** Disconnects this client. A remote operation may continue; check VPS after reconnecting. */
    public void cancel() {
        cancelled = true;
        Remote remote = activeRemote;
        if (remote != null) remote.close();
    }

    public synchronized JSONObject execute(String action, JSONObject confirmation, Progress progress) throws Exception {
        if (!isAction(action)) throw new IllegalArgumentException("Неизвестное действие деплоя.");
        cancelled = false;
        JSONObject snapshot = new JSONObject(profile.toString());
        JSONObject ssh = snapshot.optJSONObject("ssh");
        validateSsh(ssh);
        String key = configurationKey(snapshot);
        if (!key.equals(rememberedKey)) {
            lastStatus = null;
            removalPlan = null;
            rememberedKey = key;
        }
        validateAction(action, confirmation);
        JSONObject payload = "auto-install".equals(action) ? installationPayload(snapshot) : null;
        if ("remove".equals(action)) {
            payload = new JSONObject().put("planToken", confirmation.getString("planToken"))
                    .put("confirmDomain", confirmation.getString("confirmDomain"));
        }
        String stage = "/tmp/lethe-" + UUID.randomUUID().toString().replace("-", "");
        String prefix = "root".equals(ssh.getString("sshUser")) ? "" : "sudo -n ";
        boolean stageCreated = false;
        boolean mutation = !"status".equals(action) && !"remove-plan".equals(action);
        Remote remote = remoteFactory.create();
        activeRemote = remote;
        try {
            emit(progress, "Подключение к VPS по SSH…");
            JSONObject keyResult = remote.connect(ssh);
            ensureNotCancelled();
            if (keyResult != null) return keyResult;
            if (remote.execute("umask 077; mkdir -- " + stage, 20, null) != 0)
                throw new IOException("Не удалось создать временную папку на VPS.");
            stageCreated = true;
            emit(progress, "Передаю проверяемые компоненты сервера…");
            for (String filename : SERVER_FILES) {
                ensureNotCancelled();
                remote.upload(assets.read(filename), stage + "/" + filename);
            }
            remote.upload(assets.read("bootstrap.sh"), stage + "/run.sh");
            if (payload != null) {
                byte[] request = payload.toString().getBytes(StandardCharsets.UTF_8);
                try { remote.upload(request, stage + "/request.json"); }
                finally { java.util.Arrays.fill(request, (byte) 0); }
            }
            ensureNotCancelled();
            if (mutation) { lastStatus = null; removalPlan = null; }
            final JSONObject[] finalResult = new JSONObject[1];
            int code = remote.execute(prefix + "/bin/sh " + stage + "/run.sh " + action + " " + stage,
                    1800, line -> {
                if (!line.startsWith("{")) return;
                JSONObject event;
                try { event = new JSONObject(line); } catch (Exception malformed) { return; }
                String kind = event.optString("event");
                if ("progress".equals(kind)) emit(progress, redact(event.optString("message"), snapshot));
                else if ("result".equals(kind)) finalResult[0] = event;
            });
            ensureNotCancelled();
            JSONObject result = finalResult[0];
            if (result == null) throw new IOException("VPS не прислал результат. Проверьте сервер заново.");
            if (code != 0 && !"error".equals(result.optString("status")))
                throw new IOException("Команда VPS завершилась с ошибкой. Проверьте сервер заново.");
            result.remove("event");
            result.put("message", redact(result.optString("message"), snapshot));
            // Never re-enable actions using a result from settings edited during the operation.
            if (!key.equals(configurationKey(profile))) {
                lastStatus = null;
                removalPlan = null;
                throw new IOException("Настройки изменились во время операции. Проверьте VPS заново.");
            }
            if ("status".equals(action)) {
                lastStatus = new JSONObject(result.toString());
                statusTime = clock.now();
            } else if ("auto-install".equals(action) && "auto_installed".equals(result.optString("status"))
                    && result.optBoolean("running") && result.optBoolean("udpRunning")) {
                lastStatus = new JSONObject(result.toString()).put("status", "installed").put("managed", true);
                statusTime = clock.now();
            } else if ("remove-plan".equals(action) && "removal_ready".equals(result.optString("status"))) {
                String token = result.optString("planToken");
                String domain = result.optString("domain");
                if (!token.matches("[a-f0-9]{64}") || !domain.matches("[A-Za-z0-9.-]{1,253}"))
                    throw new IOException("VPS прислал некорректный план удаления.");
                removalPlan = new JSONObject(result.toString());
                planTime = clock.now();
            }
            emit(progress, result.optString("message"));
            return result;
        } finally {
            // The path is generated above; no profile data is interpolated into shell commands.
            if (stageCreated && !cancelled) {
                try {
                    remote.execute(prefix + "rm -f -- " + stage + "/request.json " + stage + "/deploy.py "
                            + stage + "/removal.py " + stage + "/udp_sidecar.py " + stage + "/autodeploy.py "
                            + stage + "/firewall_manager.py " + stage + "/run.sh; " + prefix + "rm -rf -- "
                            + stage + "/__pycache__; rmdir -- " + stage, 20, null);
                } catch (Exception ignored) {
                    emit(progress, "Не удалось подтвердить очистку временной папки VPS: " + stage);
                }
            }
            remote.close();
            activeRemote = null;
        }
    }

    private void validateAction(String action, JSONObject confirmation) {
        if ("auto-install".equals(action)) {
            requireFreshStatus();
            String status = lastStatus.optString("status");
            boolean allowed = "absent".equals(status) || ("installed".equals(status) && lastStatus.optBoolean("managed"));
            if (!allowed || udpConflict(lastStatus))
                throw new IllegalStateException("Установка разрешена только на чистый VPS или свой LETHE без конфликтов.");
        } else if ("udp-remove".equals(action)) {
            requireFreshStatus();
            if (!lastStatus.optBoolean("udpInstalled") || udpConflict(lastStatus))
                throw new IllegalStateException("Сначала проверьте установленный UDP-сервер.");
            if (confirmation == null || !confirmation.optBoolean("udpConfirmed"))
                throw new IllegalStateException("Требуется явное подтверждение удаления UDP.");
        } else if ("remove".equals(action)) {
            if (removalPlan == null || !fresh(planTime))
                throw new IllegalStateException("План удаления устарел. Получите его заново.");
            if (confirmation == null || !removalPlan.optString("planToken").equals(confirmation.optString("planToken"))
                    || !removalPlan.optString("domain").equals(confirmation.optString("confirmDomain")))
                throw new IllegalArgumentException("Введите точный домен из плана удаления.");
        }
    }

    private void requireFreshStatus() {
        if (lastStatus == null || !fresh(statusTime))
            throw new IllegalStateException("Сначала нажмите «Проверить». Проверка действует пять минут.");
    }
    private boolean fresh(long time) { long elapsed = clock.now() - time; return elapsed >= 0 && elapsed <= FRESH_MILLIS; }
    private void ensureNotCancelled() throws IOException {
        if (cancelled || Thread.currentThread().isInterrupted())
            throw new IOException("Связь прервана. Операция на VPS могла продолжиться; выполните проверку.");
    }
    private static boolean udpConflict(JSONObject status) {
        String udp = status.optString("udpStatus");
        return "udp_conflict".equals(udp) || "udp_unknown".equals(udp);
    }
    private static boolean isAction(String action) {
        return "status".equals(action) || "auto-install".equals(action) || "udp-remove".equals(action)
                || "remove-plan".equals(action) || "remove".equals(action);
    }
    static void validateSsh(JSONObject ssh) {
        if (ssh == null) throw new IllegalArgumentException("Добавьте настройки SSH.");
        if (!ssh.optString("sshHost").matches("(?=.{1,253}$)[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?"))
            throw new IllegalArgumentException("Укажите IP или имя VPS для SSH.");
        int port = ssh.optInt("sshPort", 22);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Порт SSH: 1–65535.");
        if (!ssh.optString("sshUser").matches("[a-z_][a-z0-9_-]{0,31}"))
            throw new IllegalArgumentException("Укажите пользователя SSH.");
        String auth = ssh.optString("authMode", "password");
        if (!"password".equals(auth) && !"key".equals(auth)) throw new IllegalArgumentException("Неверный способ входа SSH.");
        if ("key".equals(auth) && ssh.optString("privateKey").isEmpty())
            throw new IllegalArgumentException("Импортируйте приватный SSH-ключ: путь Windows не доступен Android.");
        String fingerprint = ssh.optString("hostFingerprint").trim();
        if (!fingerprint.isEmpty() && !fingerprint.matches("SHA256:[A-Za-z0-9+/]{43}"))
            throw new IllegalArgumentException("Некорректный отпечаток SSH SHA256.");
    }

    static JSONObject installationPayload(JSONObject profile) throws Exception {
        JSONObject settings = profile.getJSONObject("settings");
        JSONObject ssh = profile.getJSONObject("ssh");
        JSONObject udp = profile.optJSONObject("udp");
        String domain = settings.getString("vpsDomain");
        URI uri = new URI(profile.getString("proxyUrl"));
        if (!"https".equals(uri.getScheme()) || !domain.equalsIgnoreCase(uri.getHost())
                || (uri.getPort() != -1 && uri.getPort() != 443) || uri.getRawUserInfo() == null)
            throw new IllegalArgumentException("Профиль HTTPS должен соответствовать домену VPS и порту 443.");
        String[] credentials = uri.getRawUserInfo().split(":", 2);
        if (credentials.length != 2 || credentials[0].isEmpty() || credentials[1].isEmpty())
            throw new IllegalArgumentException("В профиле VPN нужны логин и пароль.");
        int udpPort = settings.optInt("udpPort", 443);
        if (udp == null || !domain.equals(udp.optString("domain")) || udpPort != udp.optInt("port")
                || (udpPort != 443 && udpPort != 8443) || !udp.optString("password").matches("[A-Za-z0-9_-]{32,128}"))
            throw new IllegalArgumentException("Сохраните UDP-профиль для этого домена и порта перед установкой.");
        return new JSONObject().put("vpsDomain", domain).put("vpsIp", settings.getString("vpsIp"))
                .put("exitIp", settings.getString("exitIp")).put("email", ssh.optString("email"))
                .put("vpnUser", decodeUserInfo(credentials[0])).put("vpnPassword", decodeUserInfo(credentials[1]))
                .put("udpPort", udpPort).put("udpPassword", udp.getString("password"))
                .put("tcpProfileCreated", profile.optBoolean("tcpProfileCreated", false));
    }
    private static String decodeUserInfo(String value) throws Exception {
        // URLDecoder is form-oriented; a literal '+' in a URI user-info is not a space.
        return URLDecoder.decode(value.replace("+", "%2B"), "UTF-8");
    }
    static String configurationKey(JSONObject value) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical(value).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return hex.toString();
    }
    private static String canonical(Object value) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            List<String> keys = new ArrayList<>();
            Iterator<String> names = object.keys();
            while (names.hasNext()) keys.add(names.next());
            Collections.sort(keys);
            StringBuilder result = new StringBuilder("{");
            for (String key : keys) result.append(JSONObject.quote(key)).append(':').append(canonical(object.get(key))).append(',');
            return result.append('}').toString();
        }
        if (value instanceof JSONArray) {
            StringBuilder result = new StringBuilder("[");
            for (int i = 0; i < ((JSONArray) value).length(); i++) result.append(canonical(((JSONArray) value).get(i))).append(',');
            return result.append(']').toString();
        }
        return value instanceof String ? JSONObject.quote((String) value) : String.valueOf(value);
    }
    static String redact(String message, JSONObject profile) {
        String safe = message == null ? "" : message;
        safe = safe.replaceAll("(?i)https://[^\\s@]+@", "https://[скрыто]@");
        for (String group : new String[]{"ssh", "udp"}) {
            JSONObject object = profile.optJSONObject(group);
            if (object == null) continue;
            for (String key : new String[]{"sshPassword", "keyPassphrase", "password", "privateKey"}) {
                String secret = object.optString(key);
                if (!secret.isEmpty()) safe = safe.replace(secret, "[скрыто]");
            }
        }
        try {
            String info = new URI(profile.optString("proxyUrl")).getRawUserInfo();
            if (info != null) {
                String[] pair = info.split(":", 2);
                if (pair.length == 2 && !pair[1].isEmpty()) {
                    safe = safe.replace(pair[1], "[скрыто]").replace(decodeUserInfo(pair[1]), "[скрыто]");
                }
            }
        } catch (Exception ignored) { }
        return safe.length() > 16_384 ? safe.substring(0, 16_384) : safe;
    }
    private static void emit(Progress progress, String message) {
        if (progress != null && message != null && !message.isEmpty()) {
            try { progress.onProgress(message); } catch (RuntimeException ignored) { /* UI detachment must not interrupt VPS. */ }
        }
    }
}
