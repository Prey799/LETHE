package app.lethe.android;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;

/** Android 16 startup smoke checks. No profile unlock, VPN or SSH operation occurs. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class MainActivitySmokeTest {
    private static TextView findText(View view, String expected) {
        if (view instanceof TextView && expected.contentEquals(((TextView) view).getText())) return (TextView) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i=0; i<group.getChildCount(); i++) {
                TextView found = findText(group.getChildAt(i), expected);
                if (found != null) return found;
            }
        }
        return null;
    }
    private static Button button(MainActivity activity, String label) {
        TextView found = findText(activity.getWindow().getDecorView(), label);
        assertNotNull(label + " must be visible", found);
        assertTrue(label + " must be a button", found instanceof Button);
        return (Button) found;
    }

    @Test public void firstLaunchShowsBrandAndLockedProfileWithoutStartingVpn() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertNotNull(findText(activity.getWindow().getDecorView(), "LETHE · Android"));
            assertFalse(button(activity, "Подключить").isEnabled());
            assertFalse(button(activity, "Отключить").isEnabled());
            assertTrue(button(activity, "Настройки").isEnabled());
            assertFalse(button(activity, "Деплой").isEnabled());
            AlertDialog unlock = ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull("First launch must request the transfer key", unlock);
            assertTrue(unlock.isShowing());
            assertEquals("Разблокировать", unlock.getButton(Dialog.BUTTON_POSITIVE).getText().toString());
            assertFalse(LetheVpnService.connected);
            assertFalse(DeployService.busy);
        }
    }

    @Test public void postponedUnlockStillAllowsChoosingAProfileDocument() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            AlertDialog unlock = ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(unlock);
            unlock.getButton(Dialog.BUTTON_NEGATIVE).performClick();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse(unlock.isShowing());
            assertTrue(button(activity, "Импорт профиля").performClick());
            Intent picker = Shadows.shadowOf(activity).getNextStartedActivityForResult().intent;
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.getAction());
            assertTrue(picker.hasCategory(Intent.CATEGORY_OPENABLE));
            assertEquals("*/*", picker.getType());
            assertFalse(LetheVpnService.connected);
        }
    }
}
