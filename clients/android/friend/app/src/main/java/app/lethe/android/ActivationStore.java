package app.lethe.android;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Keeps an activation attempt alive across activity recreation; never persists the code. */
public final class ActivationStore {
    private static final ExecutorService executor=Executors.newSingleThreadExecutor();
    private static volatile boolean inProgress;
    private static volatile String lastError="";
    private ActivationStore(){}
    public static boolean busy(){return inProgress;}
    public static String error(){return lastError;}
    public static void clearError(){lastError="";}
    public static void setRevoked(){lastError="Доступ отключён владельцем. Для повторной активации нужен новый код.";}
    public static void setInvalid(){lastError="Сохранённая активация повреждена. Введите код повторно.";}
    public static synchronized boolean begin(Context context,String code){
        if(inProgress||code==null||!code.matches("[0-9]{8}"))return false;
        Context app=context.getApplicationContext();inProgress=true;lastError="";
        executor.execute(()->{
            try{ActivationClient.activate(app,code);}
            catch(IOException e){lastError=e.getMessage()==null?"Активация не выполнена. Повторите попытку.":e.getMessage();}
            catch(Exception e){lastError="Не удалось сохранить активацию на устройстве. Повторите код.";}
            finally{inProgress=false;}
        });
        return true;
    }
    public static synchronized String getDeviceId(Context context)throws IOException{
        SharedPreferences prefs=context.getApplicationContext().getSharedPreferences("lethe-activation-device",Context.MODE_PRIVATE);
        String saved=prefs.getString("id",null);
        if(saved!=null&&saved.matches("[0-9a-f]{64}"))return saved;
        byte[] random=new byte[32];new SecureRandom().nextBytes(random);StringBuilder id=new StringBuilder(64);
        for(byte b:random)id.append(String.format(java.util.Locale.ROOT,"%02x",b&255));
        String value=id.toString();
        if(!prefs.edit().putString("id",value).commit())throw new IOException("Не удалось сохранить идентификатор активации. Повторите попытку.");
        return value;
    }
}
