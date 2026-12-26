package io.github.lunasaw.onvif.server;

import io.github.lunasaw.onvif.client.EventClient;
import io.github.lunasaw.onvif.client.EventClientPeer;
import io.github.lunasaw.onvif.client.OnvifClient.Credentials;
import io.github.lunasaw.onvif.client.OnvifClient.OnvifException;
import io.github.lunasaw.onvif.client.EventClient.DetailedNotification;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** In-memory SOAP contracts using a mock clock and property source. Never starts a listener. */
public final class SharedControlsContract {
    private static final String ORIGIN = "http://mock.invalid";
    private static final String EVENTS_PATH = OnvifEvents.PATH;
    private static final String MOTION = "RuleEngine/CellMotionDetector/Motion";
    private static final String MAIN = element("tptz:ProfileToken","main");
    private static final String SELECT = "<tev:Filter><wsnt:TopicExpression>tns1:" + MOTION + "</wsnt:TopicExpression>"
        + "<wsnt:MessageContent Dialect=\"" + EventFilter.ITEM + "\">boolean(//tt:SimpleItem"
        + "[@Name='VideoSourceConfigurationToken' and @Value='C1'])</wsnt:MessageContent></tev:Filter>";

    private static void require(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }

    private static Element parseBody(String body) throws Exception {
        return operation(parse(xml(envelope(body))));
    }

    private static Element check(Reply reply, String op, int status) throws Exception {
        require(reply.status() == status, op + " expected " + status + ", got " + reply.status());
        Element body = parseBody(reply.body());
        String expected = status == 200 ? op + "Response" : "s:Fault";
        require(body.getTagName().equals(expected), expected);
        return body;
    }

    private static Element ptz(OnvifPtz head, String op, String data, int status) throws Exception {
        String name = "tptz:" + op;
        Element command = parseBody("<" + name + ">" + MAIN + data + "</" + name + ">");
        return check(head.dispatch(command), name, status);
    }

    private static void move(OnvifPtz head, String axes, String timeout, int status) throws Exception {
        ptz(head,"ContinuousMove","<tptz:Velocity>" + axes + "</tptz:Velocity>" + element("tptz:Timeout", timeout),status);
    }

    private static void motion() throws Exception {
        AtomicLong now = new AtomicLong();
        LocalPtz model = new LocalPtz(now::get);
        OnvifPtz service = new OnvifPtz(model);
        move(service,"<tt:Zoom x='0.1'/>","PT3S",200);
        move(service,"<tt:PanTilt x='0.4' y='0'/>","PT0.5S",200);
        ptz(service,"SetPreset","",409);
        require(model.presets("").isEmpty(), "rejected moving preset");
        now.addAndGet(1_000_000_000L);
        var status = model.status("");
        require(!status.panTiltMoving() && status.zoomMoving(), "deadlines are per axis");
        require(status.position().pan() == .2 && status.position().zoom() == .1, "missing zoom preserves velocity");
        move(service,"<tt:Zoom x='0'/>","PT1S",200);
        require(!model.status("").zoomMoving(), "explicit zero");
        move(service,"<tt:PanTilt x='0.2' y='0'/>","PT0S",400);
        move(service,"<tt:PanTilt x='0.2' y='0'/>","PT0.1S",200);
        move(service,"<tt:PanTilt x='-0.2' y='0'/>","PT2S",200);
        now.addAndGet(500_000_000L);
        require(model.status("").panTiltMoving(), "older timer cannot stop a new move");
        ptz(service,"Stop",element("tptz:Zoom","true"),200);
        require(model.status("").panTiltMoving(), "selective stop");
        ptz(service,"Stop","",200);
        ptz(service,"Stop","",200);
        var token = value(ptz(service,"SetPreset",element("tptz:PresetName","A&B"),200),PTZ,"PresetToken");
        var key = element("tptz:PresetToken",token);
        var saved = model.status("").position();
        ptz(service,"AbsoluteMove","<tptz:Position><tt:Zoom x='-1'/></tptz:Position>",400);
        ptz(service,"RelativeMove","<tptz:Translation><tt:Zoom x='0.5'/></tptz:Translation>",200);
        ptz(service,"GotoPreset",key,200);
        require(saved.equals(model.status("").position()),"preset recall");
        ptz(service,"RemovePreset",key,200);
        ptz(service,"GotoPreset",key,400);
    }

