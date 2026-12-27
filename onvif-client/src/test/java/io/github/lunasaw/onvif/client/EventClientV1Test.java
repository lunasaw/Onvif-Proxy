package io.github.lunasaw.onvif.client;

import static io.github.lunasaw.onvif.client.EventFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import io.github.lunasaw.onvif.client.EventClient.EventProperties;
import io.github.lunasaw.onvif.client.EventClient.InputException;
import io.github.lunasaw.onvif.client.EventClient.LosslessNotification;
import io.github.lunasaw.onvif.client.EventClient.Rejection;
import io.github.lunasaw.onvif.client.EventClient.SimpleItem;
import io.github.lunasaw.onvif.client.EventClient.TopicSegment;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;

class EventClientV1Test {
    private static List<LosslessNotification> notices(String fixture) throws IOException {
        var batch = EventClient.decodePullMessagesV1(response(fixture), 10);
        assertEquals(List.of(), batch.rejections());
        return batch.notifications();
    }

    private static void rejected(Element pull, String reason) {
        var batch = EventClient.decodePullMessagesV1(pull, 10);
        assertEquals(List.of(new Rejection(0, reason)), batch.rejections());
        assertEquals(1, batch.notifications().size());
        assertEquals(VIDEO, batch.notifications().get(0).topic().localPath());
    }

    @Test void preservesNamespacesOriginalOrderRepeatedPairsAndLexicalValues() throws Exception {
        var rows = notices("pull");
        assertEquals(2, rows.size());
        var first = rows.get(0);
        assertEquals("t:" + RULE, first.topic().raw());
        assertEquals(RULE, first.topic().localPath());
        assertEquals(TOPICS, first.topic().namespaceUri());
        assertEquals(List.of(new TopicSegment("t", TOPICS, "RuleEngine"),
            new TopicSegment("", TOPICS, "CellMotionDetector"), new TopicSegment("", TOPICS, "Motion")),
            first.topic().segments());
        assertEquals("Changed", first.propertyOperation());
        assertEquals("2026-12-26T00:00:01.000000007Z", first.utc());
        assertEquals(List.of(new SimpleItem("VideoSourceConfigurationToken", "main"),
            new SimpleItem("Rule", "north"), new SimpleItem("Rule", "east")), first.source());
        assertEquals(List.of(new SimpleItem("Rule", "first"), new SimpleItem("Rule", "first")), first.key());
        assertEquals(9, first.data().size());
        assertEquals(List.of(new SimpleItem("IsMotion", "\t true\n "),
            new SimpleItem("Zone", "zone-b"), new SimpleItem("Zone", "zone-a")), first.data().subList(0, 3));
        var second = rows.get(1);
        assertEquals(List.of(new TopicSegment("cam", TOPICS, "VideoSource"),
            new TopicSegment("t", TOPICS, "MotionAlarm")), second.topic().segments());
        assertEquals("2026-12-26T08:00:01+08:00", second.utc());
        assertEquals(List.of(new SimpleItem("State", "1")), second.data());
        assertThrows(UnsupportedOperationException.class, rows::clear);
        assertThrows(UnsupportedOperationException.class, first.data()::clear);
        assertThrows(UnsupportedOperationException.class, first.topic().segments()::clear);
    }

    @Test void exposesOnlyPresentUnambiguousExtensionFacts() throws Exception {
        var rows = notices("pull");
        var first = rows.get(0);
        assertFalse(first.hasAmbiguousMetadata());
        assertEquals("notice-21", first.sourceNotificationId());
        assertEquals("notices-1", first.sourceNotificationScope());
        assertEquals("movement-8", first.sourceEventId());
        assertEquals("movements-1", first.correlationScope());
        assertEquals("000021", first.sourceSequence());
        assertEquals("counter-1", first.sequenceScope());
        var second = rows.get(1);
        assertNull(second.sourceNotificationId());
        assertNull(second.sourceNotificationScope());
        assertNull(second.sourceEventId());
        assertNull(second.correlationScope());
        assertNull(second.sourceSequence());
        assertNull(second.sequenceScope());
        for (String name : List.of("NotificationId", "NotificationScope", "EventId",
                "CorrelationScope", "Sequence", "SequenceScope")) {
            var pull = response("pull");
            append(first(pull, TYPES, "Data"), name, "different");
            var repeated = EventClient.decodePullMessagesV1(pull, 10).notifications().get(0);
            assertTrue(repeated.hasAmbiguousMetadata(), name);
            assertEquals(2, repeated.data().stream().filter(item -> name.equals(item.name())).count());
        }
    }

