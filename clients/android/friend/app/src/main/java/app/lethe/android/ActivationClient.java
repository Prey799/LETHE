package app.lethe.android;

import android.content.Context;
import org.json.JSONObject;
import javax.net.ssl.HttpsURLConnection;
import java.io.*;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** HTTPS-only activation protocol. No secret or activation code is logged. */
public final class ActivationClient {
    private static final int LIMIT=65536;
    public static class InactiveException extends IOException {
        public InactiveException(String message){super(message);}
    }
    public static final class RevokedException extends InactiveException {
        public RevokedException(){super("Доступ отключён владельцем. Получите новый код активации.");}
    }
    private ActivationClient(){}
    public static void activate(Context context,String code)throws Exception{
        if(code==null||!code.matches("[0-9]{8}"))throw new IOException("Введите код из 8 цифр.");
        String deviceId=ActivationStore.getDeviceId(context);
        URI base=endpoint(context);
        JSONObject response=post(base,"activate",new JSONObject().put("code",code).put("deviceId",deviceId));
        JSONObject profile=acceptedProfile(response,deviceId,base.getHost());
        new ProfileStore(context).save(profile);
    }
    public static void ensureActive(Context context,JSONObject profile)throws IOException{
        try{
            JSONObject a=profile.getJSONObject("activation");validateAccess(a);
            String deviceId=ActivationStore.getDeviceId(context);
            if(!deviceId.equals(a.getString("deviceId"))){discardActivation(context,profile,false);throw new InactiveException("Активация принадлежит другому устройству. Введите код повторно.");}
            JSONObject result=post(endpoint(context),"status",new JSONObject().put("accessId",a.getString("id")).put("token",a.getString("token")).put("deviceId",deviceId));
            String state=result.optString("status");
            if("revoked".equals(state)){discardActivation(context,profile,true);throw new RevokedException();}
            if(!"active".equals(state))throw new IOException("Не удалось подтвердить доступ. Повторите подключение.");
        }catch(IOException e){throw e;}
        catch(Exception e){throw new IOException("Активация повреждена. Получите новый код у владельца.");}
    }
    private static void discardActivation(Context context,JSONObject profile,boolean revoked){
        try{
            if(new ProfileStore(context).clearIfActivation(profile)){
                if(revoked)ActivationStore.setRevoked();else ActivationStore.setInvalid();
            }
        }catch(Exception ignored){ /* Access still terminates if local storage is temporarily unavailable. */ }
    }
    static JSONObject acceptedProfile(JSONObject response,String deviceId,String expectedDomain)throws Exception{
        if(!"activated".equals(response.optString("status")))throw new IOException("Код недействителен, истёк или уже использован.");
        JSONObject original=response.getJSONObject("profile"),settings=original.getJSONObject("settings"),cleanSettings=new JSONObject();
        for(String name:new String[]{"vpsIp","vpsDomain","exitIp","tunMtu","healthFailLimit","transportMode","udpPort"}){
            if(settings.has(name)&&!settings.isNull(name))cleanSettings.put(name,settings.get(name));
        }
        if(!expectedDomain.equalsIgnoreCase(cleanSettings.optString("vpsDomain")))throw new IOException("Ответ активации не соответствует серверу.");
        JSONObject clean=new JSONObject().put("schemaVersion",original.getInt("schemaVersion")).put("settings",cleanSettings).put("proxyUrl",original.getString("proxyUrl"));
        JSONObject udp=original.optJSONObject("udp");
        if(udp!=null)clean.put("udp",new JSONObject().put("domain",udp.getString("domain")).put("port",udp.getInt("port")).put("password",udp.getString("password")));
        JSONObject access=response.getJSONObject("access");
        clean.put("activation",new JSONObject().put("id",access.getString("id")).put("token",access.getString("token")).put("deviceId",deviceId));
        try{ProfileStore.validate(clean);}catch(Exception invalid){throw new IOException("Некорректный ответ активации.");}
        return clean;
    }
    static void validateAccess(JSONObject access)throws IOException{
        if(access==null||!access.optString("id").matches("[A-Za-z0-9_-]{8,80}")||!access.optString("token").matches("[A-Za-z0-9_-]{32,128}")||!access.optString("deviceId").matches("[0-9a-f]{64}"))throw new IOException("Некорректный ответ активации.");
    }
    private static URI endpoint(Context context)throws IOException{
        try(InputStream in=context.getAssets().open("activation.json")){
            JSONObject config=new JSONObject(readBounded(in,4096));
            if(config.optInt("version")!=1)throw new IOException();
            return checkedEndpoint(config.getString("baseUrl"));
        }catch(Exception e){throw new IOException("Служба активации ещё не настроена. Обратитесь к владельцу LETHE.");}
    }
    static URI checkedEndpoint(String value)throws IOException{
        try{
            URI uri=new URI(value);
            if(!"https".equals(uri.getScheme())||uri.getHost()==null||uri.getRawUserInfo()!=null||uri.getRawQuery()!=null||uri.getRawFragment()!=null||(uri.getPort()!=-1&&uri.getPort()!=443)||!"/lethe-access/v1".equals(uri.getRawPath()))throw new IOException();
            return uri;
        }catch(Exception e){throw new IOException("Некорректный адрес активации.");}
    }
    private static JSONObject post(URI base,String action,JSONObject request)throws IOException{
        HttpsURLConnection connection=null;
        try{
            URL url=new URL(base.toString()+"/"+action);connection=(HttpsURLConnection)url.openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);connection.setConnectTimeout(12000);connection.setReadTimeout(15000);connection.setUseCaches(false);connection.setRequestMethod("POST");connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type","application/json; charset=utf-8");connection.setRequestProperty("Accept","application/json");
            byte[] bytes=request.toString().getBytes(StandardCharsets.UTF_8);connection.setFixedLengthStreamingMode(bytes.length);
            try(OutputStream out=connection.getOutputStream()){out.write(bytes);}
            int status=connection.getResponseCode();
            if(status==429)throw new IOException("Слишком много попыток. Подождите 15 минут и повторите.");
            if(status!=200){
                if(status>=400&&status<500)throw new IOException("activate".equals(action)?"Код недействителен, истёк или уже использован.":"Не удалось подтвердить доступ. Обратитесь к владельцу.");
                throw new IOException("Служба активации недоступна. Повторите попытку позже.");
            }
            if(connection.getContentLengthLong()>LIMIT)throw new IOException("Некорректный ответ активации.");
            try(InputStream in=connection.getInputStream()){return new JSONObject(readBounded(in,LIMIT));}
        }catch(IOException e){
            String message=e.getMessage();
            if(message!=null&&(message.startsWith("Слишком много")||message.startsWith("Код недействителен")||message.startsWith("Не удалось подтвердить")||message.startsWith("Служба активации")||message.startsWith("Некорректный ответ")))throw e;
            throw new IOException("Нет связи со службой активации. Проверьте интернет и повторите попытку.");
        }catch(Exception e){throw new IOException("Некорректный ответ активации.");}
        finally{if(connection!=null)connection.disconnect();}
    }
    static String readBounded(InputStream in,int limit)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buffer=new byte[4096];int count;
        while((count=in.read(buffer))!=-1){if(out.size()+count>limit)throw new IOException("Некорректный ответ активации.");out.write(buffer,0,count);}
        return out.toString("UTF-8");
    }
}