    private static final class MockSource implements EventSource {
        Consumer<List<State>> receiver;
        final List<State> states = new ArrayList<>();
        final Instant utc = Instant.parse("2025-01-01T12:34:56Z");
        MockSource() {
            for (String source : List.of("C1","C2"))
                for (Topic topic : Topic.values()) states.add(new State(source,topic,false,utc,""));
        }
        public Runnable attach(Consumer<List<State>> listener) {
            receiver = listener;
            listener.accept(List.copyOf(states));
            return () -> receiver = null;
        }
        void set(String channel, Topic topic, boolean active) {
            int index = ("C1".equals(channel) ? 0 : Topic.values().length) + topic.ordinal();
            states.set(index,new State(channel,topic,active,utc,"alarm-1"));
            receiver.accept(List.copyOf(states));
        }
        void motion(boolean active) { set("C1",Topic.MOTION,active); }
    }

    private static Element call(OnvifEvents port, String path, String op, String data, int status) throws Exception {
        var command = parseBody("<" + op + ">" + data + "</" + op + ">");
        return check(port.dispatch(path,command), op, status);
    }

    private static String subscribe(OnvifEvents port, String fields) throws Exception {
        var reply = call(port,EVENTS_PATH,"tev:CreatePullPointSubscription",fields,200);
        var ref = child(reply,EVENTS,"SubscriptionReference");
        return URI.create(value(ref,WSA10,"Address")).getPath();
    }

    private static List<DetailedNotification> pull(OnvifEvents port, String path, int limit, String timeout, int status)
            throws Exception {
        var response = call(port,path,"tev:PullMessages",
            element("tev:Timeout",timeout) + element("tev:MessageLimit",Integer.toString(limit)),status);
        return status == 200 ? EventClient.decodePullMessages(response,limit).notifications() : List.of();
    }

    private static List<DetailedNotification> drain(OnvifEvents port, String path) throws Exception {
        return pull(port,path,17,"PT0S",200);
    }

    private static DetailedNotification one(OnvifEvents port, String path, String operation, boolean active) throws Exception {
        var rows = drain(port,path);
        require(rows.size() == 1, "one property only");
        var row = rows.get(0);
        require(row.propertyOperation().equals(operation) && row.data().get("IsMotion").equals(String.valueOf(active))
            && row.topic().equals("tns1:" + MOTION), "property value or operation");
        require("C1".equals(row.source().get("VideoSourceConfigurationToken")), "source");
        return row;
    }

    private static void properties() throws Exception {
        var source = new MockSource();
        try (var port = new OnvifEvents(ORIGIN,source); var other = new OnvifEvents(ORIGIN,new MockSource())) {
            var properties = call(port,EVENTS_PATH,"tev:GetEventProperties","",200);
            for (String tag : List.of("Motion","Tamper","SignalLoss","StorageFailure"))
                require(properties.getElementsByTagName(tag).getLength() == 1, "advertised " + tag);
            for (String bad : List.of(SELECT.replace(MOTION,"Unknown"), SELECT.replace("C1","C3"),
                    SELECT + SELECT, SELECT.replace(EventFilter.ITEM,"invalid"), SELECT.replace("tev:Filter","wsnt:Filter")))
                call(port,EVENTS_PATH,"tev:CreatePullPointSubscription",bad,400);
            require(port.subscriptionCount() == 0,"invalid subscriptions allocate nothing");
            var first = subscribe(port,SELECT);
            var second = subscribe(port,SELECT);
            var peer = subscribe(other,SELECT);
            one(port,first,"Initialized",false);
            one(port,second,"Initialized",false);
            one(other,peer,"Initialized",false);
            var union = subscribe(port, SELECT.replace(MOTION,"VideoSource/Tamper|tns1:VideoSource/SignalLoss"
                    + "|tns1:Device/Hardware/StorageFailure"));
            require(drain(port,union).size() == 3, "topic union");
            source.set("C1",EventSource.Topic.TAMPER,true);
            source.set("C2",EventSource.Topic.MOTION,true);
            require(drain(port,union).size() == 1 && drain(port,first).isEmpty(),"source and topic isolation");
            for (boolean active : new boolean[]{true,false}) {
                source.motion(active);
                source.motion(active);
                var row = one(port,first,"Changed",active);
                require(row.equals(one(port,second,"Changed",active)), "independent cursors");
                require(source.utc.equals(Instant.parse(row.utc())) && row.data().get("EventId").equals("alarm-1"),
                    "event identity and UTC preserved");
                require(drain(other,peer).isEmpty() && drain(port,first).isEmpty(), "idempotence and device isolation");
                call(port,first,"tev:SetSynchronizationPoint","",200);
                one(port,first,"Initialized",active);
            }
            source.receiver.accept(List.of());
            one(port,first,"Deleted",false);
        }
        require(source.receiver == null, "listener detached");
        try (var legacy = new OnvifEvents(ORIGIN)) {
            var fixture = drain(legacy,subscribe(legacy,""));
            require(fixture.size() == 2 && fixture.get(0).data().get("IsMotion").equals("true")
                && fixture.get(1).data().get("IsMotion").equals("false"), "legacy synthetic pair");
        }
    }

