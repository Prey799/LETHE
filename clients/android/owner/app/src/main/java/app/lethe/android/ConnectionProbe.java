package app.lethe.android;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.*;

/** HTTPS through the selected SOCKS engine, including remote DNS and TLS validation. */
final class ConnectionProbe {
    static String check(int port) throws Exception {
        String host="api.ipify.org";
        try(Socket socket=new Socket()){
            socket.connect(new InetSocketAddress("127.0.0.1",port),3000);socket.setSoTimeout(12000);
            DataInputStream in=new DataInputStream(socket.getInputStream());OutputStream out=socket.getOutputStream();
            out.write(new byte[]{5,1,0});out.flush();
            if(in.readUnsignedByte()!=5||in.readUnsignedByte()!=0)throw new IOException("Прокси не ответил на проверку");
            byte[] name=host.getBytes(StandardCharsets.US_ASCII);
            out.write(new byte[]{5,1,0,3,(byte)name.length});out.write(name);out.write(new byte[]{1,(byte)187});out.flush();
            if(in.readUnsignedByte()!=5||in.readUnsignedByte()!=0)throw new IOException("Сервер VPN не подтвердил соединение");
            in.readUnsignedByte();int kind=in.readUnsignedByte();int length=kind==1?4:kind==4?16:kind==3?in.readUnsignedByte():-1;
            if(length<0)throw new IOException("Некорректный ответ прокси");byte[] rest=new byte[length+2];in.readFully(rest);
            try(SSLSocket tls=(SSLSocket)((SSLSocketFactory)SSLSocketFactory.getDefault()).createSocket(socket,host,443,true)){
                SSLParameters params=tls.getSSLParameters();params.setEndpointIdentificationAlgorithm("HTTPS");tls.setSSLParameters(params);tls.setSoTimeout(12000);tls.startHandshake();
                tls.getOutputStream().write(("GET / HTTP/1.0\r\nHost: "+host+"\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                BufferedReader reader=new BufferedReader(new InputStreamReader(tls.getInputStream(),StandardCharsets.US_ASCII));
                String line=reader.readLine();if(line==null||!line.matches("HTTP/1\\.[01] 200(?: .*)?"))throw new IOException("HTTPS-проверка выхода не пройдена");
                int count=0;while((line=reader.readLine())!=null&&!line.isEmpty()){if((count+=line.length())>16384)throw new IOException("Ответ проверки слишком большой");}
                char[] buffer=new char[64];StringBuilder body=new StringBuilder();int n;
                while((n=reader.read(buffer))!=-1){if(body.length()+n>128)throw new IOException("Ответ проверки слишком большой");body.append(buffer,0,n);}
                String ip=body.toString().trim();if(!ProfileStore.isIp(ip))throw new IOException("Некорректный адрес выхода");return ip;
            }
        }
    }
}
