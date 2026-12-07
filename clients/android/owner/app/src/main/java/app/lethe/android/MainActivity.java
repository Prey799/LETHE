package app.lethe.android;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.VpnService;
import android.os.*;
import android.text.*;
import android.text.method.PasswordTransformationMethod;
import android.view.*;
import android.widget.*;
import org.json.JSONObject;
import java.net.URI;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;

public final class MainActivity extends Activity {
    private static final int BG=0xff02050d,CARD=0xff0b1525,WHITE=0xffecf3f9,MUTED=0xffabc1dc,TEAL=0xff58d6d8,RED=0xffd16788;
    private static final int VPN_REQUEST=100,IMPORT_REQUEST=101;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private ProfileStore store;
    private TextView state,detail,traffic,profileLabel;
    private Button connect,disconnect,settings,deploy;
    private AlertDialog deployDialog;
    private TextView deployState,deployLog;
    private Button checkServer,installServer,removeServer,closeDeploy;
    private JSONObject lastServer;
    private int handledRevision;
    private boolean removingAll;
    private boolean removeTcpAfterUdp;
    private long lastRx,lastTx,lastTime;
    private final Runnable tick=new Runnable(){public void run(){refresh();handler.postDelayed(this,1000);}};

    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);store=new ProfileStore(this);
        getWindow().setStatusBarColor(BG);getWindow().setNavigationBarColor(BG);
        LinearLayout root=column();root.setPadding(dp(20),dp(16),dp(20),dp(24));
        root.setOnApplyWindowInsetsListener((v,insets)->{v.setPadding(dp(20),dp(16)+insets.getSystemWindowInsetTop(),dp(20),dp(24)+insets.getSystemWindowInsetBottom());return insets;});
        ScrollView page=new ScrollView(this);page.setFillViewport(true);page.setBackgroundColor(BG);page.addView(root);setContentView(page);
        ImageView banner=new ImageView(this);banner.setImageResource(R.drawable.lethe_header);banner.setAdjustViewBounds(true);banner.setScaleType(ImageView.ScaleType.FIT_CENTER);root.addView(banner,new LinearLayout.LayoutParams(-1,-2));
        TextView title=text("LETHE · Android",14,MUTED);title.setPadding(0,dp(10),0,dp(16));root.addView(title);
        LinearLayout statusCard=card(root);state=text("НЕ ПОДКЛЮЧЕНО",23,RED);state.setTypeface(null,Typeface.BOLD);statusCard.addView(state);detail=text("Готов к подключению",14,MUTED);space(statusCard,10);statusCard.addView(detail);
        LinearLayout flow=card(root);flow.addView(text("ПОТОКИ ЛЕТЫ",13,WHITE));space(flow,10);traffic=text("↓ —             ↑ —",21,TEAL);flow.addView(traffic);
        connect=button("Подключить",0xff147b6f,()->prepareVpn());disconnect=button("Отключить",0xff813946,()->stopVpn());row(root,connect,disconnect);
        settings=button("Настройки",0xff2b3a5c,()->showSettings());deploy=button("Деплой",0xff2b3a5c,()->showDeploy());row(root,settings,deploy);
        profileLabel=text("",13,MUTED);profileLabel.setPadding(0,dp(16),0,dp(10));root.addView(profileLabel);
        Button importProfile=button("Импорт профиля",0xff172238,()->chooseImport());root.addView(importProfile,match());
        TextView note=text("При закрытии окна VPN продолжает работать. Отключить его можно здесь или из уведомления LETHE.",12,MUTED);note.setPadding(0,dp(16),0,0);root.addView(note);
        root.addView(text("HTTPS/TCP передаёт TCP и DNS. Для игр и других приложений с UDP выберите UDP/HTTP3 в настройках.",12,MUTED));
        if(!store.exists())handler.post(()->unlockAsset());
    }
    @Override protected void onResume(){super.onResume();handler.post(tick);}
    @Override protected void onPause(){handler.removeCallbacks(tick);super.onPause();}
    @Override protected void onDestroy(){handler.removeCallbacks(tick);io.shutdown();super.onDestroy();}
    private void refresh(){
        if(state==null)return;
        state.setText(LetheVpnService.status);state.setTextColor(LetheVpnService.connected?TEAL:RED);detail.setText(LetheVpnService.detail);
        boolean occupied=LetheVpnService.busy||LetheVpnService.connected||DeployService.busy;
        connect.setEnabled(store.exists()&&!occupied);disconnect.setEnabled(LetheVpnService.busy||LetheVpnService.connected);settings.setEnabled(!occupied);deploy.setEnabled(store.exists()&&!LetheVpnService.busy&&!LetheVpnService.connected);
        long now=System.currentTimeMillis(),rx=LetheVpnService.downloaded,tx=LetheVpnService.uploaded;
        double seconds=lastTime==0?1:Math.max(0.001,(now-lastTime)/1000.0);
        if(LetheVpnService.connected)traffic.setText(String.format(Locale.ROOT,"↓ %.2f   ↑ %.2f Мбит/с\n%s / %s",Math.max(0,rx-lastRx)*8/seconds/1e6,Math.max(0,tx-lastTx)*8/seconds/1e6,bytes(rx),bytes(tx)));
        else traffic.setText("↓ —             ↑ —");lastTime=now;lastRx=rx;lastTx=tx;
        profileLabel.setText(store.exists()?"Профиль сохранён на этом телефоне":"Разблокируйте перенесённый профиль или импортируйте файл");
        if(deployDialog!=null&&deployDialog.isShowing())refreshDeploy();
    }
    private static String bytes(long n){return n>=1048576?String.format(Locale.ROOT,"%.1f МиБ",n/1048576.0):String.format(Locale.ROOT,"%.1f КиБ",n/1024.0);}
    private void prepareVpn(){
        if(DeployService.busy)return;
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},102);
        Intent permission=VpnService.prepare(this);if(permission!=null)startActivityForResult(permission,VPN_REQUEST);else startVpn();
    }
    private void startVpn(){startForegroundService(new Intent(this,LetheVpnService.class).setAction(LetheVpnService.CONNECT));handler.postDelayed(this::refresh,200);}
    private void stopVpn(){startService(new Intent(this,LetheVpnService.class).setAction(LetheVpnService.DISCONNECT));}
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==VPN_REQUEST){if(result==RESULT_OK)startVpn();else toast("Android не разрешил VPN-подключение");}
        if(request==IMPORT_REQUEST&&result==RESULT_OK&&data!=null&&data.getData()!=null){
            try{unlock(ProfileStore.read(getContentResolver().openInputStream(data.getData())),false);}catch(Exception e){error("Не удалось прочитать файл профиля");}
        }
    }
    private void chooseImport(){
        if(LetheVpnService.busy||LetheVpnService.connected||DeployService.busy){toast("Сначала отключите VPN и дождитесь операции");return;}
        Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");startActivityForResult(i,IMPORT_REQUEST);
    }
    private void unlockAsset(){try{unlock(ProfileStore.read(getAssets().open("bootstrap.lethe")),true);}catch(Exception e){toast("Выберите зашифрованный файл профиля");}}
    private void unlock(String encrypted,boolean bundled){
        LinearLayout box=dialogColumn();box.addView(text(bundled?"Ваши настройки с ПК уже внутри приложения. Введите ключ из файла «LETHE-Android-ключ.txt» один раз.":"Введите ключ зашифрованного профиля.",15,MUTED));
        EditText key=field(box,"Ключ профиля","",true);key.setSingleLine(true);
        AlertDialog d=new AlertDialog.Builder(this).setTitle("Сохранённые настройки").setView(box).setNegativeButton("Позже",null).setPositiveButton("Разблокировать",null).create();
        d.setOnShowListener(x->d.getButton(-1).setOnClickListener(v->{
            char[] password=key.getText().toString().trim().toCharArray();key.setText("");d.getButton(-1).setEnabled(false);
            io.execute(()->{
                try{JSONObject p=ProfileStore.decrypt(encrypted,password);store.save(p);runOnUiThread(()->{d.dismiss();toast("Настройки VPN и SSH перенесены");refresh();});}
                catch(Exception e){runOnUiThread(()->{d.getButton(-1).setEnabled(true);error("Неверный ключ или повреждённый профиль");});}
                finally{Arrays.fill(password,'\0');}
            });
        }));d.show();
    }
    private void showSettings(){
        if(!store.exists()){unlockAsset();return;}
        try{
            JSONObject p=store.load(),s=p.getJSONObject("settings"),ssh=p.optJSONObject("ssh");if(ssh==null)ssh=new JSONObject();final JSONObject sshInitial=ssh;
            LinearLayout box=dialogColumn();ScrollView scroll=new ScrollView(this);scroll.addView(box);
            section(box,"VPN");
            EditText url=field(box,"Ссылка HTTPS с логином и паролем",p.getString("proxyUrl"),true);
            EditText address=field(box,"IPv4 сервера",s.optString("vpsIp"),false);
            EditText exit=field(box,"IP выхода для проверки",s.optString("exitIp"),false);
            Spinner transport=choice(box,"Транспорт",new String[]{"HTTPS / TCP","UDP / HTTP3"},"udp-h3".equals(s.optString("transportMode"))?1:0);
            Spinner udpPort=choice(box,"Порт UDP",new String[]{"443","8443"},s.optInt("udpPort",443)==8443?1:0);
            JSONObject u=p.optJSONObject("udp");EditText udpPassword=field(box,"Пароль UDP",u==null?"":u.optString("password"),true);
            EditText mtu=field(box,"MTU",String.valueOf(s.optInt("tunMtu",1400)),false);mtu.setInputType(2);
            EditText health=field(box,"Ошибок проверки до отключения",String.valueOf(s.optInt("healthFailLimit",5)),false);health.setInputType(2);
            section(box,"VPS и SSH");
            EditText sshHost=field(box,"Адрес VPS для SSH",ssh.optString("sshHost"),false);
            EditText sshPort=field(box,"Порт SSH",String.valueOf(ssh.optInt("sshPort",22)),false);sshPort.setInputType(2);
            EditText sshUser=field(box,"Пользователь SSH",ssh.optString("sshUser","root"),false);
            Spinner auth=choice(box,"Способ входа",new String[]{"Пароль","Приватный ключ"},"key".equals(ssh.optString("authMode"))?1:0);
            EditText sshPassword=field(box,"Пароль SSH",ssh.optString("sshPassword"),true);
            EditText privateKey=field(box,"Приватный SSH-ключ (PEM / OpenSSH)",ssh.optString("privateKey"),true);privateKey.setSingleLine(false);privateKey.setMaxLines(4);
            EditText keyPassword=field(box,"Пароль приватного ключа",ssh.optString("keyPassphrase"),true);
            EditText fingerprint=field(box,"Проверенный отпечаток SHA256",ssh.optString("hostFingerprint"),false);
            EditText email=field(box,"Email для сертификата",ssh.optString("email"),false);
            Runnable authVisibility=()->{boolean isKey=auth.getSelectedItemPosition()==1;sshPassword.setVisibility(isKey?View.GONE:View.VISIBLE);privateKey.setVisibility(isKey?View.VISIBLE:View.GONE);keyPassword.setVisibility(isKey?View.VISIBLE:View.GONE);};
            auth.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){public void onItemSelected(android.widget.AdapterView<?> a,View v,int i,long id){authVisibility.run();}public void onNothingSelected(android.widget.AdapterView<?> a){}});
            box.addView(text("Домен VPN берётся из HTTPS-ссылки. Изменения вступают в силу при следующем подключении. Сохранение данных здесь не меняет сервер.",13,MUTED));
            AlertDialog d=new AlertDialog.Builder(this).setTitle("Настройки LETHE").setView(scroll).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",null).create();
            d.setOnShowListener(ignored->d.getButton(-1).setOnClickListener(v->{
                try{
                    String proxy=url.getText().toString().trim();URI parsed=new URI(proxy);String domain=parsed.getHost();
                    if(domain==null)throw new IllegalArgumentException();
                    s.put("vpsDomain",domain.toLowerCase(Locale.ROOT)).put("vpsIp",address.getText().toString().trim()).put("exitIp",exit.getText().toString().trim()).put("transportMode",transport.getSelectedItemPosition()==1?"udp-h3":"https").put("udpPort",udpPort.getSelectedItemPosition()==1?8443:443).put("tunMtu",Integer.parseInt(mtu.getText().toString())).put("healthFailLimit",Integer.parseInt(health.getText().toString()));
                    if(s.getInt("healthFailLimit")<2||s.getInt("healthFailLimit")>20)throw new IllegalArgumentException();
                    JSONObject newSsh=new JSONObject().put("sshHost",sshHost.getText().toString().trim()).put("sshPort",Integer.parseInt(sshPort.getText().toString())).put("sshUser",sshUser.getText().toString().trim()).put("authMode",auth.getSelectedItemPosition()==1?"key":"password").put("sshPassword",sshPassword.getText().toString()).put("privateKey",privateKey.getText().toString()).put("keyPassphrase",keyPassword.getText().toString()).put("email",email.getText().toString().trim()).put("hostFingerprint",fingerprint.getText().toString().trim());
                    if(!newSsh.getString("sshHost").equals(sshInitial.optString("sshHost"))||newSsh.getInt("sshPort")!=sshInitial.optInt("sshPort",22))newSsh.put("hostFingerprint","");
                    p.put("proxyUrl",proxy).put("ssh",newSsh).put("udp",new JSONObject().put("domain",domain).put("port",s.getInt("udpPort")).put("password",udpPassword.getText().toString().trim()));
                    store.save(p);lastServer=null;d.dismiss();toast("Настройки сохранены");
                }catch(Exception e){error("Проверьте HTTPS-ссылку, IP, порты, MTU и данные UDP. Изменения не сохранены.");}
            }));d.show();
        }catch(Exception e){error("Не удалось открыть сохранённый профиль. Импортируйте его заново.");}
    }
    private void showDeploy(){
        LinearLayout box=dialogColumn();deployState=text("Проверка сервера",20,TEAL);box.addView(deployState);
        ScrollView logScroll=new ScrollView(this);deployLog=text("",12,MUTED);deployLog.setTextIsSelectable(true);logScroll.addView(deployLog);box.addView(logScroll,new LinearLayout.LayoutParams(-1,dp(250)));
        checkServer=button("Проверить",0xff2b3a5c,()->runDeploy("status",null));
        installServer=button("Установить сервер",0xff147b6f,()->confirmInstall());
        removeServer=button("Удалить сервер",0xff813946,()->requestRemoval());
        closeDeploy=button("Закрыть меню",0xff2b3a5c,()->deployDialog.dismiss());
        box.addView(checkServer,match());box.addView(installServer,match());box.addView(removeServer,match());box.addView(closeDeploy,match());
        deployDialog=new AlertDialog.Builder(this).setTitle("LETHE — Деплой").setView(box).create();deployDialog.show();
        if(!DeployService.busy){lastServer=null;runDeploy("status",null);}refreshDeploy();
    }
    private void runDeploy(String action,JSONObject confirmation){
        if(DeployService.busy)return;handledRevision=DeployService.revision;DeployService.launch(this,action,confirmation);deployState.setText("Выполняю операцию…");handler.postDelayed(this::refresh,250);
    }
    private void refreshDeploy(){
        deployLog.setText(DeployService.logText());boolean idle=!DeployService.busy;
        checkServer.setEnabled(idle);closeDeploy.setEnabled(true);
        boolean known=lastServer!=null;String state=known?lastServer.optString("status"):"";
        boolean conflict=known&&("udp_conflict".equals(lastServer.optString("udpStatus"))||"udp_unknown".equals(lastServer.optString("udpStatus")));
        installServer.setEnabled(idle&&known&&!conflict&&("absent".equals(state)||("installed".equals(state)&&lastServer.optBoolean("managed"))));
        removeServer.setEnabled(idle&&known&&!conflict&&(lastServer.optBoolean("removable")||lastServer.optBoolean("udpInstalled")));
        if(DeployService.busy){deployState.setText("Операция продолжается…");return;}
        if(DeployService.revision!=handledRevision){
            handledRevision=DeployService.revision;
            if(!DeployService.error.isEmpty()){deployState.setText("Не удалось выполнить операцию");error(DeployService.error);removingAll=false;return;}
            JSONObject result=DeployService.result;if(result!=null)handleDeployResult(result);
        }
    }
    private void handleDeployResult(JSONObject r){
        String status=r.optString("status");deployState.setText(r.optString("message",status));
        if("host_key_required".equals(status)){
            new AlertDialog.Builder(this).setTitle("Ключ SSH сервера").setMessage("Сверьте отпечаток с консолью VPS, затем подтвердите:\n\n"+r.optString("fingerprint")).setNegativeButton("Отмена",null).setPositiveButton("Ключ совпадает",(d,w)->{
                try{JSONObject p=store.load();p.getJSONObject("ssh").put("hostFingerprint",r.getString("fingerprint"));store.save(p);runDeploy("status",null);}catch(Exception e){error("Не удалось сохранить ключ");}
            }).show();return;
        }
        if("host_key_mismatch".equals(status)){error("Ключ VPS изменился. Проверьте сервер через консоль провайдера; подключение остановлено.");return;}
        if("udp-remove".equals(DeployService.action)){
            if(removingAll&&"udp_absent".equals(status)&&!r.optBoolean("udpInstalled")){
                try{if(lastServer!=null)lastServer.put("udpInstalled",false).put("udpRunning",false);}catch(Exception ignored){}
                runDeploy(removeTcpAfterUdp?"remove-plan":"status",null);
            }else{removingAll=false;lastServer=null;}
            return;
        }
        if("removal_ready".equals(status)){showRemovalPlan(r);return;}
        if("auto_installed".equals(status)){lastServer=null;runDeploy("status",null);return;}
        lastServer=r;removingAll=false;
    }
    private void confirmInstall(){
        new AlertDialog.Builder(this).setTitle("Установить сервер?").setMessage("Будут установлены HTTPS/TCP и UDP/HTTP3 с сохранёнными настройками. Операция может занять несколько минут.").setNegativeButton("Отмена",null).setPositiveButton("Установить",(d,w)->{
            try{
                JSONObject p=store.load();JSONObject u=p.optJSONObject("udp"),s=p.getJSONObject("settings");
                if(u==null||u.optString("password").isEmpty()){
                    byte[] random=new byte[36];new SecureRandom().nextBytes(random);String secret=android.util.Base64.encodeToString(random,android.util.Base64.NO_WRAP|android.util.Base64.URL_SAFE|android.util.Base64.NO_PADDING);
                    p.put("udp",new JSONObject().put("domain",s.getString("vpsDomain")).put("port",s.optInt("udpPort",443)).put("password",secret));store.save(p);
                    toast("UDP-профиль создан. Нажмите «Проверить», затем повторите установку.");lastServer=null;runDeploy("status",null);return;
                }
                runDeploy("auto-install",null);
            }catch(Exception e){error("Проверьте сохранённый профиль UDP");}
        }).show();
    }
    private void requestRemoval(){
        if(lastServer==null)return;removingAll=true;removeTcpAfterUdp=lastServer.optBoolean("removable");
        if(lastServer.optBoolean("udpInstalled")){
            new AlertDialog.Builder(this).setTitle("Удалить UDP с сервера?").setMessage("UDP-клиенты отключатся. После удаления UDP появится отдельный план удаления HTTPS/TCP с подтверждением доменом. При отмене второго этапа TCP сохранится, но UDP уже будет удалён.").setNegativeButton("Отмена",(d,w)->removingAll=false).setPositiveButton("Удалить UDP",(d,w)->{try{runDeploy("udp-remove",new JSONObject().put("udpConfirmed",true));}catch(Exception ignored){}}).show();
        }else runDeploy("remove-plan",null);
    }
    private void showRemovalPlan(JSONObject r){
        LinearLayout box=dialogColumn();String domain=r.optString("domain");
        TextView contents=text(r.optString("message")+"\n\nСлужбы: "+r.optJSONArray("services")+"\n\nФайлы: "+r.optJSONArray("paths")+"\n\n"+r.optString("preserved"),13,MUTED);
        ScrollView planScroll=new ScrollView(this);planScroll.addView(contents);box.addView(planScroll,new LinearLayout.LayoutParams(-1,dp(220)));
        box.addView(text("Сертификаты и доступы сервера будут удалены. Все клиенты отключатся.",14,RED));
        EditText confirm=field(box,"Для подтверждения введите: "+domain,"",false);
        AlertDialog d=new AlertDialog.Builder(this).setTitle("Удаление HTTPS/TCP").setView(box).setNegativeButton("Отмена",(x,w)->removingAll=false).setPositiveButton("Удалить сервер",(x,w)->{try{runDeploy("remove",new JSONObject().put("planToken",r.getString("planToken")).put("confirmDomain",confirm.getText().toString()));}catch(Exception e){error("План удаления недоступен");}}).create();
        d.setOnShowListener(x->{d.getButton(-1).setEnabled(false);confirm.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int st,int c,int a){}public void onTextChanged(CharSequence s,int st,int before,int count){d.getButton(-1).setEnabled(domain.contentEquals(s));}public void afterTextChanged(Editable e){}});});d.show();
    }
    private LinearLayout column(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);return l;}
    private LinearLayout dialogColumn(){LinearLayout l=column();l.setPadding(dp(20),dp(8),dp(20),dp(16));return l;}
    private LinearLayout card(LinearLayout root){LinearLayout c=column();c.setPadding(dp(20),dp(18),dp(20),dp(18));c.setBackground(shape(CARD));LinearLayout.LayoutParams p=match();p.bottomMargin=dp(14);root.addView(c,p);return c;}
    private void section(LinearLayout l,String s){TextView t=text(s,19,TEAL);t.setPadding(0,dp(20),0,dp(8));l.addView(t);}
    private TextView text(String value,int size,int color){TextView t=new TextView(this);t.setText(value);t.setTextSize(size);t.setTextColor(color);return t;}
    private EditText field(LinearLayout parent,String label,String value,boolean secret){
        TextView heading=text(label,13,MUTED);heading.setPadding(0,dp(14),0,dp(4));parent.addView(heading);
        EditText e=new EditText(this);e.setTextColor(WHITE);e.setHintTextColor(MUTED);e.setTextSize(15);e.setSingleLine(true);e.setText(value);e.setPadding(dp(12),dp(12),dp(12),dp(12));e.setBackground(shape(0xff121f32));
        e.setInputType(secret?0x81:0x00080001);if(secret)e.setTransformationMethod(PasswordTransformationMethod.getInstance());parent.addView(e,match());return e;
    }
    private Spinner choice(LinearLayout parent,String label,String[] values,int selected){sectionSmall(parent,label);Spinner spinner=new Spinner(this);ArrayAdapter<String> adapter=new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,values);spinner.setAdapter(adapter);spinner.setSelection(selected);parent.addView(spinner,match());return spinner;}
    private void sectionSmall(LinearLayout p,String s){TextView t=text(s,13,MUTED);t.setPadding(0,dp(14),0,dp(4));p.addView(t);}
    private Button button(String label,int color,Runnable action){Button b=new Button(this);b.setText(label);b.setTextColor(WHITE);b.setTextSize(13);b.setAllCaps(false);b.setMinHeight(dp(48));b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(color));b.setOnClickListener(v->action.run());return b;}
    private void row(LinearLayout root,Button a,Button b){LinearLayout r=new LinearLayout(this);LinearLayout.LayoutParams left=new LinearLayout.LayoutParams(0,dp(54),1);left.rightMargin=dp(8);r.addView(a,left);r.addView(b,new LinearLayout.LayoutParams(0,dp(54),1));LinearLayout.LayoutParams p=match();p.topMargin=dp(8);root.addView(r,p);}
    private GradientDrawable shape(int color){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(16));return d;}
    private void space(LinearLayout l,int size){View v=new View(this);l.addView(v,new LinearLayout.LayoutParams(1,dp(size)));}
    private LinearLayout.LayoutParams match(){return new LinearLayout.LayoutParams(-1,-2);}
    private int dp(int x){return (int)(x*getResources().getDisplayMetrics().density+0.5f);}
    private void toast(String s){Toast.makeText(this,s,Toast.LENGTH_LONG).show();}
    private void error(String s){if(!isFinishing())new AlertDialog.Builder(this).setTitle("LETHE").setMessage(s).setPositiveButton("ОК",null).show();}
}