    private static void backpressure() throws Exception {
        var source = new MockSource();
        try (var port = new OnvifEvents(ORIGIN,source)) {
            var path = subscribe(port,SELECT);
            pull(port,path,0,"PT0S",400);
            one(port,path,"Initialized",false);
            for (int i=0;i<18;i++) source.motion(i%2==0);
            var rows = drain(port,path);
            require(rows.size()==16 && drain(port,path).size()==2, "limit 17 split into bounded batches");
            long last = 0;
            for (var row : rows) {
                long seq = Long.parseLong(row.data().get("Sequence"));
                require(seq>last,"ordered sequence");
                last = seq;
            }
            for (int i=0;i<66;i++) source.motion(i%2==0);
            require(port.droppedCount()==2,"queue overflow count");
            pull(port,path,1,"PT0S",409);
            call(port,path,"tev:SetSynchronizationPoint","",200);
            one(port,path,"Initialized",false);
            require(drain(port,path).isEmpty(),"sync replaces stale changes");
        }
    }

    private static void leases() throws Exception {
        var source = new MockSource();
        try (var port = new OnvifEvents(ORIGIN,source)) {
            var gone = subscribe(port,element("tev:InitialTerminationTime","PT0.000000001S"));
            pull(port,gone,1,"PT0S",404);
            var sub = subscribe(port,SELECT);
            one(port,sub,"Initialized",false);
            call(port,sub,"wsnt:Renew",element("wsnt:TerminationTime","PT30S"),200);
            var pending = new FutureTask<>(() -> pull(port,sub,1,"PT5S",404));
            Thread worker = new Thread(pending,"mock-pull");
            worker.start();
            long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while (worker.getState()!=Thread.State.TIMED_WAITING && System.nanoTime()-end<0) Thread.yield();
            pull(port,sub,1,"PT0S",409);
            call(port,sub,"wsnt:Unsubscribe","",200);
            pending.get(2,TimeUnit.SECONDS);
            require(port.subscriptionCount()==0,"unsubscribed");
            for (int i=0;i<24;i++) subscribe(port,"");
            call(port,EVENTS_PATH,"tev:CreatePullPointSubscription","",429);
        }
        require(source.receiver == null, "listener removed on close");
    }

