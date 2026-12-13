package com.paicli.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 长期记忆语义索引的 ES8 实现：共享索引 {@code paicli-memory-{向量维度}}，HNSW kNN + cosine。
 *
 * <p>直连 REST（OkHttp + Jackson），写法和 {@code rag.ElasticsearchStore} 一致，不引入官方客户端。
 * 和代码索引的差别：</p>
 * <ul>
 *   <li>只存向量和指纹，不存记忆正文——召回结果按 {@code entryId} 回本地 JSON 取内容；</li>
 *   <li>超时短得多（连接 1s / 读取 2s），记忆召回每轮都会跑，不能拖住对话；</li>
 *   <li>文档带 {@code origin}（本机标识），同步时只和本机写入的文档对齐，多台机器共用一个 ES 也不会互相删索引。</li>
 * </ul>
 */
public class EsMemoryIndex implements MemorySemanticIndex {

    /**
     * 索引名带向量维度：换 Embedding 模型（维度变化）时自动换一个新索引，
     * 不会撞上旧 mapping 的 dims 校验失败；旧索引留着不影响召回（按 origin 过滤）。
     */
    static String defaultIndexName(int dims) {
        return "paicli-memory-" + dims;
    }
    private static final int MAX_DOCS = 2000;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final MediaType JSON = MediaType.parse("application/json");
    private static final OkHttpClient HTTP_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build();
    private static final Set<String> ENSURED_INDICES = ConcurrentHashMap.newKeySet();

    private final String baseUrl;
    private final String authHeader;
    private final String origin;
    private final int dims;
    private final String indexName;

    public EsMemoryIndex(String baseUrl, String username, String password, String apiKey,
                         int dims, String origin) {
        this(defaultIndexName(dims), baseUrl, username, password, apiKey, dims, origin);
    }

    /** 显式指定索引名，集成测试用独立索引，避免和真实记忆索引共用 mapping。 */
    public EsMemoryIndex(String indexName, String baseUrl, String username, String password, String apiKey,
                         int dims, String origin) {
        this.indexName = indexName;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.authHeader = buildAuthHeader(username, password, apiKey);
        this.dims = dims;
        this.origin = origin;
    }

