package app.lethe.android;

import org.json.JSONObject;
import org.junit.Test;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.Assert.*;

/** Transport is fake: these tests never open a socket or invoke a remote shell. */
public final class DeployManagerTest {
    private static JSONObject profile() throws Exception {
        return new JSONObject().put("settings", new JSONObject().put("vpsDomain", "vpn.example.net")
                .put("vpsIp", "192.0.2.20").put("exitIp", "192.0.2.20").put("udpPort", 443))
                .put("proxyUrl", "https://test%2Bname:pa%3Ass%2Bword@vpn.example.net:443")
                .put("udp", new JSONObject().put("domain", "vpn.example.net").put("port", 443)
                        .put("password", "12345678901234567890123456789012_ABC"))
                .put("ssh", new JSONObject().put("sshHost", "192.0.2.20").put("sshPort", 22)
                        .put("sshUser", "root").put("authMode", "password").put("sshPassword", "test-only-ssh-secret")
                        .put("hostFingerprint", "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").put("email", ""));
    }
    private static JSONObject installed() throws Exception {
        return new JSONObject().put("status", "installed").put("managed", true).put("running", true)
                .put("udpInstalled", true).put("udpRunning", true).put("removable", true).put("message", "OK");
    }
    private static JSONObject plan() throws Exception {
        return new JSONObject().put("status", "removal_ready").put("domain", "vpn.example.net")
                .put("planToken", repeat('a', 64)).put("message", "Verified plan");
    }
    private static String repeat(char c, int count) { char[] chars = new char[count]; java.util.Arrays.fill(chars, c); return new String(chars); }

    private static final class FakeRemote implements DeployManager.Remote {
        final List<String> commands = new ArrayList<>();
        final List<String> uploads = new ArrayList<>();
        JSONObject hostResult;
        JSONObject response;
        int exit = 0;
        boolean closed;
        boolean failMkdir;
        @Override public JSONObject connect(JSONObject ssh) { return hostResult; }
        @Override public int execute(String command, int timeout, DeployManager.Lines lines) throws Exception {
            commands.add(command);
            if (command.startsWith("umask")) return failMkdir ? 1 : 0;
            if (command.contains("/bin/sh ")) {
                if (lines != null && response != null) lines.onLine(new JSONObject(response.toString()).put("event", "result").toString());
                return exit;
            }
            return 0;
        }
        @Override public void upload(byte[] data, String path) { uploads.add(path); }
        @Override public void close() { closed = true; }
    }
    private static final class Harness {
        final JSONObject profile;
        final ArrayDeque<FakeRemote> remotes = new ArrayDeque<>();
        final DeployManager manager;
        long now = 1000;
        Harness() throws Exception {
            profile = profile();
            manager = new DeployManager(profile, name -> "fixture".getBytes(StandardCharsets.UTF_8), remotes::remove, () -> now);
        }
        FakeRemote response(JSONObject result) { FakeRemote remote = new FakeRemote(); remote.response = result; remotes.add(remote); return remote; }
        JSONObject execute(String action) throws Exception { return manager.execute(action, null, null); }
    }

