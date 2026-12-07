package app.lethe.android;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.*;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

public final class LetheVpnService extends VpnService {
    public static final String CONNECT="app.lethe.CONNECT",DISCONNECT="app.lethe.DISCONNECT";
    public static volatile boolean busy=false,connected=false;
    public static volatile String status="НЕ ПОДКЛЮЧЕНО",detail="Готов к подключению",exitIp="";
    public static volatile long uploaded=0,downloaded=0;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private volatile boolean stopRequested;
    private volatile boolean closing;
    private boolean cleanupComplete;
    private java.lang.Process engine;
    private ParcelFileDescriptor tunnel;
    private File engineConfig,bridgeConfig;
    private static final int PORT=10808,NOTIFICATION=11;
    @Override public void onCreate(){super.onCreate();channel(this,"vpn","VPN-подключение");}
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        if(intent==null)return START_NOT_STICKY;
        if(DISCONNECT.equals(intent.getAction())){stopRequested=true;status="ОТКЛЮЧЕНИЕ";worker.execute(this::shutdown);return START_NOT_STICKY;}
        if(!CONNECT.equals(intent.getAction()))return START_NOT_STICKY;
        if(busy||connected||closing)return START_NOT_STICKY;
        busy=true;stopRequested=false;status="ПОДКЛЮЧЕНИЕ";detail="Запуск защищённого канала…";
        Notification n=notification(this,"vpn","Подключение LETHE",true);
        if(Build.VERSION.SDK_INT>=34)startForeground(NOTIFICATION,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);else startForeground(NOTIFICATION,n);
        worker.execute(this::connect);return START_NOT_STICKY;
    }
    private void connect(){
        try{
            JSONObject p=new ProfileStore(this).load(),s=p.getJSONObject("settings");ProfileStore.validate(p);
            detail="Проверяю доступ…";
            ActivationClient.ensureActive(this,p);
            boolean udp="udp-h3".equals(s.optString("transportMode"));int mtu=s.optInt("tunMtu",1400);
            String config=udp?EngineConfig.singBox(p,PORT):EngineConfig.naive(p,PORT);
            engineConfig=new File(getCacheDir(),"engine.json");writePrivate(engineConfig,config);
            String executable=getApplicationInfo().nativeLibraryDir+"/"+(udp?"libsingbox.so":"libnaive.so");
            ProcessBuilder builder=udp?new ProcessBuilder(executable,"run","-c",engineConfig.getAbsolutePath()):new ProcessBuilder(executable,engineConfig.getAbsolutePath());
            if(udp)builder.environment().put("SSL_CERT_DIR","/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts");
            builder.directory(getFilesDir());builder.redirectErrorStream(true);engine=builder.start();
            java.lang.Process current=engine;
            // Drain without persisting native diagnostics that might contain credentials.
            Thread drain=new Thread(()->{try(InputStream in=current.getInputStream()){byte[] buffer=new byte[4096];while(in.read(buffer)!=-1){}}catch(IOException ignored){}},"lethe-engine-log");drain.setDaemon(true);drain.start();
            long deadline=System.currentTimeMillis()+15000;boolean ready=false;
            while(!stopRequested&&System.currentTimeMillis()<deadline){
                if(!engine.isAlive())throw new IOException("Движок VPN не запустился на этом устройстве");
                try(Socket probe=new Socket()){probe.connect(new InetSocketAddress("127.0.0.1",PORT),200);ready=true;break;}catch(IOException e){Thread.sleep(200);}
            }
            if(stopRequested){shutdown();return;}if(!ready)throw new IOException("Движок не открыл локальное подключение");
            detail="Проверяю HTTPS и выход через VPS…";String ip=ConnectionProbe.check(PORT);
            String expected=s.optString("exitIp","");if(!expected.isEmpty()&&!expected.equals(ip))throw new IOException("Не удалось подтвердить защищённое подключение. Обратитесь к владельцу доступа.");
            if(stopRequested){shutdown();return;}
            Builder vpn=new Builder().setSession("LETHE").setMtu(mtu).addAddress("198.18.0.1",30)
                .addRoute("0.0.0.0",0).addDnsServer("198.18.0.2").addAddress("fdfe:dcba:9876::1",126).addRoute("::",0)
                .addDisallowedApplication(getPackageName()).setBlocking(false)
                .setConfigureIntent(PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT));
            if(Build.VERSION.SDK_INT>=29)vpn.setMetered(false);
            tunnel=vpn.establish();if(tunnel==null)throw new IOException("Android отозвал разрешение VPN");
            bridgeConfig=new File(getCacheDir(),"tunnel.yml");writePrivate(bridgeConfig,EngineConfig.hev(PORT,mtu));
            if(!TunnelBridge.start(bridgeConfig.getAbsolutePath(),tunnel.getFd()))throw new IOException("Туннель уже занят или не запустился");Thread.sleep(250);
            if(!TunnelBridge.isRunning())throw new IOException("Не удалось запустить VPN-туннель");
            connected=true;busy=false;exitIp=ip;status="ПОДКЛЮЧЕНО";detail=udp?"UDP / HTTP3":"HTTPS / TCP";
            getSystemService(NotificationManager.class).notify(NOTIFICATION,notification(this,"vpn",detail+" · "+ip,true));
            int failures=0;long nextCheck=System.currentTimeMillis()+30000;long nextAccessCheck=System.currentTimeMillis()+60000;
            while(!stopRequested){
                if(!engine.isAlive()||!TunnelBridge.isRunning())throw new IOException("Туннель остановлен. Подключитесь заново.");
                if(System.currentTimeMillis()>=nextAccessCheck){
                    try{ActivationClient.ensureActive(this,p);}
                    catch(ActivationClient.InactiveException inactive){throw inactive;}
                    catch(IOException temporary){ /* The VPN health probe still determines connection health. */ }
                    nextAccessCheck=System.currentTimeMillis()+60000;
                }
                long[] stats=TunnelBridge.stats();if(stats!=null&&stats.length>=4){uploaded=stats[1];downloaded=stats[3];}
                if(System.currentTimeMillis()>=nextCheck){
                    try{String now=ConnectionProbe.check(PORT);if(!expected.isEmpty()&&!expected.equals(now))throw new IOException();failures=0;}
                    catch(Exception e){failures++;}
                    if(failures>=s.optInt("healthFailLimit",5))throw new IOException("Сервер не отвечает. VPN отключён.");
                    nextCheck=System.currentTimeMillis()+30000;
                }
                Thread.sleep(1000);
            }
            shutdown();
        }catch(Exception e){String message=e instanceof IOException?e.getMessage():"Не удалось подключиться. Повторите попытку или обратитесь к владельцу доступа.";shutdown();status="ОШИБКА ПОДКЛЮЧЕНИЯ";detail=message;}
    }
    private void shutdown(){
        if(cleanupComplete)return;
        closing=true;stopRequested=true;connected=false;busy=true;
        try{TunnelBridge.stop();}catch(Throwable ignored){}
        if(tunnel!=null){try{tunnel.close();}catch(IOException ignored){}tunnel=null;}
        if(engine!=null){engine.destroy();try{if(!engine.waitFor(1500,TimeUnit.MILLISECONDS))engine.destroyForcibly();}catch(InterruptedException ignored){engine.destroyForcibly();}engine=null;}
        if(engineConfig!=null)engineConfig.delete();if(bridgeConfig!=null)bridgeConfig.delete();
        status="НЕ ПОДКЛЮЧЕНО";detail="VPN отключён";exitIp="";uploaded=downloaded=0;
        cleanupComplete=true;stopForeground(STOP_FOREGROUND_REMOVE);stopSelf();
    }
    @Override public void onRevoke(){stopRequested=true;worker.execute(this::shutdown);}
    @Override public void onDestroy(){stopRequested=true;if(!cleanupComplete)worker.execute(()->{shutdown();busy=false;});else busy=false;worker.shutdown();super.onDestroy();}
    static void writePrivate(File file,String text)throws IOException{try(FileOutputStream out=new FileOutputStream(file)){out.write(text.getBytes(StandardCharsets.UTF_8));}}
    static void channel(Context c,String id,String name){c.getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(id,name,NotificationManager.IMPORTANCE_LOW));}
    static Notification notification(Context c,String channel,String text,boolean stop){
        PendingIntent open=PendingIntent.getActivity(c,0,new Intent(c,MainActivity.class),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b=new Notification.Builder(c,channel).setSmallIcon(R.drawable.ic_notification).setContentTitle("LETHE").setContentText(text).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true);
        if(stop){Intent i=new Intent(c,LetheVpnService.class).setAction(DISCONNECT);b.addAction(new Notification.Action.Builder(null,"Отключить",PendingIntent.getService(c,1,i,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT)).build());}
        return b.build();
    }
}
