package com.blckswan.blckchat;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;

/**
 * Explicit, foreground-only public-key discovery over a shared Wi-Fi LAN.
 *
 * Phone A and B each advertise a temporary _blckchat42._tcp. NSD service.
 * The peer fetches ONLY the BC42K public-key code over a short, bounded TCP
 * exchange. No private keys, SMS plaintext, user names or phone numbers cross
 * this connection. The exchange is NOT authenticated: an attacker on the same
 * network can substitute a key. Safety-code verification remains mandatory.
 *
 * Not a LAN chat transport, a remote gateway, or an automatic trust mechanism.
 */
public final class WifiPairing {
    public interface Listener {
        void onStatus(String status);
        void onPublicKey(String code);
        void onError(String explanation);
    }

    private static final String SERVICE_TYPE="_blckchat42._tcp.";
    private static final int TTL_MS=120000;
    private static final int LIMIT=256;
    private final Context context;
    private final NsdManager nsd;
    private final Listener listener;
    private final String myPublic;
    private final Set<String> pending=new HashSet<>();
    private volatile boolean running=false;
    private volatile boolean accepted=false;
    private ServerSocket socket;
    private NsdManager.RegistrationListener registration;
    private NsdManager.DiscoveryListener discovery;
    private WifiManager.MulticastLock multicast;
    private String myServiceName;

    public WifiPairing(Context context,String myPublic,Listener listener) {
        this.context=context.getApplicationContext();
        this.myPublic=myPublic;
        this.listener=listener;
        this.nsd=(NsdManager)this.context.getSystemService(Context.NSD_SERVICE);
        if(!isPublicKeyCode(myPublic))
            throw new IllegalArgumentException("Ugyldig lokal offentlig nøkkel");
    }

    public static boolean isPublicKeyCode(String input) {
        return input!=null && input.matches("BC42K\\|1\\|[A-Za-z0-9_-]{100,160}");
    }

    public static String keyFromInvitation(String input) {
        if(input==null)return null;
        String text=input.trim();
        if(text.length()>3500)return null;
        int direct=text.indexOf("BC42K|1|");
        if(direct>=0) {
            String remaining=text.substring(direct);
            int end=remaining.indexOf(' ');
            if(end>=0)remaining=remaining.substring(0,end);
            int nl=remaining.indexOf('\n');
            if(nl>=0)remaining=remaining.substring(0,nl);
            if(isPublicKeyCode(remaining))return remaining;
        }
        int marker=text.indexOf("#k=");
        if(marker<0)marker=text.indexOf("?k=");
        if(marker<0)return null;
        // Only the official site is accepted as a remote invitation.
        int start=text.lastIndexOf("https://",marker);
        if(start<0)return null;
        String prefix=text.substring(start,marker);
        if(!prefix.equals("https://bspippi1337.github.io/blckchat/join.html"))
            return null;
        String key=text.substring(marker+3).split("[\\s&#?]",2)[0];
        String code="BC42K|1|"+key;
        return isPublicKeyCode(code)?code:null;
    }