    private static void losslessLifecycle() throws Exception {
        var source = new MockSource();
        var wait = Duration.ofMillis(1);
        try (var port = new OnvifEvents(ORIGIN, source)) {
            var client = EventClientPeer.connect(URI.create(ORIGIN + EVENTS_PATH), false, (uri, request, authorization) -> {
                var reply = port.dispatch(uri.getPath(), operation(parse(request)));
                return new EventClientPeer.Reply(reply.status(), xml(envelope(reply.body())));
            });
            var capabilities = client.getEventProperties(null);
            require(capabilities.supports(TOPIC, MOTION), "real advertised motion");
            require(!capabilities.supports(TOPIC, "VideoSource/MotionAlarm"), "no unadvertised motion");
            require(port.subscriptionCount() == 0, "properties did not allocate");
            try {
                client.subscribe(Duration.ofSeconds(60), List.of(MOTION), "C3", null);
                throw new AssertionError("unknown source accepted");
            } catch (OnvifException expected) {
                require(expected.status() == 400 && port.subscriptionCount() == 0, "rejected without allocation");
            }
            var sub = client.subscribe(Duration.ofSeconds(60), List.of(MOTION), "C1", null);
            require(port.subscriptionCount() == 1, "subscription allocated");
            var initial = client.pullLosslessV1(sub, wait, 10, null);
            require(initial.notifications().size() == 1 && initial.rejections().isEmpty(), "initial notification");
            var baseline = initial.notifications().get(0);
            require(TOPIC.equals(baseline.topic().namespaceUri()) && MOTION.equals(baseline.topic().localPath())
                && "Initialized".equals(baseline.propertyOperation()), "metadata and baseline preserved");
            require(baseline.source().equals(List.of(new EventClient.SimpleItem("VideoSourceConfigurationToken", "C1"))),
                "selected channel");
            require(client.pullLosslessV1(sub, wait, 10, null).notifications().isEmpty(), "empty pull");
            source.motion(true);
            var changed = client.pullLosslessV1(sub, wait, 10, null).notifications().get(0);
            require("Changed".equals(changed.propertyOperation()) && "alarm-1".equals(changed.sourceEventId())
                && source.utc.equals(Instant.parse(changed.utc())), "provider change");
            require(changed.sourceSequence() != null && changed.sequenceScope() == null
                && changed.sourceNotificationId() == null, "provider did not guarantee a stable sequence scope or ID");
            var next = client.renew(sub, Duration.ofSeconds(120), null);
            require(sub.endpoint().equals(next.endpoint()) && Instant.parse(next.terminationTime())
                .isAfter(Instant.parse(sub.terminationTime())) && port.subscriptionCount() == 1, "renew same subscription");
            client.setSynchronizationPoint(next, null);
            var sync = client.pullLosslessV1(next, wait, 10, null).notifications();
            require(sync.size() == 1 && "Initialized".equals(sync.get(0).propertyOperation()), "synchronization");
            client.unsubscribe(next, null);
            require(port.subscriptionCount() == 0, "released");
            for (boolean pull : List.of(true, false)) {
                try {
                    if (pull) client.pullLosslessV1(next, wait, 10, null);
                    else client.unsubscribe(next, null);
                    throw new AssertionError("released point accepted");
                } catch (OnvifException expected) {
                    require(expected.status() == 404 && port.subscriptionCount() == 0, "released point stayed closed");
                }
            }
        }
        require(source.receiver == null, "provider detached");
    }

    private static void digestEvents() throws Exception {
        var credentials = new Credentials("fixture", UUID.randomUUID().toString());
        var stream = URI.create("rtsp://127.0.0.1:5000/unopened");
        var config = new OnvifServer.Config("127.0.0.1", 0, 0, stream, stream, "camera",
            credentials.username(), credentials.password(), false);
        var digest = new DigestAccess(config, UUID.randomUUID());
        var attempts = new ArrayList<Boolean>();
        try (var port = new OnvifEvents(ORIGIN, new MockSource())) {
            var client = EventClientPeer.connect(URI.create(ORIGIN + EVENTS_PATH), true, (uri, request, authorization) -> {
                var envelope = parse(request);
                require(child(child(envelope, S, "Header"), WSSE, "Security") == null, "only one credential mode");
                var exchange = new CameraContract.Exchange(uri, null);
                if (authorization != null) exchange.headers.set("Authorization", authorization);
                attempts.add(authorization != null);
                if (!digest.authorize(exchange))
                    return new EventClientPeer.Reply(401, new byte[0], exchange.response.getFirst("WWW-Authenticate"));
                var reply = port.dispatch(uri.getPath(), operation(envelope));
                return new EventClientPeer.Reply(reply.status(), xml(envelope(reply.body())));
            });
            require(client.getEventProperties(credentials).supports(TOPIC, MOTION), "authenticated capabilities");
            require(attempts.equals(List.of(false, true)), "one explicit challenge");
            attempts.clear();
            try {
                client.getEventProperties(new Credentials("fixture", UUID.randomUUID().toString()));
                throw new AssertionError("wrong credential accepted");
            } catch (OnvifException expected) {
                require(expected.status() == 401 && attempts.equals(List.of(false, true)), "one retry on challenge only");
            }
            require(port.subscriptionCount() == 0, "no subscription side effect");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--events".equals(args[0])) {
            properties();
            backpressure();
            leases();
            losslessLifecycle();
            digestEvents();
            System.out.println("PASS properties backpressure leases losslessLifecycle digestEvents");
            return;
        }
        motion();
        properties();
        backpressure();
        leases();
        losslessLifecycle();
        digestEvents();
        System.out.println("{\"mock\":true,\"cases\":[\"motion\",\"properties\",\"backpressure\",\"leases\",\"losslessLifecycle\",\"digestEvents\"],\"failed\":0,\"skipped\":0}");
    }
}