    @Test public void unknownHostNeverUploadsOrRunsCommands() throws Exception {
        Harness h = new Harness();
        FakeRemote r = h.response(null);
        r.hostResult = new JSONObject().put("status", "host_key_required");
        assertEquals("host_key_required", h.execute("status").getString("status"));
        assertTrue(r.commands.isEmpty()); assertTrue(r.uploads.isEmpty()); assertTrue(r.closed);
    }
    @Test public void changedHostNeverUploadsOrRunsCommands() throws Exception {
        Harness h = new Harness();
        FakeRemote r = h.response(null);
        r.hostResult = new JSONObject().put("status", "host_key_mismatch");
        assertEquals("host_key_mismatch", h.execute("status").getString("status"));
        assertTrue(r.commands.isEmpty()); assertTrue(r.closed);
    }
    @Test public void installationRequiresFreshCheckAndUnchangedSettings() throws Exception {
        Harness h = new Harness();
        assertThrows(IllegalStateException.class, () -> h.execute("auto-install"));
        h.response(installed()); h.execute("status");
        h.now += 300001;
        assertThrows(IllegalStateException.class, () -> h.execute("auto-install"));
        h.response(installed()); h.execute("status");
        h.profile.getJSONObject("settings").put("vpsIp", "192.0.2.21");
        assertThrows(IllegalStateException.class, () -> h.execute("auto-install"));
        assertTrue(h.remotes.isEmpty());
    }
    @Test public void installationRejectsForeignServer() throws Exception {
        Harness h = new Harness();
        h.response(installed().put("managed", false)); h.execute("status");
        assertThrows(IllegalStateException.class, () -> h.execute("auto-install"));
    }
    @Test public void udpNeedsExplicitConfirmationThenAllowsFreshTcpPlan() throws Exception {
        Harness h = new Harness();
        h.response(installed()); h.execute("status");
        assertThrows(IllegalStateException.class, () -> h.execute("udp-remove"));
        FakeRemote udp = h.response(new JSONObject().put("status", "udp_absent").put("udpInstalled", false));
        h.manager.execute("udp-remove", new JSONObject().put("udpConfirmed", true), null);
        assertTrue(udp.commands.stream().anyMatch(x -> x.contains(" udp-remove ")));
        h.response(plan());
        assertEquals("removal_ready", h.execute("remove-plan").getString("status"));
    }
    @Test public void tcpRemovalRequiresExactFreshPlanAndCannotReplay() throws Exception {
        Harness h = new Harness();
        JSONObject approval = new JSONObject().put("planToken", repeat('a', 64)).put("confirmDomain", "vpn.example.net");
        assertThrows(IllegalStateException.class, () -> h.manager.execute("remove", approval, null));
        h.response(plan()); h.execute("remove-plan");
        JSONObject wrong = new JSONObject(approval.toString()).put("confirmDomain", "other.example.net");
        assertThrows(IllegalArgumentException.class, () -> h.manager.execute("remove", wrong, null));
        FakeRemote removal = h.response(new JSONObject().put("status", "removed"));
        assertEquals("removed", h.manager.execute("remove", approval, null).getString("status"));
        assertTrue(removal.uploads.stream().anyMatch(x -> x.endsWith("/request.json")));
        assertThrows(IllegalStateException.class, () -> h.manager.execute("remove", approval, null));
    }
    @Test public void stalePlanIsRefusedBeforeNetwork() throws Exception {
        Harness h = new Harness(); h.response(plan()); h.execute("remove-plan"); h.now += 300001;
        JSONObject approval = new JSONObject().put("planToken", repeat('a', 64)).put("confirmDomain", "vpn.example.net");
        assertThrows(IllegalStateException.class, () -> h.manager.execute("remove", approval, null));
    }
    @Test public void absentResultCannotClaimSuccessAndStageIsCleaned() throws Exception {
        Harness h = new Harness(); FakeRemote r = h.response(null);
        assertThrows(java.io.IOException.class, () -> h.execute("status"));
        assertTrue(r.commands.stream().anyMatch(x -> x.contains("rmdir -- /tmp/lethe-")));
        assertTrue(r.closed);
    }
    @Test public void failedStageCreationDoesNotDeleteAPathWeDidNotCreate() throws Exception {
        Harness h = new Harness(); FakeRemote r = h.response(null); r.failMkdir = true;
        assertThrows(java.io.IOException.class, () -> h.execute("status"));
        assertEquals(1, r.commands.size()); assertTrue(r.uploads.isEmpty()); assertTrue(r.closed);
    }
    @Test public void installationCredentialsDecodeExactlyAndPreservePlus() throws Exception {
        JSONObject p = profile(); JSONObject request = DeployManager.installationPayload(p);
        assertEquals("test+name", request.getString("vpnUser"));
        assertEquals("pa:ss+word", request.getString("vpnPassword"));
        p.put("proxyUrl", "https://user:p+q@vpn.example.net:443");
        assertEquals("p+q", DeployManager.installationPayload(p).getString("vpnPassword"));
        p.getJSONObject("udp").put("domain", "wrong.example.net");
        assertThrows(IllegalArgumentException.class, () -> DeployManager.installationPayload(p));
    }
    @Test public void configurationHashIgnoresObjectOrderButDetectsSecretsChanged() throws Exception {
        JSONObject a = new JSONObject().put("settings", new JSONObject().put("a", 1).put("b", 2));
        JSONObject b = new JSONObject().put("settings", new JSONObject().put("b", 2).put("a", 1));
        assertEquals(DeployManager.configurationKey(a), DeployManager.configurationKey(b));
        b.put("secret", "changed"); assertNotEquals(DeployManager.configurationKey(a), DeployManager.configurationKey(b));
    }
    @Test public void progressRedactsCredentials() throws Exception {
        JSONObject p = profile();
        String redacted = DeployManager.redact("test-only-ssh-secret pa:ss+word https://test:other@vpn.example.net", p);
        assertFalse(redacted.contains("test-only-ssh-secret")); assertFalse(redacted.contains("pa:ss+word"));
        assertFalse(redacted.contains("test:other"));
    }
    @Test public void pinRepositoryAcceptsOnlyExactSha256OfActualKey() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            byte[] type = "ssh-ed25519".getBytes(StandardCharsets.US_ASCII);
            output.writeInt(type.length); output.write(type); output.writeInt(32); output.write(new byte[32]);
        }
        byte[] key = bytes.toByteArray();
        String fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(key));
        SshDeployTransport.PinRepository pinned = new SshDeployTransport.PinRepository(fingerprint);
        assertEquals(com.jcraft.jsch.HostKeyRepository.OK, pinned.check("example", key));
        assertTrue(pinned.accepted);
        SshDeployTransport.PinRepository unpinned = new SshDeployTransport.PinRepository("");
        assertEquals(com.jcraft.jsch.HostKeyRepository.NOT_INCLUDED, unpinned.check("example", key));
        assertFalse(unpinned.accepted); assertEquals(fingerprint, unpinned.observed);
        SshDeployTransport.PinRepository changed = new SshDeployTransport.PinRepository("SHA256:" + repeat('A', 43));
        assertEquals(com.jcraft.jsch.HostKeyRepository.CHANGED, changed.check("example", key)); assertFalse(changed.accepted);
    }
}
