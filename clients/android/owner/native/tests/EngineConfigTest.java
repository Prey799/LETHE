import app.lethe.android.EngineConfig;
import org.json.JSONObject;
import java.nio.file.Files;
import java.nio.file.Path;

public final class EngineConfigTest {
    interface Attempt { void run() throws Exception; }
    static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
    static void rejects(Attempt action) throws Exception {
        try { action.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Expected invalid profile to be rejected");
    }
    static JSONObject profile() {
        return new JSONObject()
            .put("schemaVersion",1)
            .put("settings",new JSONObject().put("vpsDomain","vpn.example.invalid").put("vpsIp","192.0.2.10").put("udpPort",443))
            .put("proxyUrl","https://test:a%3Ab%40c@vpn.example.invalid:443")
            .put("udp",new JSONObject().put("domain","vpn.example.invalid").put("port",443).put("password","fake_private_password_0123456789_abcd"));
    }
    public static void main(String[] args) throws Exception {
        JSONObject profile = profile();
        JSONObject naive = new JSONObject(EngineConfig.naive(profile,10808));
        require(naive.getString("listen").equals("socks://127.0.0.1:10808"), "Loopback-only SOCKS");
        require(naive.getString("proxy").equals(profile.getString("proxyUrl")), "Encoded credentials retained");
        require(naive.getString("host-resolver-rules").equals("MAP vpn.example.invalid 192.0.2.10"), "Pinned VPS IP");
        require(!naive.has("log") && !naive.has("insecure"), "No credential logging or insecure TLS");
        JSONObject sing = new JSONObject(EngineConfig.singBox(profile,10808));
        JSONObject inbound=sing.getJSONArray("inbounds").getJSONObject(0);
        JSONObject outbound=sing.getJSONArray("outbounds").getJSONObject(0);
        require(inbound.getString("listen").equals("127.0.0.1"),"Private sing-box SOCKS");
        require(outbound.getString("server").equals("192.0.2.10"),"No bootstrap DNS leak");
        require(outbound.getJSONObject("tls").getString("server_name").equals("vpn.example.invalid"),"TLS SNI preserved");
        require(!outbound.getJSONObject("tls").getBoolean("insecure"),"Certificate verification required");
        require(sing.getJSONObject("route").getString("final").equals("lethe-h3"),"No direct fallback");
        String yaml=EngineConfig.hev(10808,1400);
        require(yaml.contains("mapdns:\n  address: 198.18.0.2") && yaml.contains("ipv6: 'fdfe:dcba:9876::1'"),"DNS and IPv6 config");
        rejects(()->EngineConfig.naive(profile().put("proxyUrl","http://u:p@vpn.example.invalid:443"),10808));
        rejects(()->EngineConfig.naive(profile().put("proxyUrl","https://u:p@foreign.example:443"),10808));
        rejects(()->EngineConfig.naive(profile().put("proxyUrl","https://u:p@vpn.example.invalid:443/?leak=yes"),10808));
        JSONObject invalid=profile(); invalid.getJSONObject("settings").put("vpsIp","127.0.0.1\nMAP * 1.2.3.4");
        rejects(()->EngineConfig.naive(invalid,10808));
        JSONObject mismatch=profile(); mismatch.getJSONObject("udp").put("port",8443);
        rejects(()->EngineConfig.singBox(mismatch,10808));
        rejects(()->EngineConfig.hev(80,1400));
        rejects(()->EngineConfig.hev(10808,1279));
        Path output=Path.of(args[0]); Files.createDirectories(output);
        Files.writeString(output.resolve("naive.json"),naive.toString(2));
        Files.writeString(output.resolve("sing-box.json"),sing.toString(2));
        Files.writeString(output.resolve("hev.yml"),yaml);
        System.out.println("PASS: engine configs, credential encoding, route isolation, TLS, mapdns and invalid input checks");
    }
}
