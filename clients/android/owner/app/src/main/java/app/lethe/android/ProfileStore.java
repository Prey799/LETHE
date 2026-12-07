package app.lethe.android;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import org.json.JSONObject;
import javax.crypto.*;
import javax.crypto.spec.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Arrays;
import java.util.Base64;

public final class ProfileStore {
    private static final String ALIAS="lethe.profile.v1";
    private final Context context;
    public ProfileStore(Context context){this.context=context.getApplicationContext();}
    private AtomicFile file(){return new AtomicFile(new File(context.getNoBackupFilesDir(),"profile.enc"));}
    public boolean exists(){return file().getBaseFile().isFile();}
    private SecretKey key() throws Exception {
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);
        if(ks.containsAlias(ALIAS))return (SecretKey)ks.getKey(ALIAS,null);
        KeyGenerator gen=KeyGenerator.getInstance("AES","AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());
        return gen.generateKey();
    }
    public synchronized void save(JSONObject profile) throws Exception {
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
    public synchronized JSONObject load() throws Exception {
        JSONObject w=new JSONObject(new String(file().readFully(),StandardCharsets.UTF_8));
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,un64(w.getString("iv"))));
        byte[] plain=c.doFinal(un64(w.getString("data")));
        try{JSONObject p=new JSONObject(new String(plain,StandardCharsets.UTF_8));validate(p);return p;}
        finally{Arrays.fill(plain,(byte)0);}
    }
    public static JSONObject decrypt(String text,char[] password) throws Exception {
        JSONObject w=new JSONObject(text);
        if(!"lethe-encrypted-v1".equals(w.optString("format")))throw new IOException("Неизвестный формат профиля");
        int iterations=w.getInt("iterations");if(iterations<100000||iterations>1000000)throw new IOException("Недопустимые параметры профиля");
        byte[] salt=un64(w.getString("salt")),iv=un64(w.getString("iv")),data=un64(w.getString("ciphertext"));
        if(salt.length!=16||iv.length!=16||data.length>1048576)throw new IOException("Некорректный профиль");
        PBEKeySpec spec=new PBEKeySpec(password,salt,iterations,512);
        byte[] derived;
        try{derived=SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();}finally{spec.clearPassword();}
        try{
            Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(Arrays.copyOfRange(derived,32,64),"HmacSHA256"));
            mac.update("LETHE1".getBytes(StandardCharsets.US_ASCII));mac.update(salt);mac.update(iv);mac.update(data);
            if(!MessageDigest.isEqual(mac.doFinal(),un64(w.getString("mac"))))throw new GeneralSecurityException("Неверный ключ или повреждённый профиль");
            Cipher c=Cipher.getInstance("AES/CBC/PKCS5Padding");c.init(Cipher.DECRYPT_MODE,new SecretKeySpec(Arrays.copyOfRange(derived,0,32),"AES"),new IvParameterSpec(iv));
            byte[] plain=c.doFinal(data);
            try{JSONObject p=new JSONObject(new String(plain,StandardCharsets.UTF_8));validate(p);return p;}finally{Arrays.fill(plain,(byte)0);}
        }finally{Arrays.fill(derived,(byte)0);}
    }
    public static void validate(JSONObject p) throws Exception {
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
        if(mode.equals("udp-h3"))validateUdp(p);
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
        if(u==null||!s.getString("vpsDomain").equals(u.optString("domain"))||s.optInt("udpPort",443)!=u.optInt("port")||!u.optString("password").matches("[A-Za-z0-9_-]{32,128}"))throw new IOException("UDP-профиль не соответствует серверу. Выберите HTTPS или установите UDP на сервере.");
    }
    public static String read(InputStream in) throws IOException {
        try(InputStream source=in;ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] buffer=new byte[8192];int n;
            while((n=source.read(buffer))!=-1){if(out.size()+n>1048576)throw new IOException("Файл больше 1 МБ");out.write(buffer,0,n);}
            return out.toString("UTF-8");
        }
    }
    private static String b64(byte[] b){return Base64.getEncoder().encodeToString(b);}
    private static byte[] un64(String b){return Base64.getDecoder().decode(b);}
}