    @Test void preservesMissingEmptyAndInvalidPropertyInputsForTheAdapter() throws Exception {
        var rows = notices("pull-boundaries");
        assertEquals(7, rows.size());
        assertEquals("Initialized", rows.get(0).propertyOperation());
        assertEquals(List.of(new SimpleItem("State", "0")), rows.get(0).data());
        assertNull(rows.get(3).utc());
        assertNull(rows.get(3).propertyOperation());
        assertEquals(List.of(new SimpleItem("State", "true"), new SimpleItem("State", "false")), rows.get(4).data());
        assertEquals("Deleted", rows.get(5).propertyOperation());
        assertTrue(rows.get(5).data().isEmpty());
        assertEquals("unavailable", rows.get(6).utc());
        assertEquals("TRUE", rows.get(6).data().get(0).value());
        assertTrue(rows.get(6).hasAmbiguousMetadata());
        assertNull(rows.get(6).sourceSequence());
        var pull = response("pull");
        first(pull, TYPES, "Message").setAttribute("PropertyOperation", "");
        first(pull, TYPES, "SimpleItem").setAttribute("Value", "");
        var empty = EventClient.decodePullMessagesV1(pull, 10).notifications().get(0);
        assertEquals("", empty.propertyOperation());
        assertEquals("", empty.source().get(0).value());
    }

    @Test void resolvesOnlyExplicitlyConfirmedUnboundTns1WithinThisCapability() throws Exception {
        var capabilities = EventClient.decodeEventProperties(response("properties"));
        assertTrue(capabilities.supports(TOPICS, RULE));
        assertTrue(capabilities.supports(TOPICS, VIDEO));
        assertFalse(capabilities.supports(TOPICS, "MotionAlarm"));
        assertFalse(capabilities.supports("urn:example:other", VIDEO));
        var rows = notices("pull-boundaries");
        var alias = rows.get(0).topic();
        assertNull(alias.namespaceUri());
        assertEquals(TOPICS, capabilities.resolve(alias).namespaceUri());
        assertNull(alias.namespaceUri());
        assertNull(new EventProperties(List.of()).resolve(alias).namespaceUri());
        assertEquals("urn:example:other", capabilities.resolve(rows.get(1).topic()).namespaceUri());
        assertEquals("urn:example:other", rows.get(2).topic().segments().get(1).namespaceUri());
        assertNull(capabilities.resolve(rows.get(2).topic()).namespaceUri());
        for (String raw : List.of("unknown:" + VIDEO, VIDEO, "tns1:VideoSource/Other", "tns1:VideoSource/x:MotionAlarm")) {
            var response = response("pull");
            first(response, WSNT, "Topic").setTextContent(raw);
            var topic = EventClient.decodePullMessagesV1(response, 10).notifications().get(0).topic();
            assertNull(capabilities.resolve(topic).namespaceUri());
        }
        assertThrows(UnsupportedOperationException.class, capabilities.topics()::clear);
    }

