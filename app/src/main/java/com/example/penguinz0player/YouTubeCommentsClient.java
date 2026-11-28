package com.example.penguinz0player;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Retrieves public YouTube comments through the same undocumented InnerTube endpoint
 * used by YouTube's web client. It deliberately does not load the YouTube watch page
 * into a WebView, so the app can render comments in its own normal document flow.
 */
final class YouTubeCommentsClient {
    private static final String USER_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    private static final int TIMEOUT_MS = 15000;
    private static final int MAX_RESPONSE_CHARS = 16 * 1024 * 1024;

    private final Map<String, Session> sessions = new LinkedHashMap<>();

    static final class PageResult {
        final JSONArray comments;
        final boolean hasMore;
        final String message;
        final boolean append;

        PageResult(JSONArray comments, boolean hasMore, String message, boolean append) {
            this.comments = comments;
            this.hasMore = hasMore;
            this.message = message;
            this.append = append;
        }

        JSONObject toJson() throws JSONException {
            JSONObject result = new JSONObject();
            result.put("comments", comments);
            result.put("hasMore", hasMore);
            result.put("message", message == null ? "" : message);
            result.put("append", append);
            return result;
        }
    }

    private static final class Session {
        final String apiKey;
        final String clientVersion;
        final JSONObject context;
        final String fallbackContinuation;
        String continuation;

        Session(String apiKey, String clientVersion, JSONObject context,
                String continuation, String fallbackContinuation) {
            this.apiKey = apiKey;
            this.clientVersion = clientVersion;
            this.context = context;
            this.continuation = continuation;
            this.fallbackContinuation = fallbackContinuation;
        }
    }

    synchronized PageResult load(String videoId, boolean append) throws Exception {
        if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{11}")) {
            throw new IOException("Invalid video ID.");
        }

        Session session = sessions.get(videoId);
        if (!append || session == null) {
            session = createSession(videoId);
            sessions.put(videoId, session);
        } else if (session.continuation == null || session.continuation.isEmpty()) {
            return new PageResult(new JSONArray(), false, "There are no more comments to load.", true);
        }

        JSONObject data;
        String requestedContinuation = session.continuation;
        try {
            data = requestNext(session, videoId, requestedContinuation);
        } catch (Exception firstFailure) {
            if (append || session.fallbackContinuation == null
                    || session.fallbackContinuation.equals(requestedContinuation)) {
                throw firstFailure;
            }
            // A token scraped from the watch page is a fallback for YouTube clients
            // that reject the locally generated comments-section token.
            data = requestNext(session, videoId, session.fallbackContinuation);
        }

        JSONArray comments = extractComments(data);
        if (!append && comments.length() == 0 && session.fallbackContinuation != null
                && !session.fallbackContinuation.equals(requestedContinuation)) {
            try {
                JSONObject fallbackData = requestNext(session, videoId, session.fallbackContinuation);
                JSONArray fallbackComments = extractComments(fallbackData);
                if (fallbackComments.length() > comments.length()) {
                    data = fallbackData;
                    comments = fallbackComments;
                }
            } catch (Exception ignored) {
                // Preserve the first response; the page will show its useful empty/error state.
            }
        }

