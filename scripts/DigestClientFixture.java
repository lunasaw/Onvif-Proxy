package io.github.lunasaw.onvif.client;

import java.io.IOException;
import java.net.URI;

/** In-memory client side of the SDK Digest contract. */
public final class DigestClientFixture {
    public static String response(String challenge, String password, URI endpoint) throws IOException {
        return DigestHeader.create(challenge, new OnvifClient.Credentials("fixture",password),endpoint);
    }
}
