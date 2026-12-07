package app.lethe.android;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;

import static org.junit.Assert.*;

/** All credentials and hosts in these tests are synthetic RFC 5737/example fixtures.
 * The encrypted fixture was produced by the actual Windows exporter, not Java.
 */
public final class ProfileStoreTest {
    private static String resource(String name) throws Exception {
        InputStream stream = ProfileStoreTest.class.getClassLoader().getResourceAsStream(name);
        assertNotNull("Missing synthetic fixture " + name, stream);
        return ProfileStore.read(stream);
    }
    private static JSONObject profile() throws Exception {
        return ProfileStore.decrypt(resource("profile-fixture.lethe"), resource("profile-fixture.key").toCharArray());
    }

    @Test public void decryptsActualWindowsExporterEnvelope() throws Exception {
        JSONObject p = profile();
        assertEquals(1, p.getInt("schemaVersion"));
        assertEquals("vpn.example.net", p.getJSONObject("settings").getString("vpsDomain"));
        assertEquals("192.0.2.50", p.getJSONObject("settings").getString("vpsIp"));
        assertEquals("https://fixture:password%2Bwith%3Acharacters@vpn.example.net:443", p.getString("proxyUrl"));
        assertEquals("SYNTHETIC-test-password", p.getJSONObject("ssh").getString("sshPassword"));
        assertEquals("SYNTHETIC_only_0123456789_abcdefghijk", p.getJSONObject("udp").getString("password"));
    }
    @Test public void rejectsWrongUnlockKeyBeforeParsingPlaintext() throws Exception {
        String fixture = resource("profile-fixture.lethe");
        assertThrows(GeneralSecurityException.class, () -> ProfileStore.decrypt(fixture, "wrong synthetic key".toCharArray()));
    }
    @Test public void authenticatesSaltIvCiphertextAndMac() throws Exception {
        String fixture = resource("profile-fixture.lethe");
        char[] key = resource("profile-fixture.key").toCharArray();
        for (String field : new String[]{"salt", "iv", "ciphertext", "mac"}) {
            JSONObject envelope = new JSONObject(fixture);
            byte[] value = Base64.getDecoder().decode(envelope.getString(field));
            value[value.length / 2] ^= 1;
            envelope.put(field, Base64.getEncoder().encodeToString(value));
            assertThrows("Tamper was accepted: " + field, GeneralSecurityException.class,
                    () -> ProfileStore.decrypt(envelope.toString(), key));
        }
    }
    @Test public void refusesUnboundedKdfWorkAndUnknownFormat() throws Exception {
        JSONObject envelope = new JSONObject(resource("profile-fixture.lethe"));
        char[] key = resource("profile-fixture.key").toCharArray();
        for (int iterations : new int[]{0, 99_999, 1_000_001, Integer.MAX_VALUE}) {
            envelope.put("iterations", iterations);
            assertThrows(IOException.class, () -> ProfileStore.decrypt(envelope.toString(), key));
        }
        envelope.put("iterations", 210_000).put("format", "unknown-v2");
        assertThrows(IOException.class, () -> ProfileStore.decrypt(envelope.toString(), key));
    }
    @Test public void refusesOversizedCiphertextBeforeKdf() throws Exception {
        JSONObject envelope = new JSONObject(resource("profile-fixture.lethe"));
        envelope.put("ciphertext", Base64.getEncoder().encodeToString(new byte[1_048_577]));
        assertThrows(IOException.class, () -> ProfileStore.decrypt(envelope.toString(), "test".toCharArray()));
    }
    @Test public void rejectsInvalidSchemaAndIncompleteCredentials() throws Exception {
        JSONObject p = profile();
        p.put("schemaVersion", 2);
        assertThrows(IOException.class, () -> ProfileStore.validate(p));
        p.put("schemaVersion", 1);
        for (String url : new String[]{"https://:@vpn.example.net", "https://user:@vpn.example.net",
                "https://:password@vpn.example.net", "https://user:password@other.example.net",
                "http://user:password@vpn.example.net", "https://user:password@vpn.example.net:8443",
                "https://user:password@vpn.example.net/path", "https://user:password@vpn.example.net?query=1",
                "https://user:password@vpn.example.net#fragment"}) {
            p.put("proxyUrl", url);
            assertThrows("Invalid proxy accepted: " + url, Exception.class, () -> ProfileStore.validate(p));
        }
    }
    @Test public void rejectsInvalidAddressesAndHealthThresholds() throws Exception {
        JSONObject p = profile(); JSONObject s = p.getJSONObject("settings");
        for (String address : new String[]{"not-an-ip", "999.2.3.4", "192.0.2", "192.0.2.050"}) {
            s.put("vpsIp", address);
            assertThrows(Exception.class, () -> ProfileStore.validate(p));
        }
        s.put("vpsIp", "192.0.2.50");
        s.put("exitIp", "not-an-ip");
        assertThrows(Exception.class, () -> ProfileStore.validate(p));
        s.put("exitIp", "192.0.2.50");
        for (int limit : new int[]{0, 1, 21}) {
            s.put("healthFailLimit", limit);
            assertThrows(Exception.class, () -> ProfileStore.validate(p));
        }
        s.put("healthFailLimit", 5); ProfileStore.validate(p);
    }
    @Test public void udpMustMatchSelectedDomainAndPort() throws Exception {
        JSONObject p = profile(); JSONObject s = p.getJSONObject("settings");
        s.put("transportMode", "udp-h3"); ProfileStore.validate(p);
        p.getJSONObject("udp").put("domain", "other.example.net");
        assertThrows(IOException.class, () -> ProfileStore.validate(p));
        p.getJSONObject("udp").put("domain", "vpn.example.net").put("port", 8443);
        assertThrows(IOException.class, () -> ProfileStore.validate(p));
        p.remove("udp");
        assertThrows(IOException.class, () -> ProfileStore.validate(p));
        s.put("transportMode", "https"); ProfileStore.validate(p);
    }
    @Test public void importSizeLimitHandlesStreamingInputAndClosesIt() throws Exception {
        final boolean[] closed = {false};
        InputStream tooLarge = new ByteArrayInputStream(new byte[1_048_577]) {
            @Override public void close() { closed[0] = true; }
        };
        assertThrows(IOException.class, () -> ProfileStore.read(tooLarge));
        assertTrue(closed[0]);
        assertEquals("profile", ProfileStore.read(new ByteArrayInputStream("profile".getBytes(StandardCharsets.UTF_8))));
    }
}
