import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.PtzClient;
import io.github.lunasaw.onvif.client.EventClient;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;

/** Client/server contract smoke; all assertions use observable protocol state. */
public final class ControlCheck {
    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
    private static void near(double measured, double expected) {
        check(Math.abs(measured-expected)<0.02, "position "+measured+" != "+expected);
    }

    public static void main(String[] args) throws Exception {
        var client = new OnvifClient();
        URI endpoint = URI.create(args[0]);
        var auth = new OnvifClient.Credentials(System.getenv("ONVIF_USERNAME"), System.getenv("ONVIF_PASSWORD"));
        check(Math.abs(Duration.between(Instant.now(),Instant.parse(client.deviceUtcTime(endpoint))).toSeconds())<10,"UTC time");
        var services = client.services(endpoint,auth);
        check(services.keySet().contains(PtzClient.SERVICE) && services.keySet().contains(EventClient.SERVICE), "service advertisement");
        var ptz = new PtzClient(client, services.get(PtzClient.SERVICE));
        ptz.absoluteMove("main",new PtzClient.Vector(.2,.1,.3),auth);
        near(ptz.status("main",auth).position().pan(), .2);
        ptz.relativeMove("sub",new PtzClient.Vector(.1,-.1,.1),auth);
        var moved = ptz.status("main",auth).position();
        near(moved.pan(),.3);
        near(moved.tilt(),0);
        near(moved.zoom(),.4);
        String key = ptz.setPreset("main","Lab & reference",null,auth);
        check(ptz.presets("sub",auth).stream().anyMatch(p -> key.equals(p.token()) && "Lab & reference".equals(p.name())), "preset list");
        ptz.absoluteMove("main",new PtzClient.Vector(0,0,0),auth);
        ptz.gotoPreset("main",key,auth);
        near(ptz.status("main",auth).position().pan(),.3);
        ptz.continuousMove("main",new PtzClient.Vector(.5,0,0),Duration.ofSeconds(2),auth);
        check("MOVING".equals(ptz.status("main",auth).panTiltState()), "continuous status");
        Thread.sleep(140);
        ptz.stop("main",true,true,auth);
        var stopped = ptz.status("main",auth);
        check("IDLE".equals(stopped.panTiltState()) && stopped.position().pan()>.31,"stop applied");
        Thread.sleep(120);
        near(ptz.status("main",auth).position().pan(),stopped.position().pan());
        ptz.removePreset("main",key,auth);
        check(ptz.presets("main",auth).stream().noneMatch(p -> key.equals(p.token())), "preset removed");
        try {
            ptz.gotoPreset("main",key,auth);
            throw new AssertionError("removed preset unexpectedly accepted");
        } catch (OnvifClient.OnvifException expected) { check(expected.status()==400,"unknown preset denied"); }

        var events = new EventClient(client,services.get(EventClient.SERVICE));
        var sub = events.subscribe(Duration.ofSeconds(30),auth);
        check(sub.endpoint().getHost().equals(endpoint.getHost()), "subscription same host");
        var messages = events.pull(sub,Duration.ofSeconds(1),10,auth).notifications();
        check(messages.size()==2,"motion trace count");
        check("true".equals(messages.get(0).data().get("IsMotion")) && "false".equals(messages.get(1).data().get("IsMotion")), "motion lifecycle");
        check(events.pull(sub,Duration.ofMillis(200),4,auth).notifications().isEmpty(),"empty pull");
        var renewed=events.renew(sub,Duration.ofSeconds(60),auth);
        check(Instant.parse(renewed.terminationTime()).isAfter(Instant.parse(sub.terminationTime())),"renew extended lifetime");
        events.unsubscribe(renewed,auth);
        try {
            events.pull(renewed,Duration.ofMillis(200),4,auth);
            throw new AssertionError("unsubscribed endpoint unexpectedly accepted");
        } catch (OnvifClient.OnvifException expected) { check(expected.status()==404,"removed subscription denied"); }
        System.out.println("{\"deviceUtc\":true,\"ptzStateAndStop\":true,\"presetLifecycle\":true,\"pullPointLifecycle\":true}");
    }
}
