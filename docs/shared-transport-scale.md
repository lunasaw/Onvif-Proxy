# Shared ONVIF loopback transport: 1,000-device contract exercise

This opt-in exercise checks actual unicast WS-Discovery and SOAP traffic for
1,000 independent camera identities in one shared group. It is a synthetic
Linux loopback check, not a production SLO, RTSP decode test, hardware
interoperability claim, or platform/UI test.

Build and run on a JDK 17+ host with a file descriptor budget for the UDP
sockets and HTTP connections:

```sh
mvn --batch-mode verify
java -Dsun.net.httpserver.nodelay=true \
  -cp onvif-client/target/classes:onvif-server/target/classes \
  scripts/SharedTransportScaleCheck.java 1000 10
```

Observed with OpenJDK 21, Linux, and a 16,384 descriptor soft limit:

```text
cameras=1000 unique discovery=1000 SOAP identity=1000 SOAP polls=10000 start=0.224s discovery+identity=16.421s max sweep=0.288s JVM threads=111
released UDP=1000; shared HTTP closed; named group/dispatch threads=0
```

The check uses 32 client probe threads and 16 shared SOAP workers. Independently
validates each camera's actual EPR/XAddr, SOAP serial and model, then polls all
1,000 SOAP clocks every second for ten sweeps. It probes each UDP port after
group shutdown and checks the shared HTTP transport and named server threads
have stopped. Protected device controls and event lifecycle were exercised
separately via the existing single-camera contract check.
