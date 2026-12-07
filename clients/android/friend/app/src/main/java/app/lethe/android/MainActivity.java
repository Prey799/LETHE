package app.lethe.android;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Public client: activation first, then exactly one connection control. */
public final class MainActivity extends Activity {
    private static final int BG=0xff02050d,CARD=0xff0b1525,WHITE=0xffecf3f9,MUTED=0xffabc1dc,TEAL=0xff58d6d8,RED=0xffd16788;
    private static final int VPN_REQUEST=100,NOTIFICATION_REQUEST=101;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private ProfileStore store;
    private LinearLayout activationPanel,connectionPanel;
    private EditText code;
    private TextView activationMessage,state,detail;
    private Button activate,connection;
    private boolean permissionPending;
    private boolean wasActivating;
    private final Runnable tick=new Runnable(){@Override public void run(){refresh();handler.postDelayed(this,700);}};

    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);store=new ProfileStore(this);
        getWindow().setStatusBarColor(BG);getWindow().setNavigationBarColor(BG);
        LinearLayout root=column();root.setPadding(dp(22),dp(20),dp(22),dp(28));
        root.setOnApplyWindowInsetsListener((v,insets)->{v.setPadding(dp(22),dp(20)+insets.getSystemWindowInsetTop(),dp(22),dp(28)+insets.getSystemWindowInsetBottom());return insets;});
        ScrollView page=new ScrollView(this);page.setFillViewport(true);page.setBackgroundColor(BG);page.addView(root);setContentView(page);
        ImageView banner=new ImageView(this);banner.setImageResource(R.drawable.lethe_header);banner.setAdjustViewBounds(true);banner.setScaleType(ImageView.ScaleType.FIT_CENTER);banner.setContentDescription("LETHE");root.addView(banner,match());
        TextView brand=text("LETHE",16,MUTED);brand.setPadding(0,dp(16),0,dp(24));root.addView(brand);

        activationPanel=column();activationPanel.setId(R.id.activation_panel);root.addView(activationPanel,match());
        LinearLayout card=card(activationPanel);
        TextView heading=text("Активация",26,TEAL);heading.setTypeface(null,Typeface.BOLD);card.addView(heading);
        TextView explanation=text("Введите одноразовый код из 8 цифр, который вам передал владелец LETHE.",16,MUTED);explanation.setPadding(0,dp(12),0,dp(22));card.addView(explanation);
        code=new EditText(this);code.setId(R.id.activation_code);code.setInputType(InputType.TYPE_CLASS_NUMBER);code.setSingleLine(true);code.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8)});code.setTextSize(26);code.setLetterSpacing(0.15f);code.setTextColor(WHITE);code.setHintTextColor(MUTED);code.setHint("00000000");code.setContentDescription("Восьмизначный код активации");code.setPadding(dp(16),dp(14),dp(16),dp(14));code.setBackground(shape(0xff121f32));code.setSaveEnabled(false);code.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);card.addView(code,match());
        activationMessage=text("Код нужен только при первом запуске на этом устройстве.",13,MUTED);activationMessage.setId(R.id.activation_message);activationMessage.setPadding(0,dp(16),0,dp(12));card.addView(activationMessage);
        activate=button("Активировать",TEAL,this::activate);activate.setId(R.id.activation_button);activate.setEnabled(false);activationPanel.addView(activate,new LinearLayout.LayoutParams(-1,dp(58)));
        code.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int st,int count,int after){}public void onTextChanged(CharSequence s,int st,int before,int count){if(!ActivationStore.busy())ActivationStore.clearError();refresh();}public void afterTextChanged(Editable e){}});

        connectionPanel=column();connectionPanel.setId(R.id.connection_panel);root.addView(connectionPanel,match());
        LinearLayout status=card(connectionPanel);state=text("ГОТОВО К ПОДКЛЮЧЕНИЮ",23,TEAL);state.setTypeface(null,Typeface.BOLD);state.setId(R.id.connection_state);status.addView(state);detail=text("Активация завершена",15,MUTED);detail.setPadding(0,dp(12),0,0);status.addView(detail);
        connection=button("Подключить",TEAL,this::toggleConnection);connection.setId(R.id.connection_button);connectionPanel.addView(connection,new LinearLayout.LayoutParams(-1,dp(64)));
        TextView note=text("VPN продолжит работать, если закрыть окно. Отключить его можно этой кнопкой или через уведомление LETHE.",13,MUTED);note.setPadding(0,dp(18),0,0);connectionPanel.addView(note);
        refresh();
    }
    @Override protected void onResume(){super.onResume();handler.removeCallbacks(tick);handler.post(tick);}
    @Override protected void onPause(){handler.removeCallbacks(tick);super.onPause();}
    @Override protected void onDestroy(){handler.removeCallbacks(tick);super.onDestroy();}
    private void activate(){
        String value=code.getText().toString();
        if(!value.matches("[0-9]{8}")||ActivationStore.busy())return;
        InputMethodManager keyboard=getSystemService(InputMethodManager.class);if(keyboard!=null)keyboard.hideSoftInputFromWindow(code.getWindowToken(),0);
        if(ActivationStore.begin(this,value)){wasActivating=true;code.setText("");refresh();}
    }
    private void refresh(){
        if(store==null||connectionPanel==null)return;
        boolean activated=store.exists(),activating=ActivationStore.busy();
        activationPanel.setVisibility(activated?View.GONE:View.VISIBLE);connectionPanel.setVisibility(activated?View.VISIBLE:View.GONE);
        if(!activated){
            code.setEnabled(!activating);activate.setEnabled(!activating&&code.getText().toString().matches("[0-9]{8}"));activate.setText(activating?"Активация…":"Активировать");
            String error=ActivationStore.error();activationMessage.setText(activating?"Проверяю код…":error.isEmpty()?"Код нужен только при первом запуске на этом устройстве.":error);activationMessage.setTextColor(error.isEmpty()?MUTED:RED);
        }else{
            if(wasActivating){wasActivating=false;code.setText("");}
            boolean running=LetheVpnService.connected,working=LetheVpnService.busy;
            connection.setEnabled(!permissionPending);
            connection.setText(running||working?"Отключить":"Подключить");
            connection.setBackgroundTintList(android.content.res.ColorStateList.valueOf(running||working?0xff813946:0xff147b6f));connection.setTextColor(WHITE);
            if(running){state.setText("ПОДКЛЮЧЕНО");state.setTextColor(TEAL);detail.setText("Защищённое подключение работает");}
            else if(working){state.setText(LetheVpnService.status);state.setTextColor(TEAL);detail.setText(LetheVpnService.detail);}
            else if(LetheVpnService.status.startsWith("ОШИБКА")){state.setText("НЕ УДАЛОСЬ ПОДКЛЮЧИТЬСЯ");state.setTextColor(RED);detail.setText(LetheVpnService.detail);}
            else{state.setText("ГОТОВО К ПОДКЛЮЧЕНИЮ");state.setTextColor(TEAL);detail.setText("Нажмите кнопку, чтобы включить VPN");}
        }
    }
    private void toggleConnection(){
        if(LetheVpnService.connected||LetheVpnService.busy){startService(new Intent(this,LetheVpnService.class).setAction(LetheVpnService.DISCONNECT));return;}
        if(!store.exists()||permissionPending)return;
        permissionPending=true;refresh();
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},NOTIFICATION_REQUEST);return;}
        prepareVpn();
    }
    private void prepareVpn(){Intent permission=VpnService.prepare(this);if(permission!=null)startActivityForResult(permission,VPN_REQUEST);else startVpn();}
    private void startVpn(){permissionPending=false;startForegroundService(new Intent(this,LetheVpnService.class).setAction(LetheVpnService.CONNECT));handler.postDelayed(this::refresh,200);}
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] results){super.onRequestPermissionsResult(request,permissions,results);if(request==NOTIFICATION_REQUEST)prepareVpn();}
    @Override protected void onActivityResult(int request,int result,Intent data){super.onActivityResult(request,result,data);if(request==VPN_REQUEST){permissionPending=false;if(result==RESULT_OK)startVpn();else{LetheVpnService.detail="Android не разрешил подключение. Нажмите «Подключить», чтобы повторить.";refresh();}}}
    private LinearLayout column(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);return l;}
    private LinearLayout card(LinearLayout root){LinearLayout c=column();c.setPadding(dp(20),dp(24),dp(20),dp(24));c.setBackground(shape(CARD));LinearLayout.LayoutParams p=match();p.bottomMargin=dp(18);root.addView(c,p);return c;}
    private TextView text(String value,int size,int color){TextView t=new TextView(this);t.setText(value);t.setTextSize(size);t.setTextColor(color);return t;}
    private Button button(String label,int color,Runnable action){Button b=new Button(this);b.setText(label);b.setTextColor(BG);b.setTextSize(18);b.setAllCaps(false);b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(color));b.setOnClickListener(v->action.run());return b;}
    private GradientDrawable shape(int color){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(18));return d;}
    private LinearLayout.LayoutParams match(){return new LinearLayout.LayoutParams(-1,-2);}
    private int dp(int x){return (int)(x*getResources().getDisplayMetrics().density+0.5f);}
}