        String next = findContinuation(data);
        session.continuation = next;
        String message = comments.length() == 0
                ? "YouTube returned no readable comments. Comments may be disabled, restricted, or YouTube may have changed its response."
                : "";
        return new PageResult(comments, next != null && !next.isEmpty(), message, append);
    }

    private JSONObject requestNext(Session session, String videoId, String continuation) throws Exception {
        String endpoint = "https://www.youtube.com/youtubei/v1/next?key=" + session.apiKey + "&prettyPrint=false";
        JSONObject payload = new JSONObject();
        payload.put("context", session.context);
        payload.put("continuation", continuation);
        String response = request(endpoint, "POST", payload.toString(), session.clientVersion,
                "https://www.youtube.com/watch?v=" + videoId);
        JSONObject data = new JSONObject(response);
        JSONObject error = data.optJSONObject("error");
        if (error != null) {
            String detail = error.optString("message", "YouTube rejected the comments request.");
            throw new IOException(detail);
        }
        return data;
    }

    private Session createSession(String videoId) throws Exception {
        String watchUrl = "https://www.youtube.com/watch?v=" + videoId;
        String html = request(watchUrl, "GET", null, null, null);
        String apiKey = findFirst(html, "\\\"INNERTUBE_API_KEY\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"");
        if (apiKey == null) {
            String lower = html.toLowerCase(Locale.US);
            if (lower.contains("consent.youtube.com") || lower.contains("before you continue")) {
                throw new IOException("YouTube returned a consent page instead of the video page. Try again after opening YouTube once in your browser.");
            }
            if (lower.contains("sign in to confirm") || lower.contains("unusual traffic")) {
                throw new IOException("YouTube is asking to verify this request. Public comments cannot be fetched until YouTube allows the request.");
            }
            throw new IOException("YouTube did not provide its InnerTube API key. The request may have been blocked.");
        }

        String clientVersion = findFirst(html,
                "\\\"INNERTUBE_CONTEXT_CLIENT_VERSION\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"");
        JSONObject context = extractObjectAfterKey(html, "INNERTUBE_CONTEXT");
        if (context == null) context = new JSONObject();
        JSONObject client = context.optJSONObject("client");
        if (client == null) client = new JSONObject();
        if (clientVersion == null || clientVersion.isEmpty()) {
            clientVersion = client.optString("clientVersion", "2.20261128.00.00");
        }
        if (!client.has("clientName")) client.put("clientName", "WEB");
        if (!client.has("clientVersion")) client.put("clientVersion", clientVersion);
        if (!client.has("hl")) client.put("hl", "en");
        if (!client.has("gl")) client.put("gl", "US");
        context.put("client", client);

        String scrapedContinuation = findCommentsContinuation(html);
        String generatedContinuation = buildCommentsContinuation(videoId);
        if (generatedContinuation == null && scrapedContinuation == null) {
            throw new IOException("Could not prepare a YouTube comments request for this video.");
        }
        String initialContinuation = generatedContinuation != null ? generatedContinuation : scrapedContinuation;
        return new Session(apiKey, clientVersion, context, initialContinuation,
                scrapedContinuation);
    }

    /** Builds the WEB comments-section protobuf token used by YouTube.js. */
    private static String buildCommentsContinuation(String videoId) throws IOException {
        try {
            ByteArrayOutputStream context = new ByteArrayOutputStream();
            writeStringField(context, 2, videoId);

            ByteArrayOutputStream options = new ByteArrayOutputStream();
            writeStringField(options, 4, videoId);
            // sortBy=0 is the default (Top comments).
            writeVarintField(options, 15, 2); // type=2 means video comments.
            writeStringField(options, 16, ""); // optional comment id, empty for top-level comments.

            ByteArrayOutputStream params = new ByteArrayOutputStream();
            writeMessageField(params, 4, options.toByteArray());
            writeStringField(params, 8, "comments-section");

            ByteArrayOutputStream outer = new ByteArrayOutputStream();
            writeMessageField(outer, 2, context.toByteArray());
            writeVarintField(outer, 3, 6);
            writeMessageField(outer, 6, params.toByteArray());
            String base64 = Base64.encodeToString(outer.toByteArray(), Base64.NO_WRAP);
            return URLEncoder.encode(base64, "UTF-8");
        } catch (Exception e) {
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("Could not create YouTube comments token.", e);
        }
    }

    private static void writeStringField(ByteArrayOutputStream out, int field, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeVarint(out, ((long) field << 3) | 2L);
        writeVarint(out, bytes.length);
        out.write(bytes);
    }

    private static void writeMessageField(ByteArrayOutputStream out, int field, byte[] value) throws IOException {
        writeVarint(out, ((long) field << 3) | 2L);
        writeVarint(out, value.length);
        out.write(value);
    }

    private static void writeVarintField(ByteArrayOutputStream out, int field, long value) throws IOException {
        writeVarint(out, (long) field << 3);
        writeVarint(out, value);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) throws IOException {
        while ((value & ~0x7FL) != 0) {
            out.write((int) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
        out.write((int) value);
    }

    private static String request(String address, String method, String body,
                                  String clientVersion, String referer) throws IOException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(address).openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            connection.setRequestProperty("Cookie", "SOCS=CAISAiAD");
            connection.setRequestProperty("Accept", method.equals("POST")
                    ? "application/json, text/plain, */*" : "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            connection.setRequestProperty("Connection", "close");
            if (referer != null) connection.setRequestProperty("Referer", referer);
            if (method.equals("POST")) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                connection.setRequestProperty("Origin", "https://www.youtube.com");
                connection.setRequestProperty("X-YouTube-Client-Name", "1");
                if (clientVersion != null) connection.setRequestProperty("X-YouTube-Client-Version", clientVersion);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(bytes);
                }
            }

            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String text = readLimited(stream);
            if (status < 200 || status >= 300) {
                String detail = text == null ? "" : text.replace('\n', ' ').replace('\r', ' ');
                if (detail.length() > 240) detail = detail.substring(0, 240);
                throw new IOException("YouTube request failed (HTTP " + status + "). " + detail);
            }
            return text == null ? "" : text;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String readLimited(InputStream input) throws IOException {
        if (input == null) return "";
        try (InputStream in = input;
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_CHARS) throw new IOException("YouTube response was unexpectedly large.");
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String findFirst(String source, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(source);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static JSONObject extractObjectAfterKey(String source, String key) {
        int keyAt = source.indexOf("\"" + key + "\"");
        if (keyAt < 0) return null;
        int colon = source.indexOf(':', keyAt + key.length() + 2);
        if (colon < 0) return null;
        int start = source.indexOf('{', colon + 1);
        if (start < 0) return null;
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < source.length(); i++) {
            char c = source.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '{') depth++;
            else if (c == '}' && --depth == 0) {
                try { return new JSONObject(source.substring(start, i + 1)); }
                catch (JSONException ignored) { return null; }
            }
        }
        return null;
    }

    private static String findCommentsContinuation(String html) {
        Matcher matcher = Pattern.compile("\\\"continuationCommand\\\"\\s*:\\s*\\{\\s*\\\"token\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"").matcher(html);
        while (matcher.find()) {
            String token = matcher.group(1);
            String decoded = decodeToken(token).toLowerCase(Locale.US);
            if (decoded.contains("comments-section") || decoded.contains("comments_section")) return token;
        }
        // Some YouTube responses expose the panel target nearby but use an opaque token.
        int marker = html.toLowerCase(Locale.US).indexOf("engagement-panel-comments-section");
        if (marker >= 0) {
            int end = Math.min(html.length(), marker + 12000);
            Matcher nearby = Pattern.compile("\\\"continuationCommand\\\"\\s*:\\s*\\{\\s*\\\"token\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"").matcher(html.substring(marker, end));
            if (nearby.find()) return nearby.group(1);
        }
        return null;
    }

    private static String findContinuation(JSONObject root) {
        String[] preferred = new String[1];
        String[] first = new String[1];
        findPageContinuation(root, false, preferred, first);
        return preferred[0] != null ? preferred[0] : first[0];
    }

    private static void findPageContinuation(Object value, boolean insideReplies,
                                             String[] preferred, String[] first) {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            java.util.Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object child = object.opt(key);
                boolean replyBranch = insideReplies || key.toLowerCase(Locale.US).contains("repl")
                        || key.equals("commentRepliesRenderer");
                if (!replyBranch && "continuationItemRenderer".equals(key) && child instanceof JSONObject) {
                    JSONObject renderer = (JSONObject) child;
                    JSONObject endpoint = renderer.optJSONObject("continuationEndpoint");
                    JSONObject command = endpoint == null ? null : endpoint.optJSONObject("continuationCommand");
                    if (command != null) considerToken(command.optString("token", null), preferred, first);
                }
                if (!replyBranch && (key.equals("nextContinuationData") || key.equals("reloadContinuationData"))
                        && child instanceof JSONObject) {
                    considerToken(((JSONObject) child).optString("continuation", null), preferred, first);
                }
                findPageContinuation(child, replyBranch, preferred, first);
            }
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length(); i++) {
                findPageContinuation(array.opt(i), insideReplies, preferred, first);
            }
        }
    }

    private static void considerToken(String token, String[] preferred, String[] first) {
        if (token == null || token.isEmpty()) return;
        if (first[0] == null) first[0] = token;
        String decoded = decodeToken(token).toLowerCase(Locale.US);
        if (decoded.contains("comments-section") || decoded.contains("comments_section")) preferred[0] = token;
    }

    private static String decodeToken(String token) {
        try {
            byte[] bytes = Base64.decode(token, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static JSONArray extractComments(JSONObject root) throws JSONException {
        LinkedHashMap<String, JSONObject> collected = new LinkedHashMap<>();
        collectComments(root, collected);
        JSONArray result = new JSONArray();
        for (JSONObject comment : collected.values()) result.put(comment);
        return result;
    }

    private static void collectComments(Object value, LinkedHashMap<String, JSONObject> output) throws JSONException {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            java.util.Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object child = object.opt(key);
                if ("commentThreadRenderer".equals(key) && child instanceof JSONObject) {
                    JSONObject thread = (JSONObject) child;
                    JSONObject commentNode = thread.optJSONObject("comment");
                    JSONObject renderer = commentNode == null ? null : commentNode.optJSONObject("commentRenderer");
                    if (renderer != null) addComment(parseRenderer(renderer), output);
                    else if (commentNode != null) collectComments(commentNode, output);
                    // Do not descend into replies; they are not separate top-level comments.
                } else if ("commentRenderer".equals(key) && child instanceof JSONObject) {
                    addComment(parseRenderer((JSONObject) child), output);
                } else if ("commentViewModel".equals(key) && child instanceof JSONObject) {
                    addComment(parseViewModel((JSONObject) child), output);
                } else {
                    collectComments(child, output);
                }
            }
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length(); i++) collectComments(array.opt(i), output);
        }
    }

    private static void addComment(JSONObject comment, LinkedHashMap<String, JSONObject> output) {
        if (comment == null) return;
        String id = comment.optString("id", "");
        String text = comment.optString("text", "");
        String author = comment.optString("author", "");
        if (text.trim().isEmpty()) return;
        if (id.isEmpty()) id = author + "|" + text;
        if (!output.containsKey(id)) output.put(id, comment);
    }

    private static JSONObject parseRenderer(JSONObject renderer) throws JSONException {
        JSONObject result = new JSONObject();
        result.put("id", renderer.optString("commentId", ""));
        result.put("author", textOf(renderer.opt("authorText")));
        result.put("text", textOf(renderer.opt("contentText")));
        result.put("published", textOf(renderer.opt("publishedTimeText")));
        result.put("likes", textOf(renderer.opt("voteCount")));
        result.put("replies", textOf(renderer.opt("replyCount")));
        if (result.optString("replies").isEmpty()) result.put("replies", textOf(renderer.opt("replyCountText")));
        result.put("avatar", thumbnailUrl(renderer.opt("authorThumbnail")));
        result.put("pinned", renderer.optBoolean("isPinned", false) || renderer.optJSONObject("pinnedCommentBadge") != null);
        result.put("creator", renderer.optBoolean("authorIsChannelOwner", false));
        result.put("verified", renderer.optBoolean("authorIsVerified", false));
        result.put("hearted", renderer.optBoolean("isHearted", false));
        return result;
    }

    private static JSONObject parseViewModel(JSONObject model) throws JSONException {
        JSONObject result = new JSONObject();
        result.put("id", model.optString("commentId", model.optString("commentKey", "")));
        result.put("author", textOf(model.opt("authorText")));
        result.put("text", textOf(model.opt("contentText")));
        result.put("published", textOf(model.opt("publishedTimeText")));
        result.put("likes", textOf(model.opt("voteCount")));
        result.put("replies", textOf(model.opt("replyCount")));
        result.put("avatar", thumbnailUrl(model.opt("authorThumbnail")));
        result.put("pinned", model.optBoolean("isPinned", false));
        result.put("creator", model.optBoolean("authorIsChannelOwner", false));
        result.put("verified", model.optBoolean("authorIsVerified", false));
        result.put("hearted", model.optBoolean("isHearted", false));
        return result;
    }

    private static String textOf(Object value) {
        if (value == null || value == JSONObject.NULL) return "";
        if (value instanceof String) return (String) value;
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            String simple = object.optString("simpleText", "");
            if (!simple.isEmpty()) return simple;
            String content = object.optString("content", "");
            if (!content.isEmpty()) return content;
            String text = object.optString("text", "");
            if (!text.isEmpty()) return text;
            JSONArray runs = object.optJSONArray("runs");
            if (runs != null) {
                StringBuilder builder = new StringBuilder();
                for (int i = 0; i < runs.length(); i++) {
                    Object run = runs.opt(i);
                    if (run instanceof JSONObject) {
                        JSONObject runObject = (JSONObject) run;
                        String part = runObject.optString("text", "");
                        if (part.isEmpty()) part = textOf(runObject.opt("emoji"));
                        builder.append(part);
                    }
                }
                return builder.toString();
            }
        }
        if (value instanceof JSONArray) {
            StringBuilder builder = new StringBuilder();
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length(); i++) builder.append(textOf(array.opt(i)));
            return builder.toString();
        }
        return "";
    }

    private static String thumbnailUrl(Object value) {
        if (!(value instanceof JSONObject)) return "";
        JSONObject object = (JSONObject) value;
        JSONArray thumbnails = object.optJSONArray("thumbnails");
        if (thumbnails == null) thumbnails = object.optJSONArray("sources");
        if (thumbnails != null && thumbnails.length() > 0) {
            JSONObject last = thumbnails.optJSONObject(thumbnails.length() - 1);
            if (last != null) {
                String url = last.optString("url", "");
                if (url.startsWith("https://")) return url;
            }
        }
        String url = object.optString("url", "");
        return url.startsWith("https://") ? url : "";
    }
}
