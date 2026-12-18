package io.github.otakukisaragishintaro.boundlesschatdiscord.core;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Discovers model IDs through the common OpenAI-compatible GET /models resource.
 * The configured API base URL is authoritative; no provider host is substituted.
 */
public final class ModelCatalog {
    private static final int MAX_PAGES = 20;
    private static final int PAGE_LIMIT = 1000;

    private ModelCatalog() { }

    public static List<String> fetch(String apiUrl, String apiKey, String protocol,
                                     @Nullable String extraHeaders, int timeoutMs,
                                     Http.Request request) throws TranslationException {
        if (apiUrl == null || apiUrl.trim().isEmpty()) {
            throw new TranslationException(TranslationException.Kind.CONFIG, "请先填写 API URL");
        }
        String base = trimTrailingSlashes(apiUrl);
        String endpoint = base.endsWith("/models") ? base : base + "/models";
        Http.Headers headers = new Http.Headers();
        if (Config.PROTOCOL_ANTHROPIC_MESSAGES.equals(protocol)) {
            if (apiKey != null && !apiKey.trim().isEmpty()) {
                headers.add("x-api-key", apiKey.trim());
            }
            headers.add("anthropic-version", "2023-06-01");
        } else if (apiKey != null && !apiKey.trim().isEmpty()) {
            headers.add("Authorization", "Bearer " + apiKey.trim());
        }
        Http.Headers configured = Http.Headers.parse(extraHeaders == null ? "" : extraHeaders);
        // Configured headers are applied last, allowing gateways to provide their own auth scheme.
        headers.addAll(configured);

        Http http = new Http(timeoutMs);
        Set<String> modelIds = new LinkedHashSet<>();
        Set<String> cursors = new LinkedHashSet<>();
        String nextUrl = endpoint;
        for (int page = 0; page < MAX_PAGES; page++) {
            request.checkCancelled();
            Http.Response response = http.getJson(nextUrl, headers, request);
            if (!response.isSuccess()) {
                String detail = response.body == null ? "" : response.body.trim();
                if (detail.length() > 300) detail = detail.substring(0, 300);
                throw new TranslationException(TranslationException.Kind.HTTP,
                        "模型列表接口返回 HTTP " + response.status
                                + (detail.isEmpty() ? "" : "：" + detail),
                        response.status, null);
            }
            JSONObject root;
            try {
                root = new JSONObject(response.body);
            } catch (JSONException invalid) {
                throw new TranslationException(TranslationException.Kind.PARSE,
                        "模型列表响应不是有效 JSON", response.status, invalid);
            }
            JSONArray items = root.optJSONArray("data");
            boolean geminiShape = false;
            if (items == null) {
                items = root.optJSONArray("models");
                geminiShape = items != null;
            }
            if (items == null) {
                throw new TranslationException(TranslationException.Kind.PARSE,
                        "模型列表响应缺少 data 或 models 数组", response.status, null);
            }
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                String id = item.optString(geminiShape ? "name" : "id", "").trim();
                if (id.isEmpty() && geminiShape) id = item.optString("id", "").trim();
                if (id.startsWith("models/")) id = id.substring("models/".length());
                if (!id.isEmpty()) modelIds.add(id);
            }

            boolean hasMore = root.optBoolean("has_more", false);
            String lastId = root.optString("last_id", "").trim();
            if (!hasMore || lastId.isEmpty()) break;
            if (!cursors.add(lastId)) {
                throw new TranslationException(TranslationException.Kind.PARSE,
                        "模型列表分页游标重复，已停止读取", response.status, null);
            }
            try {
                String separator = endpoint.contains("?") ? "&" : "?";
                nextUrl = endpoint + separator + "limit=" + PAGE_LIMIT
                        + "&after_id=" + URLEncoder.encode(lastId, "UTF-8");
            } catch (Exception impossible) {
                throw new TranslationException(TranslationException.Kind.CONFIG,
                        "模型列表分页参数编码失败", impossible);
            }
            if (page == MAX_PAGES - 1) {
                throw new TranslationException(TranslationException.Kind.PARSE,
                        "模型列表页数超过安全上限（" + MAX_PAGES + "）");
            }
            request.prepareForNextCall();
        }
        if (modelIds.isEmpty()) {
            throw new TranslationException(TranslationException.Kind.EMPTY,
                    "接口返回成功，但没有发现可用模型");
        }
        return new ArrayList<>(modelIds);
    }

    static List<String> parseModels(String json) throws TranslationException {
        try {
            JSONObject root = new JSONObject(json);
            JSONArray items = root.optJSONArray("data");
            boolean geminiShape = false;
            if (items == null) {
                items = root.optJSONArray("models");
                geminiShape = items != null;
            }
            if (items == null) {
                throw new TranslationException(TranslationException.Kind.PARSE,
                        "模型列表响应缺少 data 或 models 数组");
            }
            Set<String> ids = new LinkedHashSet<>();
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                String id = item.optString(geminiShape ? "name" : "id", "").trim();
                if (id.isEmpty() && geminiShape) id = item.optString("id", "").trim();
                if (id.startsWith("models/")) id = id.substring(7);
                if (!id.isEmpty()) ids.add(id);
            }
            return new ArrayList<>(ids);
        } catch (JSONException invalid) {
            throw new TranslationException(TranslationException.Kind.PARSE,
                    "模型列表响应不是有效 JSON", invalid);
        }
    }

    private static String trimTrailingSlashes(String value) {
        if (value == null) return "";
        String result = value.trim();
        while (result.endsWith("/")) result = result.substring(0, result.length() - 1);
        return result;
    }
}
