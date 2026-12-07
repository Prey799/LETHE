package app.lethe.android;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.os.*;
import org.json.JSONObject;
import java.util.concurrent.*;

/** Keeps SSH deployment alive while the activity is in the background. */
public final class DeployService extends Service {
    public static volatile boolean busy;
    public static volatile JSONObject result;
    public static volatile String action="",error="";
    public static volatile int revision;
    private static final StringBuilder log=new StringBuilder();
    private static DeployManager manager;
    private static String managerProfile="";
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private volatile int latestStartId;
    public static synchronized String logText(){return log.toString();}
    private static synchronized void append(String line){log.append(line).append('\n');if(log.length()>30000)log.delete(0,log.length()-24000);}
    public static void launch(Context c,String operation,JSONObject confirmation){
        if(busy)return;
        Intent i=new Intent(c,DeployService.class).putExtra("action",operation);
        if(confirmation!=null)i.putExtra("confirmation",confirmation.toString());c.startForegroundService(i);
    }
    @Override public IBinder onBind(Intent i){return null;}
    @Override public void onCreate(){super.onCreate();LetheVpnService.channel(this,"deploy","Управление сервером");}
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        latestStartId=startId;
        if(busy)return START_NOT_STICKY;
        busy=true;result=null;error="";action=intent==null?"status":intent.getStringExtra("action");
        Notification n=LetheVpnService.notification(this,"deploy","Операция с сервером…",false);
        if(Build.VERSION.SDK_INT>=29)startForeground(12,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);else startForeground(12,n);
        final String requested=action;final String confirmation=intent==null?null:intent.getStringExtra("confirmation");
        worker.execute(()->{
            try{
                if(LetheVpnService.busy||LetheVpnService.connected)throw new IllegalStateException("Сначала отключите VPN");
                JSONObject p=new ProfileStore(this).load();String serialized=p.toString();
                if(manager==null||!managerProfile.equals(serialized)){manager=new DeployManager(getApplicationContext(),p);managerProfile=serialized;}
                append("— "+requested+" —");
                result=manager.execute(requested,confirmation==null?null:new JSONObject(confirmation),DeployService::append);
                append(result.optString("message",result.optString("status")));
            }catch(Exception e){error=safeError(e);append(error);}
            finally{new Handler(Looper.getMainLooper()).post(()->{busy=false;revision++;stopForeground(STOP_FOREGROUND_REMOVE);stopSelf(latestStartId);});}
        });return START_NOT_STICKY;
    }
    private static String safeError(Exception e){
        String message=e.getMessage();if(message==null)return "Не удалось выполнить операцию с сервером";
        return message.replaceAll("https://[^\\s@]+@","https://[скрыто]@");
    }
    @Override public void onDestroy(){worker.shutdown();super.onDestroy();}
    @Override public void onTimeout(int id,int type){if(manager!=null)manager.cancel();busy=false;error="Операция остановлена Android по лимиту времени";revision++;stopSelf();}
}
