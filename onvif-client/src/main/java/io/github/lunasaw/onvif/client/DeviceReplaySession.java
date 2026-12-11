package io.github.lunasaw.onvif.client;

import java.io.*;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.BiFunction;

/** Single-viewer, serialized RTSP/TCP recording session. The caller supplies a connected,
 * authorized device transport, its vetted aggregate URI and the admitted recording interval.
 * A single consumer drives control and video reads on its worker thread. */
public final class DeviceReplaySession implements AutoCloseable {
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss",Locale.ROOT)
        .withZone(ZoneOffset.UTC);
    private final Socket socket;
    private final URI aggregate;
    private final Instant from,to;
    private final BiFunction<String,URI,String> authorization;
    private final DataInputStream in;
    private final OutputStream out;
    private String session;
    private URI playbackTarget;
    private int cseq;
    private boolean playing;

    public DeviceReplaySession(Socket socket, URI aggregate, Instant from, Instant to,
                              BiFunction<String,URI,String> authorization) throws IOException {
        if (!from.isBefore(to)) throw new IllegalArgumentException("Empty recording interval");
        this.socket=socket;
        this.aggregate=aggregate;
        this.playbackTarget=aggregate;
        this.from=from;
        this.to=to;
        this.authorization=authorization;
        socket.setSoTimeout(4000);
        in=new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        out=socket.getOutputStream();
    }
    private URI deviceTarget(URI base, String control) throws IOException {
        URI target;
        try { target = base.resolve(control); }
        catch (IllegalArgumentException e) { throw new IOException("Invalid SDP control URI", e); }
        if (!aggregate.getScheme().equalsIgnoreCase(target.getScheme())
                || target.getHost()==null || !aggregate.getHost().equalsIgnoreCase(target.getHost())
                || (aggregate.getPort()==-1?554:aggregate.getPort())!=(target.getPort()==-1?554:target.getPort())
                || target.getUserInfo()!=null || target.getFragment()!=null) {
            throw new IOException("Control URI outside admitted RTSP origin");
        }
        return target;
    }

    public void setup() throws IOException {
        if (session!=null) throw new IllegalStateException("Session already established");
        var description=exchange("DESCRIBE",aggregate,"Accept: application/sdp\r\n");
        var headers=description.headers();
        if (!"application/sdp".equalsIgnoreCase(headers.getOrDefault("Content-Type","").split(";",2)[0].trim()))
            throw new IOException("Expected an SDP description");
        URI base=deviceTarget(aggregate,headers.getOrDefault("Content-Base",
            headers.getOrDefault("Content-Location",aggregate.toASCIIString())));
        boolean media=false;
        boolean video=false;
        URI track=null;
        for (String line : new String(description.body(),StandardCharsets.UTF_8).split("\\r?\\n")) {
            if (line.startsWith("m=")) {
                media=true;
                video=line.startsWith("m=video ");
            } else if (line.startsWith("a=control:")) {
                String control=line.substring("a=control:".length()).trim();
                if (control.isEmpty()) throw new IOException("Empty SDP control");
                if (!media && !control.equals("*")) playbackTarget=deviceTarget(base,control);
                if (video && !control.equals("*") && track==null) track=deviceTarget(base,control);
            }
        }
        if (track==null) throw new IOException("Missing video track control");
        setupTrack(track);
    }

    private void setupTrack(URI track) throws IOException {
        if(session!=null 
                || !Objects.equals(aggregate.getScheme(),track.getScheme())) throw new IllegalArgumentException("Invalid setup");
        var response=exchange("SETUP",track,"Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n").headers();
        session=response.getOrDefault("session","").split(";",2)[0];
        if(session.isBlank() || !response.getOrDefault("transport","").contains("interleaved=0-1")) {
            socket.close(); throw new IOException("Device did not establish requested transport");
        }
    }
    private static String utc(Instant value) {
        String fraction=value.getNano()==0 ? "" : String.format(Locale.ROOT,".%09d",value.getNano()).replaceFirst("0+$","");
        return UTC.format(value)+fraction+"Z";
    }
    public int play(Instant start, Instant end) throws IOException {
        if (session==null) throw new IllegalStateException("SETUP required");
        if (start.isBefore(from) || end.isAfter(to) || !start.isBefore(end))
            throw new IllegalArgumentException("Outside authorized recording interval");
        exchange("PLAY",playbackTarget,"Range: clock="+utc(start)+"-"+utc(end)+"\r\n"+(playing?"Immediate: yes\r\n":""));
        playing=true;
        return cseq;
    }
    private byte[] payload() throws IOException {
        int length=in.readUnsignedShort();
        byte[] bytes=new byte[length];
        in.readFully(bytes);
        return bytes;
    }
    public byte[] packet() throws IOException {
        while(true) {
            if(in.readUnsignedByte()!='$') throw new IOException("Expected interleaved media");
            int channel=in.readUnsignedByte();
            byte[] bytes=payload();
            if(channel==0) return bytes;
        }
    }
    private record Response(Map<String,String> headers, byte[] body) {}
    private Response exchange(String method,URI target,String fields) throws IOException {
        String auth=authorization.apply(method,target);
        if(auth!=null && (auth.indexOf('\r')>=0 || auth.indexOf('\n')>=0)) throw new IllegalArgumentException("Invalid authorization");
        String request=method+" "+target.toASCIIString()+" RTSP/1.0\r\nCSeq: "+(++cseq)+(auth==null?"":"\r\nAuthorization: "+auth)+
            "\r\nRequire: onvif-replay\r\n"+(session==null?"":"Session: "+session+"\r\n")+fields+"\r\n";
        out.write(request.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        int first;
        while((first=in.readUnsignedByte())=='$') {in.readUnsignedByte();payload();}
        String status=(char)first+line();
        Map<String,String> headers=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for(String row;!(row=line()).isEmpty();) {
            int colon=row.indexOf(':');
            if(colon<1) throw new IOException("Invalid response header");
            headers.put(row.substring(0,colon),row.substring(colon+1).trim());
        }
        int length=Integer.parseInt(headers.getOrDefault("Content-Length","0"));
        if (length<0 || length>65536) throw new IOException("Unexpected response length");
        byte[] body=new byte[length];
        in.readFully(body);
        if(!Integer.toString(cseq).equals(headers.get("CSeq")) || !status.startsWith("RTSP/1.0 200 ")
           || (session!=null && !session.equals(headers.getOrDefault("Session","").split(";",2)[0])))
            throw new IOException("Device did not acknowledge "+method);
        return new Response(headers,body);
    }
    private String line() throws IOException {
        var text=new StringBuilder();
        while(text.length()<8192) {
            int ch=in.readUnsignedByte();
            if(ch=='\r' && in.readUnsignedByte()=='\n') return text.toString();
            text.append((char)ch);
        }
        throw new IOException("Response line too long");
    }
    public void close() throws IOException {
        try {if(session!=null && !socket.isClosed()) exchange("TEARDOWN",playbackTarget,"");}
        finally {session=null;socket.close();}
    }
}
