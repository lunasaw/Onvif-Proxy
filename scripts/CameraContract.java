package io.github.lunasaw.onvif.server;

import com.sun.net.httpserver.*;
import io.github.lunasaw.onvif.client.DigestClientFixture;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.w3c.dom.Element;
import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** No listener, connection, decoder or external device. Exercise real handlers on a mock exchange. */
public final class CameraContract {
    private static int checks;
    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        checks++;
    }
    private static final String DEVICE_PATH = "device_service";
    private static final String ORIGIN = "http://127.0.0.1:38888";
    private static final String TOKEN = "<tr2:ProfileToken>C2_main</tr2:ProfileToken>";
    private static final String STREAM = "<tr2:GetStreamUri><tr2:Protocol>RTSP</tr2:Protocol>"+TOKEN+"</tr2:GetStreamUri>";
    private static final String INFO = "<tds:GetDeviceInformation/>";
    private static final String C1 = "<timg:VideoSourceToken>C1</timg:VideoSourceToken>";

    static final class Exchange extends HttpExchange {
        final URI uri;
        final String body;
        final Headers headers = new Headers(), response = new Headers();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean closed;
        int status;
        Exchange(URI uri, String body) { this.uri = URI.create(uri.getRawPath()); this.body=body; }
        public String getRequestMethod() { return body == null ? "GET" : "POST"; }
        public Headers getRequestHeaders() { return headers; }
        public Headers getResponseHeaders() { return response; }
        public URI getRequestURI() { return uri; }
        public InputStream getRequestBody() { return new ByteArrayInputStream(xml(envelope(body))); }
        public OutputStream getResponseBody() {
            return new FilterOutputStream(out) {
                @Override public void close() { closed=true; }
            };
        }
        public void sendResponseHeaders(int code, long size) { status=code; }
        public int getResponseCode() { return status; }
        public void close() { closed=true; }
        public HttpContext getHttpContext() { throw new UnsupportedOperationException(); }
        public InetSocketAddress getRemoteAddress() { throw new UnsupportedOperationException(); }
        public InetSocketAddress getLocalAddress() { throw new UnsupportedOperationException(); }
        public String getProtocol() { return "HTTP/1.1"; }
        public Object getAttribute(String name) { throw new UnsupportedOperationException(); }
        public void setAttribute(String name,Object value) { throw new UnsupportedOperationException(); }
        public void setStreams(InputStream input, OutputStream output) { throw new UnsupportedOperationException(); }
        public HttpPrincipal getPrincipal() { throw new UnsupportedOperationException(); }
        String text() { return out.toString(StandardCharsets.UTF_8); }
        Element op() throws Exception { return operation(parse(out.toByteArray())); }
    }

    static final class Camera implements DeviceManagement, MediaProvider {
        final String serial;
        final UUID identity;
        Network network = new Network("02:00:00:00:00:07","192.168.1.7",24);
        Image image = new Image(50,50,50);
        int bitrate = 768;
        boolean rebooted, offline, busy;
        Exchange request;
        Camera(String name) { serial=name; identity=UUID.nameUUIDFromBytes(xml("group-a:"+name)); }
        public Network network() { return network; }
        public void network(Network next) { network=next; }
        public void reboot() {
            check(request.status==200 && request.closed && request.text().contains("SystemRebootResponse"),"response before callback");
            rebooted=true;
        }
        public List<Profile> profiles() {
            return List.of(new Profile("main","C1","H264",640,360,15,bitrate),new Profile("sub","C1","H264",320,180,10,768),
                new Profile("C2_main","C2","H265",640,360,15,768),new Profile("C2_sub","C2","H264",320,180,10,768));
        }
        public void bitrate(String token,int speed) {
            if (busy) throw new IllegalStateException();
            check("main".equals(token),"encoder token");
            bitrate=speed;
        }
        public Image image(String source) { return image; }
        public void image(String source,Integer b,Integer c,Integer s) {
            image=new Image(b==null?image.brightness():b,c==null?image.contrast():c,s==null?image.saturation():s);
        }
        public URI stream(String token) {
            if (offline && token.equals("main")) throw new IllegalStateException();
            return URI.create("rtsp://127.0.0.1:5000/"+token);
        }
        public byte[] jpeg(String token) {
            check(token.equals("C2_main"),"snapshot source");
            return new byte[]{-1,-40,7,-1,-39};
        }
    }

    private static final Map<UUID,OnvifServer> live=new HashMap<>();
    private static OnvifServer start(Camera c, boolean auth, String origin) throws IOException {
        var config=new OnvifServer.Config("127.0.0.1",0,0,c.stream("main"),c.stream("sub"),"camera",
            auth?"fixture":null,auth?"synthetic-pass":null,false);
        var options=new OnvifServer.Extensions(null,null,null,c,c,URI.create(origin),
            List.of("onvif://www.onvif.org/location/"+c.serial),false,auth);
        var transport=new OnvifServer.SharedEndpoint(38080,s->live.remove(c.identity,s));
        var sdk=new OnvifServer(config,new OnvifServer.Identity(c.identity,c.serial),ignored->{},transport,0,options);
        check(live.putIfAbsent(c.identity,sdk)==null,"duplicate boot");
        return sdk;
    }
    private static Exchange call(OnvifServer s, String path, String xml, int code) throws Exception {
        Exchange e=new Exchange(s.endpoint().resolve(path),xml);
        s.handle(e);
        check(e.status==code,"expected "+code+" got "+e.status+" on "+path+" "+xml);
        if (xml!=null && code!=404) check(e.op()!=null && (code==200)!=tag(e.op(),S,"Fault"),"SOAP reply");
        return e;
    }
    private static String probe(String method,String body) {
        return "<s:Envelope xmlns:s=\""+S+"\" xmlns:a=\""+WSA+"\" xmlns:d=\""+DISCOVERY+"\"><s:Header>"
            +element("a:Action",DISCOVERY+"/"+method)+element("a:MessageID","urn:uuid:fixture")
            +"</s:Header><s:Body><d:"+method+">"+body+"</d:"+method+"></s:Body></s:Envelope>";
    }
    private static void discovery(Camera c, OnvifServer a, OnvifServer b) throws Exception {
        byte[] scoped=xml(probe("Probe","<d:Scopes>onvif://www.onvif.org/location/D7</d:Scopes>"));
        check(b.groupProbe(scoped)==null && a.groupProbe(scoped)!=null,"scope separation");
        check(a.groupProbe(xml(probe("Probe","<d:Scopes MatchBy=\"unsupported\">x</d:Scopes>")))==null,"match rule");
        check(a.groupProbe(xml(probe("Probe","<d:Scopes>onvif://www.onvif.org/loc</d:Scopes>")))==null,"segment boundary");
        a.updateScopes(List.of("onvif://www.onvif.org/location/updated"));
        check(a.groupProbe(scoped)==null,"removed scope");
        var result=xml(probe("Resolve","<a:EndpointReference><a:Address>urn:uuid:"+c.identity+"</a:Address></a:EndpointReference>"));
        String answer=new String(a.groupProbe(result),StandardCharsets.UTF_8);
        check(answer.contains("<d:ResolveMatch>") && answer.contains("<d:MetadataVersion>2") && answer.contains(a.endpoint().toString())
            && answer.contains("<a:RelatesTo>urn:uuid:fixture") && b.groupProbe(result)==null,"resolve version address");
        var data=new DiscoveryMetadata(c.identity,List.of());
        for (boolean hello : List.of(true,false)) {
            var op=operation(parse(data.notice(hello,a.endpoint())));
            check(tag(op,DISCOVERY,hello?"Hello":"Bye") && value(child(op,WSA,"EndpointReference"),WSA,"Address")
                .equals("urn:uuid:"+c.identity),"lifecycle announcement");
        }
        check(a.localEndpoint().getPort()==38080 && a.endpoint().getPort()==38888,"published origin");
        check(call(a,DEVICE_PATH,"<tds:GetServices/>",200).text().contains(ORIGIN+a.groupContext()+"onvif/media2_service"),"published services");
        try { start(new Camera("invalid"),false,"http://192.168.12.50:80"); throw new AssertionError("boundary"); }
        catch (IllegalArgumentException expected) { checks++; }
    }

    private static void digest() throws Exception {
        try (var server=start(new Camera("secure"),true,ORIGIN)) {
            var denied=call(server,DEVICE_PATH,INFO,401);
            check(!denied.text().contains("SerialNumber"),"no protected data");
            String challenge=denied.response.getFirst("WWW-Authenticate");
            check(challenge.contains("algorithm=SHA-256"),"challenge");
            var request=new Exchange(server.endpoint(),INFO);
            request.headers.set("Authorization",DigestClientFixture.response(challenge,"synthetic-pass",server.endpoint()));
            server.handle(request);
            check(request.status==200 && request.text().contains(">secure<"),"authenticated info");
            var repeated=new Exchange(server.endpoint(),INFO);
            repeated.headers.putAll(request.headers);
            server.handle(repeated);
            check(repeated.status==401,"stale nonce counter");
        }
    }

    private static void media(Camera device,OnvifServer s) throws Exception {
        String m="media_service", m2="media2_service", im="imaging_service";
        var legacy=call(s,m,"<trt:GetProfiles/>",200);
        check(legacy.op().getElementsByTagNameNS(MEDIA,"Profiles").getLength()==3 && !legacy.text().contains("H265"),"legacy codec");
        var profiles=call(s,m2,"<tr2:GetProfiles><tr2:Type>All</tr2:Type></tr2:GetProfiles>",200);
        check(profiles.op().getElementsByTagNameNS(MEDIA2,"Profiles").getLength()==4 && profiles.text().contains("H265"),"four profiles");
        var filtered=call(s,m2,"<tr2:GetProfiles><tr2:Token>C2_main</tr2:Token><tr2:Type>VideoEncoder</tr2:Type></tr2:GetProfiles>",200);
        check(filtered.text().contains("H265") && !filtered.text().contains("VideoSource") && !filtered.text().contains("C2_sub"),"token/type");
        call(s,m2,"<tr2:GetProfiles><tr2:Type>Unknown</tr2:Type></tr2:GetProfiles>",400);
        String legacyStream="<trt:GetStreamUri><trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream>"
            +"<tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport></trt:StreamSetup>"
            +"<trt:ProfileToken>main</trt:ProfileToken></trt:GetStreamUri>";
        check(call(s,m,legacyStream,200).text().contains("/main<"),"legacy stream");
        call(s,m,legacyStream.replace("RTSP","unknown"),400);
        Set<String> uris=new HashSet<>();
        for (var profile:device.profiles()) {
            var reply=call(s,m2,STREAM.replace("C2_main",profile.token()),200);
            check(uris.add(value(reply.op(),MEDIA2,"Uri")) && reply.text().contains("/"+profile.token()+"<"),"isolated stream URI");
        }
        call(s,m2,STREAM.replace("RTSP","unknown"),400);
        call(s,m2,STREAM.replace("C2_main","bad"),400);
        device.offline=true;
        call(s,m2,STREAM.replace("C2_main","main"),500);
        call(s,m2,STREAM,200);
        device.offline=false;
        String options="<trt:GetVideoEncoderConfigurationOptions><trt:ProfileToken>main</trt:ProfileToken></trt:GetVideoEncoderConfigurationOptions>";
        var limits=call(s,m,options,200).text();
        check(limits.contains(">2048<") && limits.contains(">640<") && !limits.contains(">320<"),"option limits");
        String write="<trt:SetVideoEncoderConfiguration><trt:Configuration token=\"encoder-main\">"
            +"<tt:RateControl><tt:BitrateLimit>512</tt:BitrateLimit></tt:RateControl></trt:Configuration>"
            +"<trt:ForcePersistence>true</trt:ForcePersistence></trt:SetVideoEncoderConfiguration>";
        call(s,m,write,200);
        call(s,m,write.replace("512","2049"),400);
        call(s,m,write.replace("<tt:RateControl>","<tt:Encoding>H265</tt:Encoding><tt:RateControl>"),400);
        device.busy=true;
        call(s,m,write.replace("512","900"),500);
        device.busy=false;
        check(call(s,m,"<trt:GetVideoEncoderConfigurations/>",200).text().contains(">512<"),"encoder readback");
        check(call(s,im,"<timg:GetOptions>"+C1+"</timg:GetOptions>",200).text().contains(">100<"),"imaging options");
        String set="<timg:SetImagingSettings>"+C1+"<timg:ImagingSettings><tt:Brightness>75</tt:Brightness></timg:ImagingSettings></timg:SetImagingSettings>";
        call(s,im,set,200);
        call(s,im,set.replace("75","101"),400);
        call(s,im,set.replace("C1","C7"),400);
        check(call(s,im,"<timg:GetImagingSettings>"+C1+"</timg:GetImagingSettings>",200).text().contains(">75<")
            && device.image.contrast()==50,"imaging readback unchanged on faults");
        var uri=snapshot(s);
        var jpeg=call(s,uri.getPath(),null,200);
        check(jpeg.response.getFirst("Content-Type").equals("image/jpeg") && Instant.parse(jpeg.response.getFirst("X-Captured-At"))!=null
            && Arrays.equals(jpeg.out.toByteArray(),device.jpeg("C2_main")),"JPEG bytes and time");
        call(s,uri.getPath(),null,404);
        call(s,m2,"<tr2:GetSnapshotUri><tr2:ProfileToken>missing</tr2:ProfileToken></tr2:GetSnapshotUri>",400);
    }
    private static URI snapshot(OnvifServer s) throws Exception {
        return URI.create(value(call(s,"media2_service","<tr2:GetSnapshotUri>"+TOKEN+"</tr2:GetSnapshotUri>",200).op(),MEDIA2,"Uri"));
    }
    private static void network(Camera c,OnvifServer s) throws Exception {
        String get="<tds:GetNetworkInterfaces/>";
        check(call(s,DEVICE_PATH,get,200).text().contains(c.network.mac()),"virtual interface");
        String set="<tds:SetNetworkInterfaces><tds:InterfaceToken>eth0</tds:InterfaceToken><tds:NetworkInterface>"
            +"<tt:IPv4><tt:Manual><tt:Address>192.168.1.28</tt:Address><tt:PrefixLength>24</tt:PrefixLength></tt:Manual>"
            +"<tt:DHCP>false</tt:DHCP></tt:IPv4></tds:NetworkInterface></tds:SetNetworkInterfaces>";
        check(call(s,DEVICE_PATH,set,200).text().contains(">false<"),"immediate");
        call(s,DEVICE_PATH,set.replace("eth0","eth1"),400);
        call(s,DEVICE_PATH,set.replace("192.168.1.28","127.0.0.1"),400);
        call(s,DEVICE_PATH,set.replace("false","true"),400);
        check(call(s,DEVICE_PATH,get,200).text().contains("192.168.1.28"),"unchanged after fault");
    }

    public static void main(String[] args) throws Exception {
        Camera c=new Camera("D7");
        try (var b=start(new Camera("D8"),false,ORIGIN)) {
            var a=start(c,false,ORIGIN);
            discovery(c,a,b);
            network(c,a);
            media(c,a);
            var lease=snapshot(a);
            c.request=new Exchange(a.endpoint(),"<tds:SystemReboot/>");
            a.handle(c.request);
            check(c.rebooted,"reboot");
            a.close();
            check(a.groupProbe(xml(probe("Probe","")))==null,"removed discovery");
            call(a,DEVICE_PATH,INFO,404);
            check(call(b,DEVICE_PATH,INFO,200).text().contains(">D8<"),"other camera");
            try (var next=start(c,false,ORIGIN)) {
                check(next.endpoint().equals(a.endpoint()) && call(next,DEVICE_PATH,INFO,200).text().contains(">D7<"),"stable identity");
                check(call(next,DEVICE_PATH,"<tds:GetNetworkInterfaces/>",200).text().contains("192.168.1.28"),"network retained");
                check(call(next,"media_service","<trt:GetProfiles/>",200).text().contains(">512<"),"encoder retained");
                call(next,lease.getPath(),null,404);
            }
        }
        digest();
        for (int round=0;round<2;round++) {
            var expected=new LinkedHashMap<OnvifServer,String>();
            for (int i=0;i<32;i++) expected.put(start(new Camera("D"+i),false,ORIGIN),"D"+i);
            for (int poll=0;poll<3;poll++) for (var entry:expected.entrySet())
                check(call(entry.getKey(),DEVICE_PATH,INFO,200).text().contains(">"+entry.getValue()+"<"),"cold identity");
            List.copyOf(live.values()).forEach(OnvifServer::close);
            check(live.isEmpty(),"last lease released");
        }
        System.out.println("CameraContract checks="+checks+" mockColdBoots=64 skipped=0");
    }
}
