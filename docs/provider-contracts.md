# Device providers and in-memory contract checks

Java 17. The existing server factories keep the single-camera fixture. Applications can use the overload accepting an explicit `OnvifServer.Identity`, an event sink and `OnvifServer.Extensions`. Use a stable namespace and unique camera key to derive the EPR. Preserve the serial across boots. Register a fresh set of providers per boot, fence writes in the owning device and retire the listener before reusing a key. Treat opaque snapshot paths as credentials. Do not log or persist them.

| Provider or option | Contract |
| --- | --- |
| OnvifServerGroup | One bounded loopback HTTP listener, UUID-specific service paths, one unicast discovery socket per device. Reject duplicate identities. Closing one camera retires its contexts and subscriptions. The caller closes the shared group after the last camera. |
| scopes, publishedOrigin, announce | Match scope path segments or exact strings, correlate Resolve with the requested EPR, and bump MetadataVersion on scope changes. Explicit multicast only for Hello and Bye. Advertised HTTP origin is deployment-owned, with a literal address within the same loopback or private boundary. localEndpoint is for bootstrap. No route or host configuration changes. |
| digest | Opt in at both ends with credentials and new OnvifClient(duration, true). SHA-256 and qop=auth only. One retry on an explicit challenge. Separate, bounded, expiring server nonce tables per camera. No redirects. Default WS-Security stays available in the original mode. The public clock is unchanged. |
| DeviceManagement | Read and atomically replace the single virtual eth0 static IPv4 address. RebootNeeded=false means applied immediately. Unsupported changes fail. SystemReboot invokes the owner after writing the response. |
| MediaProvider | One stable token per channel and role. Media1 returns H.264. Media2 also returns H.265. RTSP unicast only. The writable encoder setting is the bitrate limit, 64 to 2048 kbps. Reject incompatible settings or a busy encoder. Image values range from 0 through 100. A snapshot grant is single-use, with a 30-second lifetime and a maximum of 128 active grants per camera. |
| PtzPort and EventSource | Delegate to the same physical state. Omitted axes are preserved, explicit zero stops, moving heads reject preset writes. Topic and source filtering, synchronization, bounded queues, per-subscription overflow signals, and detailed source, key and UTC reads. |
| RecordingProvider | Supply a device-owned catalog, track identity, replay URI and optional recording jobs. Provider mode excludes the legacy replay source and recording directory. Job control requires authentication. Search sessions freeze the filtered catalog for pagination. Apply UTC half-open intersections to the returned coverage. |

Use `scripts/mock-contracts.sh` from this checkout to compile the sources and run CameraContract, SharedControlsContract and RecordingProviderCheck without sockets, credentials from the environment, files containing media or device processes. These tests use synthetic in-memory exchanges and providers. They cover serialized operations and observable state. The JPEG fixture is an opaque byte sequence. There is no claim of video decoding, external interoperability or load capacity.

Service references are the ONVIF [network interface specifications](https://www.onvif.org/profiles/specifications/) for Device Management, Media, Media2, Imaging, PTZ, Events, Recording, Search and Replay. Only the operations and ranges described here are offered.

## Event client checks

Run `bash scripts/mock-contracts.sh --events` for the in-memory Events provider, queue,
lease and client lifecycle checks. Run
`mvn -B -pl onvif-client -am -Dtest=EventClientV1Test,EventClientLifecycleTest test`
for the client boundary and [frozen SOAP exchanges](contracts/device-event/v1/README.md).
The original server fixture advertises one motion-detection topic. Its optional Sequence
and EventId do not establish stable scope across subscription changes. The independent
SOAP inputs cover both motion topics and explicit extension scopes. Code consuming
the new API must inspect the per-notification rejections and verify the current
subscription's exact advertised topic. The SDK does not grant a lease or select a
deduplication policy.

A body larger than 256 KiB raises `OnvifClient.ResponseTooLargeException`, a subtype
of the existing `IOException` with the original message. An over-limit batch raises
`EventClient.InputException` with code `OVERSIZE`. Per-message failures use
`LosslessPullResult.rejections()` so callers can account for failures at their original
zero-based indexes without processing partial input. The V1 parser accepts plain
topic paths, ONVIF ConcreteSet or WS-Topics Concrete. Only an unqualified Dialect
attribute selects the topic language. Unknown attributes on the notification,
topic, message wrappers, Source, Key, Data or SimpleItem cannot be represented
and produce LOSSLESS_INPUT_UNAVAILABLE. XML namespace declarations remain valid.

The capability reader interprets wstop:topic as an XML Schema boolean. Only
space, tab, CR and LF may surround true, false, 1 or 0. Conflicting declarations
participate in alias checks regardless of order or whitespace. An absent marker
leaves a container unadvertised. An invalid marker fails the capability response
with LOSSLESS_INPUT_UNAVAILABLE. Notification values remain raw for the caller.

Credential keys in any item section and credential-bearing topic namespaces
produce SOURCE_DRIFT. Checks cover the resolved URI of every segment and the
advertised capability tree. WS-Security fields such as UsernameToken, PasswordText
and PasswordDigest are recognized even when qualified. Inspecting URI escapes and
normalized key names does not change returned wire values. ProfileToken,
VideoSourceConfigurationToken and VideoSourceToken remain valid identifiers.

Create, renew, synchronize and unsubscribe require a single direct SOAP body
response. Only a unique direct tev:SubscriptionReference/wsa:Address can supply
the endpoint. Standard subscription and renewal times come from direct
wsnt:CurrentTime and wsnt:TerminationTime elements. Missing fields remain empty.
[Legacy create replies](contracts/event-client-compat/v1/README.md) can supply a
complete pair of direct Events time elements. This exception does not apply to
renewals. Mixed namespaces, duplicate fields, foreign namesakes and complex
field values cause a sanitized OnvifException. Prefixes may vary with the same
namespace. A nested address in WS-Addressing metadata cannot override the endpoint.