    @Test void rejectsConflictingSamePathAndShadowedTns1EvenOnUnqualifiedChildren() throws Exception {
        var alias = notices("pull-boundaries").get(0).topic();
        var shadowed = EventClient.decodeEventProperties(response("properties-shadow"));
        assertFalse(shadowed.supports(TOPICS, RULE));
        assertTrue(shadowed.supports(TOPICS, VIDEO));
        assertTrue(shadowed.supports("urn:example:other", VIDEO));
        assertNull(shadowed.resolve(alias).namespaceUri());
        var properties = response("properties");
        var video = first(properties, TOPICS, "MotionAlarm");
        properties.getOwnerDocument().renameNode(video, null, "MotionAlarm");
        video.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:tns1", "urn:example:other");
        assertNull(EventClient.decodeEventProperties(properties).resolve(alias).namespaceUri());
        properties = response("properties");
        var root = first(properties, TOPIC_SET, "TopicSet");
        root.getParentNode().removeChild(root);
        assertThrows(InputException.class, () -> EventClient.decodeEventProperties((Element)root.getOwnerDocument()
            .getElementsByTagNameNS(SERVICE, "GetEventPropertiesResponse").item(0)));
    }

    @Test void rejectsEachOversizeSectionWithoutTruncatingOrLosingTheNextMessage() throws Exception {
        for (String name : List.of("Source", "Key", "Data")) {
            var pull = response("pull");
            var container = first(pull, TYPES, name);
            int max = "Data".equals(name) ? 128 : 64;
            for (int i = container.getElementsByTagNameNS(TYPES, "SimpleItem").getLength(); i < max; i++)
                append(container, "Repeated", "x");
            var atLimit = EventClient.decodePullMessagesV1(pull, 10);
            assertEquals(2, atLimit.notifications().size());
            var first = atLimit.notifications().get(0);
            assertEquals(max, switch (name) {
                case "Source" -> first.source().size();
                case "Key" -> first.key().size();
                default -> first.data().size();
            });
            append(container, "Repeated", "x");
            rejected(pull, "OVERSIZE");
        }
    }

    @Test void countsUnicodeCodePointsForBothNameAndValue() throws Exception {
        for (String attr : List.of("Name", "Value")) {
            var pull = response("pull");
            String value = "\uD83D\uDD0E".repeat(256);
            first(pull, TYPES, "SimpleItem").setAttribute(attr, value);
            var item = EventClient.decodePullMessagesV1(pull, 10).notifications().get(0).source().get(0);
            assertEquals(value, attr.equals("Name") ? item.name() : item.value());
            first(pull, TYPES, "SimpleItem").setAttribute(attr, value + "a");
            rejected(pull, "OVERSIZE");
        }
    }

    @Test void boundsBothRawAndExpandedTopicsAndSegmentCount() throws Exception {
        var pull = response("pull");
        var topic = first(pull, WSNT, "Topic");
        topic.setTextContent("t:One/Two/Three/Four/Five/Six/Seven/Eight");
        assertEquals(8, EventClient.decodePullMessagesV1(pull, 10).notifications().get(0).topic().segments().size());
        topic.setTextContent(topic.getTextContent() + "/Nine");
        rejected(pull, "OVERSIZE");
        topic.setTextContent("t:" + "x".repeat(512 - TOPICS.length() - 1));
        assertEquals(2, EventClient.decodePullMessagesV1(pull, 10).notifications().size());
        topic.setTextContent(topic.getTextContent() + "x");
        rejected(pull, "OVERSIZE");
        topic.setTextContent("x".repeat(512));
        assertEquals(2, EventClient.decodePullMessagesV1(pull, 10).notifications().size());
        topic.setTextContent("x".repeat(513));
        rejected(pull, "OVERSIZE");
    }

    @Test void rejectsUnsupportedStructuresAndDoesNotReadNestedLookalikes() throws Exception {
        var doubleSection = response("pull");
        var source = first(doubleSection, TYPES, "Source");
        source.getParentNode().appendChild(source.cloneNode(true));
        rejected(doubleSection, "LOSSLESS_INPUT_UNAVAILABLE");

        for (String tag : List.of("SimpleItem", "Message", "Source")) {
            var pull = response("pull");
            pull.getOwnerDocument().renameNode(first(pull, TYPES, tag), "urn:example:other", "x:" + tag);
            rejected(pull, "LOSSLESS_INPUT_UNAVAILABLE");
        }
        var element = response("pull");
        first(element, TYPES, "Key").appendChild(element.getOwnerDocument().createElementNS(TYPES, "tt:ElementItem"));
        rejected(element, "LOSSLESS_INPUT_UNAVAILABLE");
        var missing = response("pull");
        first(missing, TYPES, "SimpleItem").removeAttribute("Value");
        rejected(missing, "LOSSLESS_INPUT_UNAVAILABLE");
        var nested = response("pull");
        var original = first(nested, WSNT, "Topic");
        var wrapper = nested.getOwnerDocument().createElementNS(WSNT, "wsnt:Message");
        original.getParentNode().replaceChild(wrapper, original);
        wrapper.appendChild(original);
        rejected(nested, "LOSSLESS_INPUT_UNAVAILABLE");
    }