    private InetAddress wifiAddress() throws Exception {
        ConnectivityManager cm=(ConnectivityManager)context.getSystemService(
            Context.CONNECTIVITY_SERVICE);
        for(Network network:cm.getAllNetworks()) {
            NetworkCapabilities caps=cm.getNetworkCapabilities(network);
            if(caps==null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                continue;
            LinkProperties links=cm.getLinkProperties(network);
            if(links==null)continue;
            for(LinkAddress address:links.getLinkAddresses()) {
                InetAddress ip=address.getAddress();
                if(ip instanceof Inet4Address &&
                   !ip.isLoopbackAddress() && !ip.isLinkLocalAddress())
                    return ip;
            }
        }
        throw new IllegalStateException("Begge telefonene må være på samme Wi-Fi med lokal IPv4-adresse.");
    }

    public synchronized void start() throws Exception {
        if(running)return;
        if(nsd==null)throw new IllegalStateException("Android NSD er ikke tilgjengelig.");
        InetAddress ip=wifiAddress();
        ServerSocket server=new ServerSocket();
        server.setReuseAddress(false);
        try {
            server.bind(new InetSocketAddress(ip,0),12);
            server.setSoTimeout(850);
        }catch(Exception e) {
            try{server.close();}catch(Exception ignored){}
            throw e;
        }
        socket=server;
        running=true;
        accepted=false;
        myServiceName=null;
        final byte[] random=new byte[4];
        new SecureRandom().nextBytes(random);
        StringBuilder suffix=new StringBuilder();
        for(byte b:random)
            suffix.append(Character.forDigit((b&255)>>>4,16))
                  .append(Character.forDigit(b&15,16));
        String serviceName="BC42-"+suffix.toString();

        WifiManager wifi=(WifiManager)context.getApplicationContext()
            .getSystemService(Context.WIFI_SERVICE);
        if(wifi!=null) {
            multicast=wifi.createMulticastLock("BLCKCHAT42-WIFI-PAIR");
            multicast.setReferenceCounted(false);
            multicast.acquire();
        }

        NsdServiceInfo service=new NsdServiceInfo();
        service.setServiceName(serviceName);
        service.setServiceType(SERVICE_TYPE);
        service.setPort(server.getLocalPort());

        registration=new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo info) {
                synchronized(WifiPairing.this){myServiceName=info.getServiceName();}
                report("BLCKCHAT er synlig. Søker etter andre telefoner på samme Wi-Fi …");
            }
            @Override public void onRegistrationFailed(NsdServiceInfo info,int code) {
                fail("Wi-Fi-annonsering feilet ("+code+").");
            }
            @Override public void onServiceUnregistered(NsdServiceInfo info){}
            @Override public void onUnregistrationFailed(NsdServiceInfo info,int code){}
        };
        discovery=new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String type) {
                report("Søker etter BLCKCHAT på Wi-Fi. Maksimalt to minutter.");
            }
            @Override public void onStartDiscoveryFailed(String type,int code) {
                fail("Kunne ikke søke etter telefoner ("+code+").");
            }
            @Override public void onStopDiscoveryFailed(String type,int code){}
            @Override public void onDiscoveryStopped(String type){}
            @Override public void onServiceLost(NsdServiceInfo info){}
            @Override public void onServiceFound(NsdServiceInfo info) {
                synchronized(WifiPairing.this) {
                    if(!running || accepted || (myServiceName!=null &&
                        myServiceName.equals(info.getServiceName())) ||
                        !pending.add(info.getServiceName()))return;
                }
                nsd.resolveService(info,new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo item,int code) {
                        synchronized(WifiPairing.this){pending.remove(info.getServiceName());}
                    }
                    @Override public void onServiceResolved(NsdServiceInfo found) {
                        if(!running || accepted || found.getPort()<1)return;
                        new Thread(()->requestPublicKey(found),
                            "blckchat-local-pair-client").start();
                    }
                });
            }
        };

        try {
            nsd.registerService(service,NsdManager.PROTOCOL_DNS_SD,registration);
            nsd.discoverServices(SERVICE_TYPE,NsdManager.PROTOCOL_DNS_SD,discovery);
        }catch(Exception e) {
            stop();
            throw e;
        }
        new Thread(()->acceptLoop(server),"blckchat-local-pair-server").start();
        new Thread(()->{
            try{Thread.sleep(TTL_MS);}catch(InterruptedException ignored){}
            if(running) {
                report("Wi-Fi-søk avsluttet etter to minutter.");
                stop();
            }
        },"blckchat-local-pair-expiry").start();
    }

    private void acceptLoop(ServerSocket server) {
        while(running && !server.isClosed()) {
            try {
                Socket client=server.accept();
                client.setSoTimeout(2400);
                try {
                    BufferedWriter out=new BufferedWriter(new OutputStreamWriter(
                        client.getOutputStream(),StandardCharsets.US_ASCII));
                    out.write(myPublic);
                    out.write('\n');
                    out.flush();
                }finally {
                    client.close();
                }
            }catch(java.net.SocketTimeoutException expected) {
                // Check lifecycle and timeout again.
            }catch(Exception e) {
                if(running)report("Lokal nøkkelutveksling kunne ikke fullføres.");
            }
        }
    }

    static String readPublicKey(BufferedReader reader) throws Exception {
        StringBuilder sb=new StringBuilder();
        for(int i=0;i<=LIMIT;i++) {
            int ch=reader.read();
            if(ch==-1 || ch=='\n')break;
            if(ch<32 || ch>126)throw new SecurityException("Ugyldig nettverksnøkkel.");
            if(sb.length()>=LIMIT)throw new SecurityException("For lang nettverksnøkkel.");
            sb.append((char)ch);
        }
        String code=sb.toString();
        if(!isPublicKeyCode(code))
            throw new SecurityException("Enheten svarte ikke med en BLCKCHAT-nøkkel.");
        return code;
    }

    private InetAddress resolvedIpv4(NsdServiceInfo peer) {
        if(android.os.Build.VERSION.SDK_INT>=34) {
            for(InetAddress host:peer.getHostAddresses()) {
                if(host instanceof Inet4Address)return host;
            }
        }
        InetAddress fallback=peer.getHost();
        return fallback instanceof Inet4Address?fallback:null;
    }

    private void bindWifi(Socket outgoing) throws Exception {
        ConnectivityManager cm=(ConnectivityManager)context.getSystemService(
            Context.CONNECTIVITY_SERVICE);
        for(Network net:cm.getAllNetworks()) {
            NetworkCapabilities caps=cm.getNetworkCapabilities(net);
            if(caps!=null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                net.bindSocket(outgoing);
                return;
            }
        }
        throw new IllegalStateException("Ingen aktiv Wi-Fi-forbindelse");
    }

    private void requestPublicKey(NsdServiceInfo peer) {
        try(Socket connection=new Socket()) {
            InetAddress ip=resolvedIpv4(peer);
            if(ip==null)throw new IllegalStateException(
                "Wi-Fi-enheten mangler støttet IPv4-adresse");
            bindWifi(connection);
            connection.connect(new InetSocketAddress(ip,peer.getPort()),2500);
            connection.setSoTimeout(2400);
            BufferedReader reader=new BufferedReader(new InputStreamReader(
                connection.getInputStream(),StandardCharsets.US_ASCII));
            String code=readPublicKey(reader);
            if(!running || code.equals(myPublic))return;
            synchronized(this) {
                if(accepted || !running)return;
                accepted=true;
            }
            report("En BLCKCHAT-telefon er funnet. Importerer offentlig nøkkel …");
            listener.onPublicKey(code);
            // Keep advertising to let the other phone find our key.
        }catch(Exception e) {
            if(running)report("En oppdaget telefon svarte ikke. Søker videre …");
            synchronized(this) {pending.remove(peer.getServiceName());}
        }
    }

    private void report(String message) {if(running)listener.onStatus(message);}
    private void fail(String message) {
        listener.onError(message);
        stop();
    }

    public synchronized void stop() {
        if(!running)return;
        running=false;
        if(discovery!=null)try{nsd.stopServiceDiscovery(discovery);}
            catch(Exception ignored){}
        if(registration!=null)try{nsd.unregisterService(registration);}
            catch(Exception ignored){}
        if(socket!=null)try{socket.close();}catch(Exception ignored){}
        if(multicast!=null && multicast.isHeld())multicast.release();
        multicast=null;
        socket=null;
        registration=null;
        discovery=null;
        pending.clear();
    }
}
