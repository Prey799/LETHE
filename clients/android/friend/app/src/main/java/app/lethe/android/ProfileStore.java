package app.lethe.android;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import org.json.JSONObject;
import org.json.JSONException;
import javax.crypto.*;
import javax.crypto.spec.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Arrays;
import java.util.Base64;

public final class ProfileStore {
    private static final String ALIAS="lethe.profile.v1";
    private static final Object LOCK=new Object();
    private final Context context;
    public ProfileStore(Context context){this.context=context.getApplicationContext();}
    private AtomicFile file(){return new AtomicFile(new File(context.getNoBackupFilesDir(),"profile.enc"));}
    public boolean exists(){synchronized(LOCK){return file().getBaseFile().isFile();}}
    public void clear(){synchronized(LOCK){file().delete();}}
    /** A delayed status result must never remove a newer activation. */
    public boolean clearIfActivation(JSONObject expected)throws Exception{
        synchronized(LOCK){
            if(!exists())return false;
            JSONObject current=loadLocked().getJSONObject("activation"),previous=expected.getJSONObject("activation");
            if(!sameActivation(current,previous))return false;
            file().delete();return true;
        }
    }
    static boolean sameActivation(JSONObject current,JSONObject expected){
        if(current==null||expected==null)return false;
        for(String field:new String[]{"id","token","deviceId"}){
            String value=current.optString(field,"");
            if(value.isEmpty()||!value.equals(expected.optString(field,"")))return false;
        }
        return true;
    }
    private SecretKey key() throws Exception {
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);
        if(ks.containsAlias(ALIAS))return (SecretKey)ks.getKey(ALIAS,null);
        KeyGenerator gen=KeyGenerator.getInstance("AES","AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());
        return gen.generateKey();
    }
    public void save(JSONObject profile)throws Exception{synchronized(LOCK){saveLocked(profile);}}
    private void saveLocked(JSONObject profile) throws Exception {
        validate(profile);
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,key());
        byte[] plain=profile.toString().getBytes(StandardCharsets.UTF_8);
        byte[] encrypted;
        try{encrypted=c.doFinal(plain);}finally{Arrays.fill(plain,(byte)0);}
        JSONObject wrapper=new JSONObject().put("iv",b64(c.getIV())).put("data",b64(encrypted));
        AtomicFile f=file();FileOutputStream out=null;
        try{out=f.startWrite();out.write(wrapper.toString().getBytes(StandardCharsets.UTF_8));f.finishWrite(out);}
        catch(Exception e){if(out!=null)f.failWrite(out);throw e;}
    }
    public JSONObject load()throws Exception{synchronized(LOCK){return loadLocked();}}
    private JSONObject loadLocked() throws Exception {
        try{
            JSONObject w=new JSONObject(new String(file().readFully(),StandardCharsets.UTF_8));
            byte[] iv=un64(w.getString("iv")),data=un64(w.getString("data"));
            if(iv.length!=12||data.length<16||data.length>65536)throw new IllegalArgumentException();
            Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,iv));
            byte[] plain=c.doFinal(data);
            try{
                JSONObject p=new JSONObject(new String(plain,StandardCharsets.UTF_8));
                try{validate(p);}catch(Exception invalid){clear();ActivationStore.setInvalid();throw new IOException("Активация повреждена. Введите код повторно.");}
                return p;
            }finally{Arrays.fill(plain,(byte)0);}
        }catch(JSONException|IllegalArgumentException|BadPaddingException invalid){
            clear();ActivationStore.setInvalid();throw new IOException("Активация повреждена. Введите код повторно.");
        }
    }
    public static void validate(JSONObject p) throws Exception {
        ActivationClient.validateAccess(p.optJSONObject("activation"));
        if(p.has("ssh"))throw new IOException("Недопустимые данные клиентского профиля");
        if(p.optInt("schemaVersion")!=1)throw new IOException("Версия профиля не поддерживается");
        EngineConfig.naive(p,10808); // Shared strict endpoint, credentials and IPv4 validation.
        JSONObject s=p.getJSONObject("settings");
        String domain=s.getString("vpsDomain");if(!domain.matches("(?i)[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?"))throw new IOException("Проверьте домен сервера");
        java.net.URI url=new java.net.URI(p.getString("proxyUrl"));
        if(!"https".equals(url.getScheme())||!domain.equalsIgnoreCase(url.getHost())||(url.getPort()!=443&&url.getPort()!=-1)||url.getRawUserInfo()==null||!url.getRawUserInfo().contains(":"))throw new IOException("Нужен HTTPS-профиль LETHE с логином и паролем");
        String mode=s.optString("transportMode","https");if(!mode.equals("https")&&!mode.equals("udp-h3"))throw new IOException("Неизвестный транспорт");
        int mtu=s.optInt("tunMtu",1400);if(mtu<1280||mtu>9000)throw new IOException("MTU должен быть 1280–9000");
        int port=s.optInt("udpPort",443);if(port!=443&&port!=8443)throw new IOException("UDP-порт: 443 или 8443");
        int health=s.optInt("healthFailLimit",5);if(health<2||health>20)throw new IOException("Ошибок до отключения: 2–20");
        String exit=s.optString("exitIp","");if(!exit.isEmpty()&&!isIp(exit))throw new IOException("Нужен корректный IP выхода");
        if(mode.equals("udp-h3")||p.has("udp"))validateUdp(p);
    }
    static boolean isIp(String value){
        if(value.contains(":")){
            if(!value.matches("[a-fA-F0-9:]{2,45}"))return false;
            try{return java.net.InetAddress.getByName(value) instanceof java.net.Inet6Address;}catch(Exception e){return false;}
        }
        String[] parts=value.split("\\.",-1);if(parts.length!=4)return false;
        for(String part:parts)if(!part.matches("(?:0|[1-9][0-9]{0,2})")||Integer.parseInt(part)>255)return false;
        return true;
    }
    public static void validateUdp(JSONObject p) throws Exception {
        JSONObject s=p.getJSONObject("settings"),u=p.optJSONObject("udp");
        if(u==null||!s.getString("vpsDomain").equalsIgnoreCase(u.optString("domain"))||s.optInt("udpPort",443)!=u.optInt("port")||!u.optString("password").matches("[A-Za-z0-9_-]{32,128}"))throw new IOException("Данные подключения не соответствуют серверу. Обратитесь к владельцу LETHE.");
    }
    private static String b64(byte[] b){return Base64.getEncoder().encodeToString(b);}
    private static byte[] un64(String b){return Base64.getDecoder().decode(b);}
}