    @Test void neverReturnsCredentialInputsOrPrintsRawFacts() throws Exception {
        for (String value : List.of("https://fixture.invalid/private", "user:secret@fixture.invalid",
                "rtsp://user:secret@fixture.invalid/live", "password=value")) {
            var pull = response("pull");
            first(pull, TYPES, "SimpleItem").setAttribute("Value", value);
            rejected(pull, "SOURCE_DRIFT");
        }
        var sensitive = response("pull");
        append(first(sensitive, TYPES, "Data"), "Access_Token", "fixture");
        rejected(sensitive, "SOURCE_DRIFT");
        var safe = notices("pull").get(0);
        assertFalse(safe.toString().contains("north"));
        assertFalse(safe.data().toString().contains("notice-21"));
        assertFalse(safe.topic().toString().contains("http://"));
    }

    @Test void oversizedBatchAndWrongSoapShapeNeverYieldAPartialPull() throws Exception {
        assertEquals("OVERSIZE", assertThrows(InputException.class,
            () -> EventClient.decodePullMessagesV1(response("pull"), 1)).code());
        assertThrows(IllegalArgumentException.class, () -> EventClient.decodePullMessagesV1(response("pull"), 0));
        assertThrows(IllegalArgumentException.class, () -> EventClient.decodePullMessagesV1(response("pull"), 101));
        assertThrows(IllegalArgumentException.class, () -> EventClient.decodePullMessagesV1(response("properties"), 10));
        assertThrows(IllegalArgumentException.class, () -> EventClient.decodeEventProperties(response("pull")));
        var fake = response("pull");
        var row = first(fake, WSNT, "NotificationMessage");
        fake.getOwnerDocument().renameNode(row, "urn:example:other", "x:NotificationMessage");
        assertThrows(InputException.class, () -> EventClient.decodePullMessagesV1(fake, 10));
    }

    @Test void unsupportedDialectOrUnrepresentableMetadataIsNotSilentlyDropped() throws Exception {
        var unsupported = response("pull");
        first(unsupported, WSNT, "Topic").setAttribute("Dialect", "urn:example:path-language");
        rejected(unsupported, "LOSSLESS_INPUT_UNAVAILABLE");
        var metadata = response("pull");
        first(metadata, TYPES, "Message").setAttributeNS("urn:example:extension", "e:Sequence", "22");
        rejected(metadata, "LOSSLESS_INPUT_UNAVAILABLE");
        var hidden = response("pull");
        first(hidden, TYPES, "SimpleItem").setAttributeNS("urn:example:extension", "e:Value", "other");
        rejected(hidden, "LOSSLESS_INPUT_UNAVAILABLE");
    }