    private static String buildAuthHeader(String username, String password, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            return "ApiKey " + apiKey;
        }
        if (username != null && !username.isBlank()) {
            String credentials = username + ":" + (password == null ? "" : password);
            return "Basic " + Base64.getEncoder()
                    .encodeToString(credentials.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return null;
    }

    // ---------- 索引管理 ----------

    private void ensureIndex() throws IOException {
        if (ENSURED_INDICES.contains(indexName)) {
            return;
        }
        if (!http("HEAD", "/" + indexName, null).isSuccessful()) {
            ObjectNode body = MAPPER.createObjectNode();
            body.set("mappings", mapping());
            Response response = http("PUT", "/" + indexName, body.toString());
            if (!response.isSuccessful()) {
                throw new IOException("创建 ES 记忆索引失败 " + indexName + ": " + safeBody(response));
            }
        }
        ENSURED_INDICES.add(indexName);
    }

    private ObjectNode mapping() {
        ObjectNode embedding = MAPPER.createObjectNode();
        embedding.put("type", "dense_vector");
        embedding.put("dims", dims);
        embedding.put("index", true);
        embedding.put("similarity", "cosine");

        ObjectNode properties = MAPPER.createObjectNode();
        properties.set("embedding", embedding);
        properties.set("entry_id", keyword());
        properties.set("project", keyword());
        properties.set("scope", keyword());
        properties.set("origin", keyword());
        properties.set("content_hash", keyword());
        properties.set("embedding_model", keyword());

        ObjectNode mapping = MAPPER.createObjectNode();
        mapping.set("properties", properties);
        return mapping;
    }

    private static ObjectNode keyword() {
        ObjectNode prop = MAPPER.createObjectNode();
        prop.put("type", "keyword");
        return prop;
    }

    // ---------- 检索 ----------

    @Override
    public List<Hit> search(float[] queryEmbedding, String projectKey, int topK) throws IOException {
        if (queryEmbedding.length != dims) {
            throw new IOException("查询向量 " + queryEmbedding.length + " 维，记忆索引映射为 " + dims
                    + " 维（换 Embedding 模型后需要 /memory reindex）");
        }
        ensureIndex();

        ObjectNode knn = MAPPER.createObjectNode();
        knn.put("field", "embedding");
        ArrayNode vector = knn.putArray("query_vector");
        for (float value : queryEmbedding) {
            vector.add(value);
        }
        knn.put("k", Math.max(1, topK));
        knn.put("num_candidates", Math.max(100, topK * 10));
        knn.set("filter", visibilityFilter(projectKey));

        ObjectNode body = MAPPER.createObjectNode();
        body.set("knn", knn);

        List<Hit> hits = new ArrayList<>();
        for (JsonNode hit : postJson("/" + indexName + "/_search", body).path("hits").path("hits")) {
            JsonNode source = hit.path("_source");
            hits.add(new Hit(
                    source.path("entry_id").asText(),
                    source.path("project").asText(),
                    source.path("scope").asText(),
                    hit.path("_score").asDouble(0.0)));
        }
        return hits;
    }

    /**
     * 可见性过滤：global 条目所有项目可见；project 条目只在本项目可见。
     * 外层 filter 再限定 origin，避免共用 ES 的其他机器写进来的文档占召回名额。
     */
    private ObjectNode visibilityFilter(String projectKey) {
        ObjectNode projectClause = MAPPER.createObjectNode();
        ObjectNode projectBool = MAPPER.createObjectNode();
        ArrayNode projectFilter = projectBool.putArray("filter");
        projectFilter.add(term("scope", "project"));
        projectFilter.add(term("project", projectKey == null ? "" : projectKey));
        projectClause.set("bool", projectBool);

        ObjectNode bool = MAPPER.createObjectNode();
        ArrayNode should = bool.putArray("should");
        should.add(term("scope", "global"));
        should.add(projectClause);
        bool.put("minimum_should_match", 1);

        ArrayNode filter = bool.putArray("filter");
        filter.add(term("origin", origin));
        return wrapBool(bool);
    }

    // ---------- 差量同步 ----------

    @Override
    public List<Doc> snapshot() throws IOException {
        ensureIndex();
        ObjectNode body = MAPPER.createObjectNode();
        ObjectNode bool = MAPPER.createObjectNode();
        ArrayNode filter = bool.putArray("filter");
        filter.add(term("origin", origin));
        body.set("query", wrapBool(bool));
        body.put("size", MAX_DOCS);
        body.set("_source", MAPPER.createArrayNode().add("entry_id").add("project")
                .add("scope").add("content_hash").add("embedding_model"));

        List<Doc> docs = new ArrayList<>();
        for (JsonNode hit : postJson("/" + indexName + "/_search", body).path("hits").path("hits")) {
            JsonNode source = hit.path("_source");
            docs.add(new Doc(
                    source.path("entry_id").asText(),
                    source.path("project").asText(),
                    source.path("scope").asText(),
                    source.path("content_hash").asText(),
                    source.path("embedding_model").asText("")));
        }
        return docs;
    }

    @Override
    public void upsert(List<Upsert> upserts) throws IOException {
        if (upserts.isEmpty()) {
            return;
        }
        ensureIndex();
        StringBuilder ndjson = new StringBuilder();
        for (Upsert upsert : upserts) {
            if (upsert.embedding().length != dims) {
                throw new IOException("向量维度不匹配：记忆索引映射为 " + dims + " 维，实际 "
                        + upsert.embedding().length + " 维");
            }
            Doc doc = upsert.doc();
            ndjson.append("{\"index\":{\"_id\":\"").append(doc.key()).append("\"}}\n");
            ObjectNode source = MAPPER.createObjectNode();
            source.put("entry_id", doc.entryId());
            source.put("project", doc.project());
            source.put("scope", doc.scope());
            source.put("origin", origin);
            source.put("content_hash", doc.contentHash());
            source.put("embedding_model", doc.embeddingModel());
            ArrayNode vector = source.putArray("embedding");
            for (float value : upsert.embedding()) {
                vector.add(value);
            }
            ndjson.append(source).append('\n');
        }
        bulk(ndjson.toString());
    }

    @Override
    public void delete(List<String> docKeys) throws IOException {
        if (docKeys.isEmpty()) {
            return;
        }
        ensureIndex();
        StringBuilder ndjson = new StringBuilder();
        for (String key : docKeys) {
            ndjson.append("{\"delete\":{\"_id\":\"").append(key).append("\"}}\n");
        }
        bulk(ndjson.toString());
    }

    private void bulk(String ndjson) throws IOException {
        Response response = http("POST", "/" + indexName + "/_bulk?refresh=true", ndjson);
        if (!response.isSuccessful()) {
            throw new IOException("ES 记忆索引批量写入失败: " + safeBody(response));
        }
    }

    // ---------- HTTP / JSON 基础 ----------

    private JsonNode postJson(String path, ObjectNode body) throws IOException {
        Response response = http("POST", path, body.toString());
        String responseBody = safeBody(response);
        if (!response.isSuccessful()) {
            throw new IOException("ES 记忆索引请求失败 [" + path + "]: " + responseBody);
        }
        try {
            return MAPPER.readTree(responseBody);
        } catch (IOException e) {
            throw new IOException("ES 记忆索引响应解析失败: " + e.getMessage(), e);
        }
    }

    private Response http(String method, String path, String jsonBody) throws IOException {
        Request.Builder builder = new Request.Builder()
                .url(baseUrl + path)
                .header("Content-Type", "application/json");
        if (authHeader != null) {
            builder.header("Authorization", authHeader);
        }
        switch (method) {
            case "HEAD" -> builder.head();
            case "PUT" -> builder.put(RequestBody.create(jsonBody == null ? "{}" : jsonBody, JSON));
            case "POST" -> builder.post(RequestBody.create(jsonBody == null ? "{}" : jsonBody, JSON));
            default -> builder.get();
        }
        try {
            return HTTP_CLIENT.newCall(builder.build()).execute();
        } catch (IOException e) {
            throw new IOException("无法连接 Elasticsearch（" + baseUrl + "）: " + e.getMessage(), e);
        }
    }

    private static String safeBody(Response response) {
        try (ResponseBody body = response.body()) {
            return body == null ? "无响应体" : body.string();
        } catch (IOException e) {
            return "响应体读取失败";
        }
    }

    private static ObjectNode wrapBool(ObjectNode bool) {
        ObjectNode root = MAPPER.createObjectNode();
        root.set("bool", bool);
        return root;
    }

    private static ObjectNode term(String field, String value) {
        ObjectNode term = MAPPER.createObjectNode();
        term.putObject("term").put(field, value);
        return term;
    }

    @Override
    public void close() {
        // 共享静态 HTTP 客户端，无需关闭
    }
}
