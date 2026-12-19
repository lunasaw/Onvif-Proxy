package io.github.lunasaw.onvif.server;

import com.sun.net.httpserver.HttpServer;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Loopback-only group with one HTTP transport, one discovery selector and isolated per-device state. */
public final class OnvifServerGroup implements AutoCloseable {
    private static final String BIND = "127.0.0.1";
    private static final int MAX_PROBE_BYTES = 8192;
    private record Camera(UUID endpointId, String serial, DatagramChannel channel) {}
    private final HttpServer http;
    private final Selector discovery;
    private final ThreadPoolExecutor workers;
    private final Thread listener;
    private final int capacity;
    private final Map<OnvifServer, Camera> cameras = new HashMap<>();
    private volatile boolean closed;

    public OnvifServerGroup(int httpPort, int maxDevices, int soapWorkers) throws IOException {
        if (httpPort < 0 || httpPort > 65535 || maxDevices < 1 || maxDevices > 1024
                || soapWorkers < 1 || soapWorkers > 32) {
            throw new IllegalArgumentException("Invalid HTTP port, group capacity (1–1024) or SOAP worker count (1–32)");
        }
        capacity = maxDevices;
        discovery = Selector.open();
        try {
            http = HttpServer.create(new InetSocketAddress(BIND, httpPort), 64);
        } catch (IOException | RuntimeException ex) {
            discovery.close();
            throw ex;
        }
        workers = new ThreadPoolExecutor(soapWorkers, soapWorkers, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(soapWorkers * 16), task -> daemon(task, "onvif-group-http"));
        http.setExecutor(workers);
        listener = daemon(this::listen, "onvif-group-discovery");
        try {
            http.start();
            listener.start();
        } catch (RuntimeException ex) {
            close();
            throw ex;
        }
    }

    public int httpPort() { return http.getAddress().getPort(); }

    /** Starts one independent camera with its own UDP port and a UUID-prefixed SOAP route. */
    public synchronized OnvifServer start(OnvifServer.Config config, OnvifServer.Identity identity, Consumer<String> events)
            throws IOException {
        return start(config, identity, events, OnvifServer.Extensions.DEFAULT);
    }

    public synchronized OnvifServer start(OnvifServer.Config config, OnvifServer.Identity identity, Consumer<String> events,
                                           OnvifServer.Extensions extensions) throws IOException {
        Objects.requireNonNull(config);
        Objects.requireNonNull(identity);
        Objects.requireNonNull(events);
        if (closed || cameras.size() == capacity) throw new IllegalStateException("ONVIF group closed or at capacity");
        if (!BIND.equals(config.bind()) || config.multicast() || config.httpPort() != 0 || config.recordingDirectory() != null) {
            throw new IllegalArgumentException("Group cameras require loopback, shared HTTP port, unicast and no managed archive");
        }
        if (cameras.values().stream().anyMatch(c -> c.endpointId.equals(identity.endpointId())
                || c.serial.equals(identity.serialNumber()))) {
            throw new IllegalArgumentException("Duplicate endpoint UUID or serial in ONVIF group");
        }
        DatagramChannel channel = DatagramChannel.open(java.net.StandardProtocolFamily.INET);
        OnvifServer server = null;
        try {
            channel.configureBlocking(false);
            channel.bind(new InetSocketAddress(BIND, config.discoveryPort()));
            int port = ((InetSocketAddress) channel.getLocalAddress()).getPort();
            server = new OnvifServer(config, identity, events, new OnvifServer.SharedEndpoint(httpPort(), this::remove), port, extensions);
            http.createContext(server.groupContext(), server::handle);
            cameras.put(server, new Camera(identity.endpointId(), identity.serialNumber(), channel));
            channel.register(discovery, SelectionKey.OP_READ, server);
            discovery.wakeup();
            return server;
        } catch (IOException | RuntimeException ex) {
            if (server != null) server.close();
            channel.close();
            throw ex;
        }
    }

    synchronized void remove(OnvifServer server) {
        Camera camera = cameras.remove(server);
        if (camera == null) return;
        http.removeContext(server.groupContext());
        try { camera.channel.close(); }
        catch (IOException ignored) { /* Endpoint is no longer registered. */ }
        discovery.wakeup();
    }

    private void listen() {
        var buffer = ByteBuffer.allocate(MAX_PROBE_BYTES + 1);
        try {
            while (!closed) {
                discovery.select();
                var ready = discovery.selectedKeys().iterator();
                while (!closed && ready.hasNext()) {
                    SelectionKey key = ready.next();
                    ready.remove();
                    if (!key.isValid()) continue;
                    var camera = (OnvifServer) key.attachment();
                    var channel = (DatagramChannel) key.channel();
                    try {
                        buffer.clear();
                        var peer = channel.receive(buffer);
                        if (!(peer instanceof InetSocketAddress source) || !source.getAddress().isLoopbackAddress()
                                || buffer.position() > MAX_PROBE_BYTES) continue;
                        byte[] payload = new byte[buffer.position()];
                        buffer.flip();
                        buffer.get(payload);
                        byte[] reply = camera.groupProbe(payload);
                        if (reply != null && channel.send(ByteBuffer.wrap(reply), peer) == reply.length) camera.groupProbeSent();
                    } catch (IOException | SAXException | RuntimeException ignored) {
                        // One malformed probe or closing camera does not end shared discovery.
                    }
                }
            }
        } catch (IOException | java.nio.channels.ClosedSelectorException ignored) {
            // Closing the group wakes and closes the selector.
        }
    }

    @Override public void close() {
        List<OnvifServer> closing;
        synchronized (this) {
            if (closed) return;
            closed = true;
            closing = List.copyOf(cameras.keySet());
        }
        closing.forEach(OnvifServer::close);
        http.stop(0);
        workers.shutdownNow();
        try { discovery.close(); }
        catch (IOException ignored) { /* Endpoint is already closed. */ }
        if (Thread.currentThread() != listener) {
            try { listener.join(1000); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        }
    }

    private static Thread daemon(Runnable task, String name) {
        var thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }
}