    @Test void explicitAliasesDoNotImplyTns1AndUnknownPathsRemainSeparate() throws Exception {
        var data = new String(bytes("properties"), java.nio.charset.StandardCharsets.UTF_8)
            .replace("tns1", "alternate");
        var doc = Xml.parse(data.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var properties = EventClient.decodeEventProperties(first(doc, SERVICE, "GetEventPropertiesResponse"));
        assertTrue(properties.supports(TOPICS, VIDEO));
        assertTrue(properties.supports(TOPICS, RULE));
        assertNull(properties.resolve(notices("pull-boundaries").get(0).topic()).namespaceUri());
        var unknown = response("pull");
        first(unknown, WSNT, "Topic").setTextContent("t:VideoSource/Tamper");
        var topic = EventClient.decodePullMessagesV1(unknown, 10).notifications().get(0).topic();
        assertEquals("VideoSource/Tamper", topic.localPath());
        assertFalse(properties.supports(topic.namespaceUri(), topic.localPath()));
    }

    @Test void rejectsEmbeddedCredentialsAndSensitiveKeysEvenWithWhitespace() throws Exception {
        var bearer = response("pull");
        first(bearer, TYPES, "SimpleItem").setAttribute("Value", "Bearer synthetic");
        rejected(bearer, "SOURCE_DRIFT");
        var key = response("pull");
        first(key, TYPES, "SimpleItem").setAttribute("Name", " Access Token ");
        rejected(key, "SOURCE_DRIFT");
        var namespace = response("pull");
        first(namespace, WSNT, "Topic").setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:t",
            "https://user:synthetic@camera.invalid/path");
        rejected(namespace, "SOURCE_DRIFT");
    }

    @Test void rejectsCredentialAliasesInEachItemSectionButPreservesOnvifTokens() throws Exception {
        for (String section : List.of("Source", "Key", "Data")) {
            for (String key : List.of("client_secret", "X-Api-Key", "X.Api.Key", " X-AUTH-Token ",
                    "Proxy-Authorization", "Set-Cookie", "api_key", "RefreshToken", "X-Access-Token")) {
                var pull = response("pull");
                append(first(pull, TYPES, section), key, "synthetic");
                rejected(pull, "SOURCE_DRIFT");
            }
        }
        var safe = notices("pull");
        assertEquals("VideoSourceConfigurationToken", safe.get(0).source().get(0).name());
        assertEquals("VideoSourceToken", safe.get(1).source().get(0).name());
    }

