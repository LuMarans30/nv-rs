package org.nvrs.android;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Only IDs and the signed download parameters may cross from a browser into an API request. */
final class NexusLink {
    private static final Pattern PATH = Pattern.compile("/mods/([1-9][0-9]{0,9})/files/([1-9][0-9]{0,9})/?");
    final String mod, file;
    private final String query;

    private NexusLink(String mod, String file, String query) {
        this.mod = mod;
        this.file = file;
        this.query = query;
    }

    static NexusLink parse(String raw, long nowSeconds) throws IOException {
        IOException invalid = new IOException("Open a Fallout: New Vegas mod file link from Nexus Mods.");
        if (raw == null || raw.length() > 8192) throw invalid;
        try {
            URI uri = new URI(raw);
            String game = uri.getRawAuthority();
            if (!"nxm".equals(uri.getScheme()) || uri.getRawFragment() != null
                    || !("newvegas".equals(game) || "falloutnv".equals(game))) throw invalid;
            Matcher path = PATH.matcher(uri.getRawPath());
            if (!path.matches()) throw invalid;
            String key = null, expires = null;
            String query = uri.getRawQuery();
            if (query != null) for (String part : query.split("&")) {
                if (part.startsWith("key=")) {
                    if (key != null) throw invalid;
                    key = URLDecoder.decode(part.substring(4), "UTF-8");
                } else if (part.startsWith("expires=")) {
                    if (expires != null) throw invalid;
                    expires = part.substring(8);
                }
            }
            // Premium accounts can also request unsigned links.
            String params = "";
            if (key != null || expires != null) {
                if (key == null || key.isEmpty() || expires == null || !expires.matches("[0-9]{1,12}")) throw invalid;
                if (Long.parseLong(expires) <= nowSeconds) throw new IOException(
                        "Nexus link expired. Use Mod manager download again.");
                params = "?key=" + URLEncoder.encode(key, "UTF-8") + "&expires=" + expires;
            }
            return new NexusLink(path.group(1), path.group(2), params);
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw invalid;
        }
    }

    // The initial mirror comes only from the fixed HTTPS API endpoint, never the nxm link.
    // A redirect may stay on that mirror or move to a Nexus download domain.
    static boolean trustedMirror(URL url, URL apiMirror) {
        String host = url.getHost().toLowerCase(java.util.Locale.ROOT);
        return "https".equals(url.getProtocol()) && url.getUserInfo() == null
                && (url.getPort() == -1 || url.getPort() == 443)
                && host.matches("[a-z0-9.-]+\\.[a-z]{2,}")
                && (host.equalsIgnoreCase(apiMirror.getHost()) || host.endsWith(".nexusmods.com")
                        || host.endsWith(".nexus-cdn.com"));
    }

    private String modUrl() {
        return "https://api.nexusmods.com/v1/games/newvegas/mods/" + mod;
    }

    String metadataEndpoint() { return modUrl() + ".json"; }

    String endpoint() { return modUrl() + "/files/" + file + "/download_link.json" + query; }

    // The native importer uses the file stem. Keep dots in titles and never treat a slash
    // in the title as a directory separator. Native safe_name handles the remaining cleanup.
    String archiveName(String title) {
        String name = title.replace('/', ' ').replace('\\', ' ').trim();
        if (name.isEmpty()) name = "Nexus mod " + mod + " - file " + file;
        return name + ".archive";
    }
}
