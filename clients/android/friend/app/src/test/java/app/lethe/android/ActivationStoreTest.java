package app.lethe.android;

import android.content.Context;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=36)
public class ActivationStoreTest {
    private final Context context=RuntimeEnvironment.getApplication();
    @After public void clean(){
        context.getSharedPreferences("lethe-activation-device",Context.MODE_PRIVATE).edit().clear().commit();
        new ProfileStore(context).clear();ActivationStore.clearError();
    }
    @Test public void deviceIdPersistsAcrossRetriesAndProfileRemoval()throws Exception{
        String first=ActivationStore.getDeviceId(context);assertTrue(first.matches("[0-9a-f]{64}"));
        assertEquals(first,ActivationStore.getDeviceId(context));
        new ProfileStore(context).clear();assertEquals(first,ActivationStore.getDeviceId(context));
        assertFalse(context.getSharedPreferences("lethe-activation-device",Context.MODE_PRIVATE).contains("code"));
    }
    @Test public void invalidSavedDeviceIdIsReplacedBeforeActivation()throws Exception{
        context.getSharedPreferences("lethe-activation-device",Context.MODE_PRIVATE).edit().putString("id","broken").commit();
        String fixed=ActivationStore.getDeviceId(context);assertTrue(fixed.matches("[0-9a-f]{64}"));assertEquals(fixed,ActivationStore.getDeviceId(context));
    }
    @Test public void corruptedProfileReturnsToActivationWithoutLosingDeviceId()throws Exception{
        String deviceId=ActivationStore.getDeviceId(context);ProfileStore store=new ProfileStore(context);
        try(FileOutputStream out=new FileOutputStream(new File(context.getNoBackupFilesDir(),"profile.enc"))){out.write(new byte[]{1,2,3});}
        assertTrue(store.exists());assertThrows(IOException.class,store::load);assertFalse(store.exists());
        assertFalse(ActivationStore.error().isEmpty());assertEquals(deviceId,ActivationStore.getDeviceId(context));
    }
    @Test public void deviceMismatchStopsAccessBeforeAnyNetworkRequest()throws Exception{
        String local=ActivationStore.getDeviceId(context);
        String different=local.startsWith("0")?"1"+local.substring(1):"0"+local.substring(1);
        JSONObject profile=new JSONObject().put("activation",new JSONObject().put("id","test_access_id")
            .put("token","a".repeat(40)).put("deviceId",different));
        assertThrows(ActivationClient.InactiveException.class,()->ActivationClient.ensureActive(context,profile));
        assertEquals(local,ActivationStore.getDeviceId(context));
    }
}
