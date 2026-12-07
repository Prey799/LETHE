package app.lethe.android;

import org.json.JSONObject;
import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import static org.junit.Assert.*;

/** Synthetic protocol fixtures; no user profile or network calls. */
public class ActivationClientTest {
    private static final String DEVICE="abcdef0123456789".repeat(4);
    private static final String TOKEN="test_access_token_".repeat(3);
    private static JSONObject response()throws Exception{
        JSONObject settings=new JSONObject().put("vpsIp","192.0.2.10").put("vpsDomain","vpn.example.org")
            .put("exitIp","").put("tunMtu",1400).put("healthFailLimit",5).put("transportMode","https").put("udpPort",443)
            .put("sshPassword","must_be_removed");
        JSONObject profile=new JSONObject().put("schemaVersion",1).put("settings",settings)
            .put("proxyUrl","https://friend:p%40ssword@vpn.example.org:443")
            .put("ssh",new JSONObject().put("password","must_be_removed"));
        return new JSONObject().put("status","activated").put("profile",profile)
            .put("access",new JSONObject().put("id","test_access_id").put("token",TOKEN).put("deviceId","untrusted"));
    }
    @Test public void acceptedProfileContainsOnlyVpnAndLocalActivation()throws Exception{
        JSONObject clean=ActivationClient.acceptedProfile(response(),DEVICE,"vpn.example.org");
        assertFalse(clean.has("ssh"));assertFalse(clean.getJSONObject("settings").has("sshPassword"));
        assertEquals(4,clean.length());
        assertEquals("https://friend:p%40ssword@vpn.example.org:443",clean.getString("proxyUrl"));
        assertEquals(DEVICE,clean.getJSONObject("activation").getString("deviceId"));
        assertEquals(TOKEN,clean.getJSONObject("activation").getString("token"));
        ProfileStore.validate(clean);
    }
    @Test public void activationCannotReplaceServerDomain()throws Exception{
        assertThrows(IOException.class,()->ActivationClient.acceptedProfile(response(),DEVICE,"other.example.org"));
    }
    @Test public void onlyActivatedResponseIsAccepted()throws Exception{
        JSONObject r=response().put("status","revoked");
        assertThrows(IOException.class,()->ActivationClient.acceptedProfile(r,DEVICE,"vpn.example.org"));
    }
    @Test public void badAccessTokenAndDeviceIdAreRejected()throws Exception{
        JSONObject r=response();r.getJSONObject("access").put("token","short");
        assertThrows(IOException.class,()->ActivationClient.acceptedProfile(r,DEVICE,"vpn.example.org"));
        assertThrows(IOException.class,()->ActivationClient.acceptedProfile(response(),"wrong_device","vpn.example.org"));
    }
    @Test public void vpnProfileWithoutActivationCannotBeStored()throws Exception{
        JSONObject p=ActivationClient.acceptedProfile(response(),DEVICE,"vpn.example.org");p.remove("activation");
        assertThrows(IOException.class,()->ProfileStore.validate(p));
    }
    @Test public void corruptedOrMismatchedUdpProfileIsRejected()throws Exception{
        JSONObject r=response(),p=r.getJSONObject("profile");p.getJSONObject("settings").put("transportMode","udp-h3");
        p.put("udp",new JSONObject().put("domain","other.example.org").put("port",443).put("password","a".repeat(40)));
        assertThrows(IOException.class,()->ActivationClient.acceptedProfile(r,DEVICE,"vpn.example.org"));
    }
    @Test public void endpointCannotCarrySecretsOrDowngradeTls()throws Exception{
        assertEquals("vpn.example.org",ActivationClient.checkedEndpoint("https://vpn.example.org/lethe-access/v1").getHost());
        for(String value:new String[]{"http://vpn.example.org/lethe-access/v1","https://admin:secret@vpn.example.org/lethe-access/v1",
            "https://vpn.example.org:8443/lethe-access/v1","https://vpn.example.org/wrong","https://vpn.example.org/lethe-access/v1?token=x",
            "https://vpn.example.org/lethe-access/v1#fragment","https://vpn.example.org/lethe-access/v1/"}){
            assertThrows(value,IOException.class,()->ActivationClient.checkedEndpoint(value));
        }
    }
    @Test public void networkResponseIsBoundedBeforeJsonParsing()throws Exception{
        assertEquals("hello",ActivationClient.readBounded(new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)),5));
        assertThrows(IOException.class,()->ActivationClient.readBounded(new ByteArrayInputStream(new byte[4097]),4096));
    }
    @Test public void delayedStatusCannotMatchAnotherActivation()throws Exception{
        JSONObject first=new JSONObject().put("id","access_001").put("token",TOKEN).put("deviceId",DEVICE);
        assertTrue(ProfileStore.sameActivation(first,new JSONObject(first.toString())));
        for(String field:new String[]{"id","token","deviceId"}){
            JSONObject newer=new JSONObject(first.toString()).put(field,"different");
            assertFalse(ProfileStore.sameActivation(first,newer));
        }
        assertFalse(ProfileStore.sameActivation(new JSONObject(),new JSONObject()));
    }
}