    @Test void rejectsCommonApiSecretAndSessionTokenNamesAcrossTopicsAndItems() throws Exception {
        for (String key : List.of("api_secret", "X-Api-Token", "X-Auth-Key", "SessionToken", "id_token",
                "SecretAccessKey", "AccessKeySecret", "api.token", "AppSecret", "Bearer-Token")) {
            var item = response("pull");
            append(first(item, TYPES, "Data"), key, "synthetic");
            rejected(item, "SOURCE_DRIFT");
            var pull = response("pull");
            first(pull, WSNT, "Topic").setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:t",
                "https://camera.invalid/topics?" + key + "=synthetic");
            rejected(pull, "SOURCE_DRIFT");
        }
    }

    @Test void checksCredentialAssignmentsInValuesWithoutRewritingOrdinaryText() throws Exception {
        for (String value : List.of("X-API-Key=synthetic", "client.secret = synthetic",
                "pwd=synthetic", "Cookie: synthetic", "session?X-Auth-Token=synthetic")) {
            var pull = response("pull");
            first(pull, TYPES, "SimpleItem").setAttribute("Value", value);
            rejected(pull, "SOURCE_DRIFT");
        }
        var pull = response("pull");
        first(pull, TYPES, "SimpleItem").setAttribute("Value", " Zone=90% ");
        var safe = EventClient.decodePullMessagesV1(pull, 10).notifications().get(0);
        assertEquals(" Zone=90% ", safe.source().get(0).value());
    }

    @Test void rejectsCredentialBearingNamespaceOnAnySegmentOnlyForThatNotification() throws Exception {
        for (String uri : List.of("https://camera.invalid/topics?access_token=synthetic",
                "urn:example:topic#Client_Secret=synthetic", "https://camera.invalid/x?x=ok&X-Api-Key=synthetic",
                "https://camera.invalid/topics?%61ccess%5ftoken=synthetic",
                "https://camera.invalid/topics?foo=ok%26password%3Dsynthetic")) {
            var pull = response("pull");
            var topic = first(pull, WSNT, "Topic");
            topic.setTextContent("t:RuleEngine/other:CellMotionDetector/Motion");
            topic.setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:other", uri);
            rejected(pull, "SOURCE_DRIFT");
        }
        var pull = response("pull");
        String unknown = "https://camera.invalid/topics?revision=%32";
        first(pull, WSNT, "Topic").setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:t", unknown);
        var safe = EventClient.decodePullMessagesV1(pull, 10).notifications().get(0);
        assertEquals(unknown, safe.topic().namespaceUri());
    }

    @Test void rejectsCredentialBearingCapabilitiesWithoutExposingTheUri() throws Exception {
        var capability = response("properties");
        var node = first(capability, TOPICS, "RuleEngine");
        capability.getOwnerDocument().renameNode(node, "https://camera.invalid/x?client_secret=synthetic", "cam:RuleEngine");
        var failure = assertThrows(InputException.class, () -> EventClient.decodeEventProperties(capability));
        assertEquals("SOURCE_DRIFT", failure.code());
        assertFalse(failure.toString().contains("synthetic"));
    }

    @Test void rejectsUnrepresentableSectionAndWrapperAttributes() throws Exception {
        for (String section : List.of("Data", "Source", "Key")) {
            var pull = response("pull");
            var part = first(pull, TYPES, section);
            part.setAttribute("Sequence", "003");
            rejected(pull, "LOSSLESS_INPUT_UNAVAILABLE");
            part.removeAttribute("Sequence");
            part.setAttributeNS("urn:example:other", "x:EventId", "event-2");
            rejected(pull, "LOSSLESS_INPUT_UNAVAILABLE");
        }
        for (String name : List.of("NotificationMessage", "Message")) {
            var pull = response("pull");
            first(pull, WSNT, name).setAttribute("NotificationId", "notice-2");
            rejected(pull, "LOSSLESS_INPUT_UNAVAILABLE");
        }
    }

    @Test void rejectsMisqualifiedAndDuplicateDialectButAllowsNamespaceDeclarations() throws Exception {
        var pull = response("pull");
        var topic = first(pull, WSNT, "Topic");
        String dialect = topic.getAttribute("Dialect");
        topic.removeAttribute("Dialect");
        topic.setAttributeNS(SERVICE, "tev:Dialect", dialect);
        rejected(pull, "LOSSLESS_INPUT_UNAVAILABLE");
        topic.setAttribute("Dialect", dialect);
        rejected(pull, "LOSSLESS_INPUT_UNAVAILABLE");
        topic.removeAttributeNS(SERVICE, "Dialect");
        first(pull, TYPES, "Data").setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:z", "urn:example:z");
        assertEquals(2, EventClient.decodePullMessagesV1(pull, 10).notifications().size());
    }

    @Test void refusesCompetingTopicSetsAndMisqualifiedCapabilityMarkers() throws Exception {
        var capability = response("properties");
        capability.appendChild(capability.getOwnerDocument().createElementNS(SERVICE, "tev:TopicSet"));
        assertThrows(InputException.class, () -> EventClient.decodeEventProperties(capability));
        var shadowed = response("properties");
        first(shadowed, TOPICS, "MotionAlarm").setAttributeNS(SERVICE, "tev:topic", "false");
        assertThrows(InputException.class, () -> EventClient.decodeEventProperties(shadowed));
    }

    @Test void readsXmlBooleanWhitespaceBeforeGrantingATopicAlias() throws Exception {
        var alias = notices("pull-boundaries").get(0).topic();
        for (String value : List.of(" true ", "\r1\n", "\t  true\n \r", "1", "true")) {
            var properties = response("properties");
            first(properties, TOPICS, "MotionAlarm").setAttributeNS(TOPIC_SET, "wstop:topic", value);
            var capability = EventClient.decodeEventProperties(properties);
            assertTrue(capability.supports(TOPICS, VIDEO));
            assertEquals(TOPICS, capability.resolve(alias).namespaceUri());
        }
        for (String value : List.of(" false ", "\r0\n", "\t false\n \r", "0", "false")) {
            var properties = response("properties");
            first(properties, TOPICS, "MotionAlarm").setAttributeNS(TOPIC_SET, "wstop:topic", value);
            var capability = EventClient.decodeEventProperties(properties);
            assertFalse(capability.supports(TOPICS, VIDEO));
            assertNull(capability.resolve(alias).namespaceUri());
            assertTrue(capability.supports(TOPICS, RULE));
        }
    }

    @Test void conflictingPathsMarkedWithXmlWhitespaceBlockTns1InEitherOrder() throws Exception {
        var alias = notices("pull-boundaries").get(0).topic();
        for (String flag : List.of(" 1 ", "\ttrue\r\n")) {
            for (boolean otherFirst : List.of(false, true)) {
                var properties = response("properties-shadow");
                var foreign = first(properties, "urn:example:other", "VideoSource");
                first(foreign, "*", "MotionAlarm").setAttributeNS(TOPIC_SET, "wstop:topic", flag);
                if (otherFirst) foreign.getParentNode().insertBefore(foreign, first(properties, TOPICS, "VideoSource"));
                var capability = EventClient.decodeEventProperties(properties);
                assertTrue(capability.supports(TOPICS, VIDEO));
                assertTrue(capability.supports("urn:example:other", VIDEO));
                assertNull(capability.resolve(alias).namespaceUri());
            }
        }
    }

    @Test void explicitInvalidTopicMarkersCannotConcealConflictingBindings() throws Exception {
        for (String value : List.of("", " ", "TRUE", "False", "1 0", "t\true", "\u2003true", "1\u00a0")) {
            var properties = response("properties-shadow");
            var foreign = first(properties, "urn:example:other", "VideoSource");
            first(foreign, "*", "MotionAlarm").setAttributeNS(TOPIC_SET, "wstop:topic", value);
            var failure = assertThrows(InputException.class, () -> EventClient.decodeEventProperties(properties));
            assertEquals("LOSSLESS_INPUT_UNAVAILABLE", failure.code());
        }
        var properties = response("properties");
        first(properties, TOPICS, "MotionAlarm").removeAttributeNS(TOPIC_SET, "topic");
        var capability = EventClient.decodeEventProperties(properties);
        assertFalse(capability.supports(TOPICS, VIDEO));
        assertTrue(capability.supports(TOPICS, RULE));
    }

    @Test void onlyXmlWhitespaceCanSurroundTopicExpressionsAndSeparateChildren() throws Exception {
        var pull = response("pull");
        var topic = first(pull, WSNT, "Topic");
        String raw = "\r \tt:" + RULE + "\n ";
        topic.setTextContent(raw);
        var parsed = EventClient.decodePullMessagesV1(pull, 10).notifications().get(0).topic();
        assertEquals(raw, parsed.raw());
        assertEquals(RULE, parsed.localPath());
        topic.setTextContent("\u2003t:" + RULE);
        rejected(pull, "LOSSLESS_INPUT_UNAVAILABLE");
        topic.setTextContent(raw);
        first(pull, TYPES, "Key").appendChild(pull.getOwnerDocument().createTextNode("\u2003"));
        rejected(pull, "LOSSLESS_INPUT_UNAVAILABLE");
    }

    @Test void rejectsWsSecurityLocalAndQualifiedNamesInEveryItemSection() throws Exception {
        for (String section : List.of("Source", "Key", "Data")) {
            for (String name : List.of("UsernameToken", "PasswordText", "PasswordDigest", "wsse:Password",
                    "alt:Username", "prefix:Password_Text", "wsse:Nonce", "BinarySecurityToken",
                    "WSSE:USERname-Token", "wsse.PasswordDigest", "Password Hash", "security:SecurityToken",
                    "{urn:fixture:wsse}Password", "AuthenticationToken", "wsse:SecurityTokenReference")) {
                var pull = response("pull");
                append(first(pull, TYPES, section), name, "synthetic");
                rejected(pull, "SOURCE_DRIFT");
            }
        }
    }

    @Test void rejectsWsSecurityAssignmentsInValuesAndTopicUrisWithoutReturningSecrets() throws Exception {
        for (String name : List.of("PasswordDigest", "PasswordText", "UsernameToken", "wsse:Password",
                "wsse:Nonce", "BinarySecurityToken", "WSSE:Password_Digest")) {
            var pull = response("pull");
            append(first(pull, TYPES, "Data"), "Zone", name + "=synthetic");
            rejected(pull, "SOURCE_DRIFT");
        }
        for (String name : List.of("PasswordText", "%50asswordDigest", "wsse%3AUsernameToken",
                "wsse:Password", "Password+Digest", "Wsse%3aNonce", "BinarySecurityToken")) {
            String uri = "https://camera.invalid/topics?revision=2&" + name + "=synthetic";
            var pull = response("pull");
            first(pull, WSNT, "Topic").setAttributeNS("http://www.w3.org/2000/xmlns/", "xmlns:t", uri);
            rejected(pull, "SOURCE_DRIFT");
            var capability = response("properties");
            var segment = first(capability, TOPICS, "RuleEngine");
            capability.getOwnerDocument().renameNode(segment, uri, "other:RuleEngine");
            var failure = assertThrows(InputException.class, () -> EventClient.decodeEventProperties(capability));
            assertEquals("SOURCE_DRIFT", failure.code());
            assertFalse(failure.toString().contains("synthetic"));
        }
    }

    @Test void ordinaryOnvifTokensAreNotAuthenticationKeys() throws Exception {
        var pull = response("pull");
        for (String name : List.of("VideoSourceConfigurationToken", "VideoSourceToken", "ProfileToken",
                "PTZConfigurationToken", "AudioSourceToken", "AnalyticsConfigurationToken", "tt:ProfileToken")) {
            append(first(pull, TYPES, "Key"), name, "ordinary");
        }
        var result = EventClient.decodePullMessagesV1(pull, 10);
        assertEquals(List.of(), result.rejections());
        assertEquals(9, result.notifications().get(0).key().size());
        assertEquals("tt:ProfileToken", result.notifications().get(0).key().get(8).name());
        assertEquals("\t true\n ", result.notifications().get(0).data().get(0).value());
    }

    @Test void batchRejectionsUseOriginalWireIndexesAndImmutableLists() throws Exception {
        var pull = response("pull-boundaries");
        var rows = pull.getElementsByTagNameNS(WSNT, "NotificationMessage");
        var item = (Element)rows.item(1);
        first(item, TYPES, "SimpleItem").setAttribute("Value", "x".repeat(257));
        var other = (Element)rows.item(4);
        first(other, TYPES, "SimpleItem").removeAttribute("Name");
        var result = EventClient.decodePullMessagesV1(pull, 10);
        assertEquals(List.of(new Rejection(1, "OVERSIZE"), new Rejection(4, "LOSSLESS_INPUT_UNAVAILABLE")),
            result.rejections());
        assertEquals(5, result.notifications().size());
        assertEquals("Deleted", result.notifications().get(3).propertyOperation());
        assertThrows(UnsupportedOperationException.class, result.rejections()::clear);
    }

    @Test void legacyMapApiAndConstructorsRetainTheirOriginalBehavior() throws Exception {
        var old = EventClient.decodePullMessages(response("pull"), 1);
        assertEquals(1, old.notifications().size());
        var row = old.notifications().get(0);
        assertEquals("t:" + RULE, row.topic());
        assertEquals("Changed", row.propertyOperation());
        assertEquals("east", row.source().get("Rule"));
        assertEquals("first", row.key().get("Rule"));
        assertEquals("zone-a", row.data().get("Zone"));
        var legacy = new EventClient.Notification(row.topic(), row.utc(), row.data());
        var result = new EventClient.PullResult(old.currentTime(), old.terminationTime(), List.of(legacy));
        assertEquals("\t true\n ", result.notifications().get(0).data().get("IsMotion"));
        var missing = EventClient.decodePullMessages(response("pull-boundaries"), 10).notifications().get(3);
        assertEquals("", missing.propertyOperation());
    }

    private static void append(Element parent, String name, String value) {
        var item = parent.getOwnerDocument().createElementNS(TYPES, "tt:SimpleItem");
        item.setAttribute("Name", name);
        item.setAttribute("Value", value);
        parent.appendChild(item);
    }
}
