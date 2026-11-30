package com.mitele.tv;

import android.net.Uri;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Filtro ligero de dominios y esquemas alimentado 100% desde el JSON del usuario (BYOL).
 * No contiene dominios de terceros hardcodeados en el código fuente.
 */
public class AdBlockFilter {

    private final Set<String> dynamicDomains = new CopyOnWriteArraySet<>();

    public void setDomainsFromJson(String jsonArrayStr) {
        dynamicDomains.clear();
        if (jsonArrayStr == null || jsonArrayStr.trim().isEmpty()) {
            return;
        }
        try {
            JSONArray arr = new JSONArray(jsonArrayStr);
            for (int i = 0; i < arr.length(); i++) {
                addDomain(arr.optString(i, ""));
            }
        } catch (Throwable ignored) {
        }
    }

    public void setDomains(Collection<String> domains) {
        dynamicDomains.clear();
        if (domains == null) return;
        for (String d : domains) {
            addDomain(d);
        }
    }

    public void addDomain(String raw) {
        if (raw == null) return;
        String cleaned = raw.trim().toLowerCase(Locale.ROOT);
        if (cleaned.isEmpty()) return;
        if (cleaned.startsWith("http://")) cleaned = cleaned.substring(7);
        else if (cleaned.startsWith("https://")) cleaned = cleaned.substring(8);
        else if (cleaned.startsWith("//")) cleaned = cleaned.substring(2);
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (!cleaned.isEmpty() && !cleaned.contains(" ")) {
            dynamicDomains.add(cleaned);
        }
    }

    public int getDomainCount() {
        return dynamicDomains.size();
    }

    public boolean isBlockedScheme(String url) {
        if (url == null) return true;
        String lower = url.trim().toLowerCase(Locale.ROOT);
        return !lower.startsWith("http://")
            && !lower.startsWith("https://")
            && !lower.startsWith("file://")
            && !lower.startsWith("about:blank");
    }

    public boolean isBlockedUrl(String url) {
        if (url == null || dynamicDomains.isEmpty()) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        String host = null;
        try {
            Uri uri = Uri.parse(lower);
            host = uri.getHost();
        } catch (Throwable ignored) {
        }
        for (String rule : dynamicDomains) {
            if (rule.contains("/")) {
                if (lower.contains(rule)) return true;
            } else if (host != null) {
                if (host.equals(rule) || host.endsWith("." + rule)) return true;
            } else if (lower.contains(rule)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Protege contra redirecciones publicitarias involuntarias del frame principal
     * (por ej., saltos cross-domain sin gesto del usuario o hacia dominios filtrados).
     */
    public boolean isBlockedMainFrameRedirect(String targetUrl, String currentHost, boolean hasUserGesture) {
        if (targetUrl == null) return true;
        String lower = targetUrl.trim().toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return true;
        }
        if (isBlockedUrl(lower)) {
            return true;
        }
        if (!hasUserGesture && currentHost != null && !currentHost.isEmpty()) {
            try {
                String targetHost = Uri.parse(lower).getHost();
                if (targetHost != null && !sameBaseDomain(currentHost, targetHost)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private boolean sameBaseDomain(String hostA, String hostB) {
        if (hostA == null || hostB == null) return false;
        String a = hostA.toLowerCase(Locale.ROOT);
        String b = hostB.toLowerCase(Locale.ROOT);
        if (a.equals(b)) return true;
        String rootA = extractRootDomain(a);
        String rootB = extractRootDomain(b);
        return rootA != null && rootA.equals(rootB);
    }

    private String extractRootDomain(String host) {
        String[] parts = host.split("\\.");
        if (parts.length < 2) return host;
        return parts[parts.length - 2] + "." + parts[parts.length - 1];
    }

    public static WebResourceResponse emptyResponse() {
        return new WebResourceResponse(
            "text/plain",
            "UTF-8",
            new ByteArrayInputStream("".getBytes(StandardCharsets.UTF_8))
        );
    }
}
