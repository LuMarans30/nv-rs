package org.nvrs.android;

import java.io.IOException;
import java.net.URL;

public final class NexusLinkTest {
    private static final String LINK = "nxm://newvegas/mods/123/files/456";
    private static final String API = "https://api.nexusmods.com/v1/games/newvegas/mods/123/files/456/download_link.json";

    private static void reject(String value) throws Exception {
        try {
            NexusLink.parse(value, 1000);
            throw new AssertionError("Accepted invalid link: " + value);
        } catch (IOException expected) {
            if (expected.getMessage().contains("secret")) throw new AssertionError("Leaked download key");
        }
    }

    public static void main(String[] args) throws Exception {
        NexusLink signed = NexusLink.parse(LINK + "?expires=1001&key=a%2Bb%26c%3D&user_id=42&extra=x", 1000);
        if (!(API + "?key=a%2Bb%26c%3D&expires=1001").equals(signed.endpoint())) throw new AssertionError();
        if (!API.equals(NexusLink.parse(LINK, 1000).endpoint())) throw new AssertionError();
        if (!signed.metadataEndpoint().equals("https://api.nexusmods.com/v1/games/newvegas/mods/123.json"))
            throw new AssertionError("Metadata request must not include the download key");
        if (!signed.archiveName("Fixes/Patch v1.2").equals("Fixes Patch v1.2.archive")) throw new AssertionError();
        if (!signed.archiveName("  ").equals("Nexus mod 123 - file 456.archive")) throw new AssertionError();
        reject(null);
        reject(LINK.replace("nxm", "https"));
        if (!API.equals(NexusLink.parse(LINK.replace("newvegas", "falloutnv"), 1000).endpoint())) throw new AssertionError();
        reject(LINK.replace("newvegas", "fallout4"));
        reject(LINK.replace("newvegas", "user@newvegas"));
        reject(LINK.replace("123", "0"));
        reject(LINK.replace("456", "%2F"));
        reject(LINK + "/more");
        reject(LINK + "?key=secret&expires=1000");
        reject(LINK + "?key=secret");
        reject(LINK + "?expires=1001");
        reject(LINK + "?key=secret&key=two&expires=1001");
        reject(LINK + "?key=secret&expires=not-a-time");
        reject(LINK + "?key=secret%xx&expires=1001");
        URL mirror = new URL("https://mirror.example/mod.zip");
        for (String url : new String[]{"https://mirror.example/mod.zip", "https://mirror.example/redirect",
                "https://cf-files.nexusmods.com/cdn/file.zip", "https://cf-files.nexus-cdn.com/cdn/file.zip"}) {
            if (!NexusLink.trustedMirror(new URL(url), mirror)) throw new AssertionError(url);
        }
        for (String url : new String[]{"http://files.nexusmods.com/", "https://files.nexusmods.com.evil.example/",
                "https://files.nexus-cdn.com.evil.example/", "https://mirror.example.evil.example/",
                "https://user@files.nexusmods.com/", "https://files.nexusmods.com:80/", "file:///tmp/file"}) {
            if (NexusLink.trustedMirror(new URL(url), mirror)) throw new AssertionError(url);
        }
    }
}
