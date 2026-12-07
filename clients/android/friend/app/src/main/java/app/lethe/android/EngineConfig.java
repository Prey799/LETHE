package app.lethe.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.Locale;

/** Generates only local engine files; no network calls or credential logging. */
public final class EngineConfig {
    private EngineConfig() { }

    public static String naive(JSONObject profile, int port) throws Exception {
        checkPort(port);
        JSONObject settings = profile.getJSONObject("settings");
        String domain = domain(settings.getString("vpsDomain"));
        String address = ipv4(settings.getString("vpsIp"));
        String proxy = profile.getString("proxyUrl");
        URI uri;
        try { uri = new URI(proxy); }
        catch (Exception invalid) { throw new IllegalArgumentException("Некорректная ссылка доступа VPN."); }
        String auth = uri.getRawUserInfo();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null ||
                !domain.equalsIgnoreCase(uri.getHost()) || (uri.getPort() != -1 && uri.getPort() != 443) ||
                auth == null || auth.indexOf(':') < 1 || auth.endsWith(":") ||
                uri.getRawQuery() != null || uri.getRawFragment() != null ||
                (uri.getRawPath() != null && !uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))) {
            throw new IllegalArgumentException("Нужен HTTPS-профиль с логином и паролем для выбранного домена и порта 443.");
        }
        return new JSONObject()
                .put("listen", "socks://127.0.0.1:" + port)
                .put("proxy", proxy)
                // Resolve only the VPN server outside the tunnel, using the saved address.
                // All proxied destination host names are resolved by the remote server.
                .put("host-resolver-rules", "MAP " + domain + " " + address)
                .toString(2);
    }

    public static String singBox(JSONObject profile, int port) throws Exception {
        checkPort(port);
        JSONObject settings = profile.getJSONObject("settings");
        String domain = domain(settings.getString("vpsDomain"));
        String address = ipv4(settings.getString("vpsIp"));
        int udpPort = settings.optInt("udpPort", 443);
        if (udpPort != 443 && udpPort != 8443) {
            throw new IllegalArgumentException("Порт UDP должен быть 443 или 8443.");
        }
        JSONObject udp = profile.optJSONObject("udp");
        if (udp == null || !domain.equalsIgnoreCase(udp.optString("domain")) || udp.optInt("port") != udpPort) {
            throw new IllegalArgumentException("Сохранённый UDP-профиль не соответствует домену или порту.");
        }
        String password = udp.optString("password");
        if (!password.matches("[A-Za-z0-9_-]{32,128}")) {
            throw new IllegalArgumentException("Нет корректного пароля UDP. Проверьте профиль сервера.");
        }
        JSONObject tls = new JSONObject()
                .put("enabled", true).put("server_name", domain)
                .put("insecure", false).put("alpn", new JSONArray().put("h3"));
        JSONObject outbound = new JSONObject()
                .put("type", "hysteria2").put("tag", "lethe-h3")
                .put("server", address).put("server_port", udpPort)
                .put("password", password).put("tls", tls);
        JSONObject inbound = new JSONObject()
                .put("type", "socks").put("tag", "local-socks")
                .put("listen", "127.0.0.1").put("listen_port", port);
        return new JSONObject()
                .put("log", new JSONObject().put("level", "error").put("timestamp", false))
                .put("inbounds", new JSONArray().put(inbound))
                .put("outbounds", new JSONArray().put(outbound))
                .put("route", new JSONObject().put("final", "lethe-h3"))
                .toString(2);
    }

    /** DNS is handled inside HEV; no direct UDP DNS server is contacted. */
    public static String hev(int port, int mtu) {
        checkPort(port);
        if (mtu < 1280 || mtu > 9000) throw new IllegalArgumentException("MTU должен быть от 1280 до 9000.");
        return "tunnel:\n" +
                "  name: lethe\n" +
                "  mtu: " + mtu + "\n" +
                "  ipv4: 198.18.0.1\n" +
                "  ipv6: 'fdfe:dcba:9876::1'\n" +
                "  icmp: 'off'\n" +
                "socks5:\n" +
                "  address: 127.0.0.1\n" +
                "  port: " + port + "\n" +
                "  udp: 'udp'\n" +
                "mapdns:\n" +
                "  address: 198.18.0.2\n" +
                "  port: 53\n" +
                "  network: 100.64.0.0\n" +
                "  netmask: 255.192.0.0\n" +
                "  cache-size: 10000\n" +
                "misc:\n" +
                "  max-session-count: 512\n" +
                "  connect-timeout: 10000\n" +
                "  tcp-read-write-timeout: 300000\n" +
                "  udp-read-write-timeout: 60000\n" +
                "  log-level: error\n" +
                "  log-file: stderr\n";
    }

    private static void checkPort(int port) {
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("Некорректный локальный порт VPN.");
    }

    private static String domain(String value) {
        String result = value.trim().toLowerCase(Locale.ROOT);
        if (result.length() > 253 || !result.matches("(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) {
            throw new IllegalArgumentException("Укажите корректный домен VPN.");
        }
        return result;
    }

    private static String ipv4(String value) {
        String result = value.trim();
        String[] parts = result.split("\\.", -1);
        if (parts.length != 4) throw new IllegalArgumentException("Нужен IPv4-адрес VPS.");
        for (String part : parts) {
            if (!part.matches("(?:0|[1-9][0-9]{0,2})") || Integer.parseInt(part) > 255) {
                throw new IllegalArgumentException("Нужен IPv4-адрес VPS.");
            }
        }
        return result;
    }
}
