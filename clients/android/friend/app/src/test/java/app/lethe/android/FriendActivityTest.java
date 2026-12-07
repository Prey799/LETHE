package app.lethe.android;

import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import java.io.File;
import java.io.FileOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;

/** UI-only Android 16 checks; these tests never activate or connect to a real server. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class FriendActivityTest {
    @After public void resetSession(){
        LetheVpnService.connected=false;LetheVpnService.busy=false;
        LetheVpnService.status="НЕ ПОДКЛЮЧЕНО";LetheVpnService.detail="Готов к подключению";
        new File(RuntimeEnvironment.getApplication().getNoBackupFilesDir(),"profile.enc").delete();
    }
    private static TextView findText(View view,String value){
        if(view instanceof TextView && value.contentEquals(((TextView)view).getText()))return (TextView)view;
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int i=0;i<group.getChildCount();i++){TextView found=findText(group.getChildAt(i),value);if(found!=null)return found;}}
        return null;
    }
    private static void visibleButtons(View view,List<Button> result){
        if(view.getVisibility()!=View.VISIBLE)return;
        if(view instanceof Button)result.add((Button)view);
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int i=0;i<group.getChildCount();i++)visibleButtons(group.getChildAt(i),result);}
    }
    private static void assertNoAdministration(MainActivity activity){
        View root=activity.getWindow().getDecorView();
        for(String forbidden:new String[]{"Настройки","Деплой","Импорт профиля","Разблокировать"})assertNull(forbidden+" must not exist in friend UI",findText(root,forbidden));
    }

    @Test public void unactivatedClientOnlyOffersEightDigitActivation(){
        try(ActivityController<MainActivity> controller=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity activity=controller.get();Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertNoAdministration(activity);
            assertEquals(View.VISIBLE,activity.findViewById(R.id.activation_panel).getVisibility());
            assertEquals(View.GONE,activity.findViewById(R.id.connection_panel).getVisibility());
            EditText code=activity.findViewById(R.id.activation_code);Button activate=activity.findViewById(R.id.activation_button);
            assertFalse(activate.isEnabled());code.setText("123");assertFalse(activate.isEnabled());
            code.setText("01234567");assertEquals("01234567",code.getText().toString());assertTrue(activate.isEnabled());
            code.setText("123456789");assertTrue(code.length()<=8);
            List<Button> buttons=new ArrayList<>();visibleButtons(activity.getWindow().getDecorView(),buttons);
            assertEquals(1,buttons.size());assertSame(activate,buttons.get(0));
            assertFalse(LetheVpnService.connected);
        }
    }

    @Test public void activatedClientHasOneConnectDisconnectButton() throws Exception {
        // UI presence only; no test tries to decrypt this sentinel or start a VPN.
        File sentinel=new File(RuntimeEnvironment.getApplication().getNoBackupFilesDir(),"profile.enc");
        try(FileOutputStream out=new FileOutputStream(sentinel)){out.write(1);}
        try(ActivityController<MainActivity> controller=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity activity=controller.get();Shadows.shadowOf(Looper.getMainLooper()).idle();assertNoAdministration(activity);
            assertEquals(View.GONE,activity.findViewById(R.id.activation_panel).getVisibility());
            assertEquals(View.VISIBLE,activity.findViewById(R.id.connection_panel).getVisibility());
            Button toggle=activity.findViewById(R.id.connection_button);
            assertEquals("Подключить",toggle.getText().toString());
            List<Button> buttons=new ArrayList<>();visibleButtons(activity.getWindow().getDecorView(),buttons);
            assertEquals(1,buttons.size());assertSame(toggle,buttons.get(0));
            LetheVpnService.connected=true;LetheVpnService.status="ПОДКЛЮЧЕНО";
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            assertEquals("Отключить",toggle.getText().toString());assertTrue(toggle.isEnabled());
        }
    }
}
