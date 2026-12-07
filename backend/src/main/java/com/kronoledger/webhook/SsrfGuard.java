package com.kronoledger.webhook;

import com.kronoledger.common.error.DomainException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Validates outbound webhook URLs against SSRF attacks by requiring HTTPS, rejecting embedded
 * credentials, and blocking loopback, private, link-local, CGNAT, metadata, and IPv6 ULA ranges.
 */
@Component
public class SsrfGuard {

    private static final String SANDBOX_PATH = "/api/v1/sandbox/webhook-sink";
    private final boolean allowLocalSandbox;

    public SsrfGuard(@Value("${krono.webhooks.allow-local-sandbox:false}") boolean allowLocalSandbox) {
        this.allowLocalSandbox = allowLocalSandbox;
    }

    public URI validate(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new DomainException.InvalidWebhookUrl("Webhook targetUrl is required");
        }

        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw new DomainException.InvalidWebhookUrl("Malformed webhook URL");
        }

        if (uri.getUserInfo() != null) {
            throw new DomainException.InvalidWebhookUrl("Webhook URL must not contain embedded credentials");
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new DomainException.InvalidWebhookUrl("Webhook URL must include a valid host");
        }

        boolean isLocalSandboxTarget = allowLocalSandbox
                && ("http".equals(scheme) || "https".equals(scheme))
                && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host))
                && SANDBOX_PATH.equals(uri.getPath());
        if (isLocalSandboxTarget) {
            return uri;
        }

        if (!"https".equals(scheme)) {
            throw new DomainException.InvalidWebhookUrl("Webhook targetUrl must use HTTPS");
        }

        if ("localhost".equalsIgnoreCase(host) || host.endsWith(".local") || host.endsWith(".internal")) {
            throw new DomainException.InvalidWebhookUrl("Private or local webhook hosts are blocked");
        }

        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            for (InetAddress address : addresses) {
                if (isBlockedAddress(address)) {
                    throw new DomainException.InvalidWebhookUrl(
                            "Webhook host resolves to a blocked private/link-local IP address"
                    );
                }
            }
        } catch (UnknownHostException ex) {
            throw new DomainException.InvalidWebhookUrl("Webhook host could not be resolved: " + host);
        }

        return uri;
    }

    private static boolean isBlockedAddress(InetAddress addr) {
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // Block "this network" 0.0.0.0/8, CGNAT 100.64.0.0/10, and cloud metadata 169.254.0.0/16.
            if (b0 == 0 || (b0 == 100 && b1 >= 64 && b1 <= 127) || (b0 == 169 && b1 == 254)) {
                return true;
            }
        } else if (bytes.length == 16) {
            // Block IPv6 Unique Local Addresses (fc00::/7), which InetAddress.isSiteLocalAddress omits.
            if ((bytes[0] & 0xFE) == 0xFC) {
                return true;
            }
        }
        return false;
    }
}
