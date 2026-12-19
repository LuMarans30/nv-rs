package org.nvrs.android;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Resolve a link with the user's API key, then stream the archive without credentials. */
final class NexusDownload implements ModStore.Archive {
    private final NexusLink link;
    private final String apiKey;

    NexusDownload(NexusLink link, String apiKey) {
        this.link = link;
        this.apiKey = apiKey;
    }

    private static HttpURLConnection connect(URL url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        connection.setRequestProperty("User-Agent", "nv-rs-android/" + BuildConfig.VERSION_NAME);
        return connection;
    }

    private static final class DownloadError extends IOException {
        DownloadError(String message) { super(message); }
    }

    private String apiRequest(String endpoint) throws IOException {
        HttpURLConnection api = connect(new URL(endpoint));
        try {
            api.setRequestProperty("apikey", apiKey);
            api.setRequestProperty("Application-Name", "nv-rs-android");
            api.setRequestProperty("Application-Version", BuildConfig.VERSION_NAME);
            api.setRequestProperty("Accept", "application/json");
            int code = api.getResponseCode();
            switch (code) {
                case 401: throw new DownloadError("Nexus rejected the API key. Replace it in Settings → Nexus Mods.");
                case 403: throw new DownloadError("Download denied. Use a fresh link from the same account as your API key.");
                case 404: throw new DownloadError("Nexus mod file not found.");
                case 429: throw new DownloadError("Nexus API limit reached. Try again later.");
                case 200: break;
                default: throw new DownloadError("Nexus API request failed (HTTP " + code + ").");
            }
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            try (InputStream input = api.getInputStream()) {
                byte[] buffer = new byte[4096];
                for (int n; (n = input.read(buffer)) != -1;) {
                    if (data.size() + n > 262144) throw new DownloadError("Unexpected Nexus API response.");
                    data.write(buffer, 0, n);
                }
            }
            return data.toString("UTF-8");
        } finally { api.disconnect(); }
    }

    private URL resolve() throws IOException, JSONException {
        JSONArray mirrors = new JSONArray(apiRequest(link.endpoint()));
        if (mirrors.length() == 0) throw new DownloadError("Nexus has no download mirrors for this file.");
        return new URL(mirrors.getJSONObject(0).getString("URI"));
    }

    private String archiveName() {
        try {
            JSONObject mod = new JSONObject(apiRequest(link.metadataEndpoint()));
            return link.archiveName(mod.isNull("name") ? "" : mod.getString("name"));
        } catch (IOException | JSONException e) {
            // A missing title or rate limit shouldn't cost the user a completed download.
            return link.archiveName("");
        }
    }

    @Override public String copy(Context app, OutputStream out, long room, LauncherWork.Operation<?> op)
            throws IOException {
        op.phase("Contacting Nexus Mods…");
        try {
            URL apiMirror = resolve();
            URL url = apiMirror;
            op.phase("Downloading from Nexus Mods…");
            for (int redirects = 0; redirects <= 5; redirects++) {
                if (!NexusLink.trustedMirror(url, apiMirror)) {
                    String host = url.getHost();
                    String server = host.matches("[A-Za-z0-9.-]{1,253}") ? " (" + host + ")" : "";
                    throw new DownloadError("Blocked Nexus download " + (redirects == 0 ? "server" : "redirect")
                            + server + ". Download it manually and use Add mod instead.");
                }
                HttpURLConnection cdn = connect(url);
                try {
                    cdn.setRequestProperty("Accept-Encoding", "identity");
                    int code = cdn.getResponseCode();
                    if (code >= 300 && code < 400 && cdn.getHeaderField("Location") != null) {
                        url = new URL(url, cdn.getHeaderField("Location"));
                        continue;
                    }
                    if (code != 200) throw new DownloadError("Nexus download failed (HTTP " + code + "). Try a fresh link.");
                    long size = cdn.getContentLengthLong();
                    if (size > room) throw new DownloadError("Not enough internal storage to download this mod.");
                    try (InputStream input = cdn.getInputStream()) {
                        long copied = ModStore.copyArchive(input, out, room, op);
                        if (copied == 0 || (size >= 0 && copied != size)) throw new DownloadError("Incomplete Nexus download.");
                    }
                } finally { cdn.disconnect(); }
                op.phase("Reading Nexus mod title…");
                return archiveName();
            }
            throw new DownloadError("Too many Nexus download redirects.");
        } catch (DownloadError e) {
            throw e;
        } catch (IOException | JSONException e) {
            // Network and JSON exceptions may contain a signed URL. Never display or log it.
            throw new IOException("Nexus download failed. Check your connection and storage, then try a fresh link.");
        }
    }
}
