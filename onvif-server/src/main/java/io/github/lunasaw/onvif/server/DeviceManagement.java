package io.github.lunasaw.onvif.server;

import org.w3c.dom.Element;
import static io.github.lunasaw.onvif.server.OnvifWire.*;

/** A virtual NIC. Providers must never change host interfaces or sockets. */
public interface DeviceManagement {
    record Network(String mac, String address, int prefix) {
        public Network {
            if (prefix < 1 || prefix > 30 || !OnvifServer.localAddress(address).isSiteLocalAddress()
                    || !mac.matches("02(:[0-9A-F]{2}){5}")) throw new IllegalArgumentException();
            int ip = java.nio.ByteBuffer.wrap(OnvifServer.localAddress(address).getAddress()).getInt();
            int mask = -1 >>> prefix;
            if ((ip & mask) == 0 || (ip & mask) == mask) throw new IllegalArgumentException();
        }
    }
    Network network();
    /** Apply atomically, or throw without changing the previous value. */
    void network(Network next);
    void reboot();
}

final class NetworkService {
    private NetworkService() {}
    static Reply dispatch(DeviceManagement port, Element op) {
        if (tag(op, DEVICE, "SystemReboot"))
            return success("<tds:SystemRebootResponse><tds:Message>Restarting virtual camera</tds:Message></tds:SystemRebootResponse>");
        if (tag(op, DEVICE, "GetNetworkInterfaces")) {
            var n = port.network();
            return success("<tds:GetNetworkInterfacesResponse><tds:NetworkInterfaces token=\"eth0\">"
                + "<tt:Enabled>true</tt:Enabled><tt:Info><tt:Name>eth0</tt:Name>" + element("tt:HwAddress", n.mac())
                + "</tt:Info><tt:IPv4><tt:Enabled>true</tt:Enabled><tt:Config><tt:Manual>"
                + element("tt:Address", n.address()) + element("tt:PrefixLength", Integer.toString(n.prefix()))
                + "</tt:Manual><tt:DHCP>false</tt:DHCP></tt:Config></tt:IPv4></tds:NetworkInterfaces></tds:GetNetworkInterfacesResponse>");
        }
        if (tag(op, DEVICE, "SetNetworkInterfaces")) {
            var nic = child(op, DEVICE, "NetworkInterface");
            var ip = child(nic, TYPES, "IPv4");
            var manual = child(ip, TYPES, "Manual");
            if (!"eth0".equals(value(op, DEVICE, "InterfaceToken")) || manual == null
                    || !only(nic, "IPv4", "Enabled") || !only(ip, "Manual", "Enabled", "DHCP")
                    || !only(manual, "Address", "PrefixLength")
                    || !bool(nic, "Enabled", true) || !bool(ip, "Enabled", true) || !bool(ip, "DHCP", false))
                return fault(400, "Invalid virtual interface");
            port.network(new DeviceManagement.Network(port.network().mac(), value(manual, TYPES, "Address"),
                Integer.parseInt(value(manual, TYPES, "PrefixLength"))));
            return success("<tds:SetNetworkInterfacesResponse><tds:RebootNeeded>false</tds:RebootNeeded></tds:SetNetworkInterfacesResponse>");
        }
        return fault(400, "Unsupported device operation");
    }

    static boolean only(Element parent, String... names) {
        var valid = new java.util.HashSet<>(java.util.List.of(names));
        for (var n = parent.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element e && (!TYPES.equals(e.getNamespaceURI()) || !valid.remove(e.getLocalName()))) return false;
        return true;
    }
    private static boolean bool(Element e, String key, boolean expected) {
        String v = value(e, TYPES, key);
        return child(e, TYPES, key) == null || Boolean.toString(expected).equals(v) || (expected ? "1" : "0").equals(v);
    }
}
