package cn.aqcraft.iusse.net;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 各通道共用的极简 HTTP 客户端。
 * <p>
 * 只用 JDK 自带的 {@link HttpURLConnection}，不引入任何第三方 HTTP 库。
 */
public final class Http {

    private static final Charset UTF_8 = Charset.forName("UTF-8");

    private Http() {
    }

    /** HTTP 响应。 */
    public static final class Response {

        private final int code;
        private final String body;
        private final String rateRemaining;
        private final Map<String, String> headers;

        Response(int code, String body, String rateRemaining, Map<String, String> headers) {
            this.code = code;
            this.body = body;
            this.rateRemaining = rateRemaining;
            this.headers = headers;
        }

        public int getCode() {
            return code;
        }

        public String getBody() {
            return body;
        }

        /** GitHub 的 X-RateLimit-Remaining，没有则为 "未知"。 */
        public String getRateRemaining() {
            return rateRemaining;
        }

        public String getHeader(String name) {
            return headers.get(name.toLowerCase());
        }

        public boolean isSuccess() {
            return code >= 200 && code < 300;
        }
    }

    /** 发起 GET 请求。 */
    public static Response get(String url, Map<String, String> headers, int timeoutMillis, Proxy proxy)
            throws IOException {
        return request("GET", url, headers, null, timeoutMillis, proxy);
    }

    /** 发起 POST 请求，body 为 JSON 字符串。 */
    public static Response postJson(String url, Map<String, String> headers, String json,
                                    int timeoutMillis, Proxy proxy) throws IOException {
        return request("POST", url, headers, json, timeoutMillis, proxy);
    }

    /**
     * 发起 PATCH 请求（用于关闭 Issue 这类「局部修改」）。
     * <p>
     * {@link HttpURLConnection#setRequestMethod(String)} 不认 PATCH。Java 11+ 通过反射调用
     * 标准库 java.net.http（核心模块按 Java 8 编译，不能直接引用）；Java 8 回退为
     * POST + {@code X-HTTP-Method-Override: PATCH}。
     */
    public static Response patchJson(String url, Map<String, String> headers, String json,
                                     int timeoutMillis, Proxy proxy) throws IOException {
        Class<?> clientClass;
        try {
            clientClass = Class.forName("java.net.http.HttpClient");
        } catch (ClassNotFoundException e) {
            Map<String, String> merged = new LinkedHashMap<String, String>();
            if (headers != null) {
                merged.putAll(headers);
            }
            merged.put("X-HTTP-Method-Override", "PATCH");
            return request("POST", url, merged, json, timeoutMillis, proxy);
        }
        try {
            return patchViaHttpClient(clientClass, url, headers, json, timeoutMillis, proxy);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                throw new IOException("请求被中断", cause);
            }
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException(String.valueOf(cause), cause);
        } catch (ReflectiveOperationException e) {
            throw new IOException("PATCH 请求失败：" + e, e);
        }
    }

    private static Response patchViaHttpClient(Class<?> clientClass, String url, Map<String, String> headers,
                                               String json, int timeoutMillis, Proxy proxy)
            throws ReflectiveOperationException {
        ClassLoader loader = clientClass.getClassLoader();
        Class<?> builderClass = Class.forName("java.net.http.HttpClient$Builder", true, loader);
        Class<?> redirectClass = Class.forName("java.net.http.HttpClient$Redirect", true, loader);
        Class<?> requestClass = Class.forName("java.net.http.HttpRequest", true, loader);
        Class<?> requestBuilderClass = Class.forName("java.net.http.HttpRequest$Builder", true, loader);
        Class<?> publisherClass = Class.forName("java.net.http.HttpRequest$BodyPublisher", true, loader);
        Class<?> publishersClass = Class.forName("java.net.http.HttpRequest$BodyPublishers", true, loader);
        Class<?> handlerClass = Class.forName("java.net.http.HttpResponse$BodyHandler", true, loader);
        Class<?> handlersClass = Class.forName("java.net.http.HttpResponse$BodyHandlers", true, loader);
        Class<?> responseClass = Class.forName("java.net.http.HttpResponse", true, loader);
        Class<?> headersClass = Class.forName("java.net.http.HttpHeaders", true, loader);
        Class<?> durationClass = Class.forName("java.time.Duration");

        Object timeout = durationClass.getMethod("ofMillis", long.class)
                .invoke(null, (long) Math.max(1000, timeoutMillis));

        Object builder = clientClass.getMethod("newBuilder").invoke(null);
        builderClass.getMethod("connectTimeout", durationClass).invoke(builder, timeout);
        Object normal = redirectClass.getMethod("valueOf", String.class).invoke(null, "NORMAL");
        builderClass.getMethod("followRedirects", redirectClass).invoke(builder, normal);
        if (proxy != null && proxy.address() instanceof java.net.InetSocketAddress) {
            Object selector = java.net.ProxySelector.class.getMethod("of", java.net.InetSocketAddress.class)
                    .invoke(null, proxy.address());
            builderClass.getMethod("proxy", java.net.ProxySelector.class).invoke(builder, selector);
        }
        Object client = builderClass.getMethod("build").invoke(builder);

        Object request = requestClass.getMethod("newBuilder", java.net.URI.class)
                .invoke(null, java.net.URI.create(url));
        requestBuilderClass.getMethod("timeout", durationClass).invoke(request, timeout);
        Object body = publishersClass.getMethod("ofString", String.class, Charset.class)
                .invoke(null, json, UTF_8);
        requestBuilderClass.getMethod("method", String.class, publisherClass).invoke(request, "PATCH", body);
        if (headers != null) {
            java.lang.reflect.Method header = requestBuilderClass.getMethod("header", String.class, String.class);
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    header.invoke(request, entry.getKey(), entry.getValue());
                }
            }
        }
        Object built = requestBuilderClass.getMethod("build").invoke(request);
        Object handler = handlersClass.getMethod("ofString", Charset.class).invoke(null, UTF_8);
        Object response = clientClass.getMethod("send", requestClass, handlerClass).invoke(client, built, handler);

        int status = (Integer) responseClass.getMethod("statusCode").invoke(response);
        String text = (String) responseClass.getMethod("body").invoke(response);
        Object rawHeaders = responseClass.getMethod("headers").invoke(response);
        @SuppressWarnings("unchecked")
        Map<String, java.util.List<String>> map =
                (Map<String, java.util.List<String>>) headersClass.getMethod("map").invoke(rawHeaders);

        Map<String, String> responseHeaders = new LinkedHashMap<String, String>();
        for (Map.Entry<String, java.util.List<String>> entry : map.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null && !entry.getValue().isEmpty()) {
                responseHeaders.put(entry.getKey().toLowerCase(), entry.getValue().get(0));
            }
        }
        String remaining = responseHeaders.get("x-ratelimit-remaining");
        return new Response(status, text, remaining == null ? "未知" : remaining, responseHeaders);
    }

    /**
     * 发起请求。
     *
     * @param jsonBody 非空时以 UTF-8 作为请求体发出，并自动补上 JSON 的 Content-Type
     */
    public static Response request(String method, String url, Map<String, String> headers, String jsonBody,
                                   int timeoutMillis, Proxy proxy) throws IOException {
        URL target = new URL(url);
        HttpURLConnection connection = (HttpURLConnection)
                (proxy == null ? target.openConnection() : target.openConnection(proxy));
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(timeoutMillis);
            connection.setReadTimeout(timeoutMillis);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("Accept", "application/json");

            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        connection.setRequestProperty(entry.getKey(), entry.getValue());
                    }
                }
            }

            if (jsonBody != null) {
                byte[] bytes = jsonBody.getBytes(UTF_8);
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(bytes.length);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                OutputStream out = connection.getOutputStream();
                try {
                    out.write(bytes);
                    out.flush();
                } finally {
                    close(out);
                }
            }

            int code = connection.getResponseCode();
            InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String body = readAll(stream);

            Map<String, String> responseHeaders = new LinkedHashMap<String, String>();
            for (Map.Entry<String, java.util.List<String>> entry : connection.getHeaderFields().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null && !entry.getValue().isEmpty()) {
                    responseHeaders.put(entry.getKey().toLowerCase(), entry.getValue().get(0));
                }
            }
            String remaining = responseHeaders.get("x-ratelimit-remaining");
            return new Response(code, body, remaining == null ? "未知" : remaining, responseHeaders);
        } finally {
            connection.disconnect();
        }
    }

    /** 把输入流按 UTF-8 读完，流为 null 时返回空串。 */
    public static String readAll(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        BufferedReader reader = new BufferedReader(new InputStreamReader(stream, UTF_8));
        try {
            char[] buffer = new char[2048];
            int read;
            while ((read = reader.read(buffer)) != -1) {
                builder.append(buffer, 0, read);
            }
        } finally {
            close(reader);
        }
        return builder.toString();
    }

    /** 静默关闭。 */
    public static void close(java.io.Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
                // 忽略关闭异常
            }
        }
    }

    /** 把异常翻译成可操作的提示。 */
    public static String describe(IOException e) {
        if (e instanceof java.net.UnknownHostException) {
            return "无法解析目标主机，请检查服务器 DNS 或网络";
        }
        if (e instanceof java.net.SocketTimeoutException) {
            return "连接超时，可在 config.yml 中启用代理后重试";
        }
        if (e instanceof javax.net.ssl.SSLException) {
            return "TLS 握手失败（常见于国内网络直连境外服务），请在 config.yml 中启用代理";
        }
        String message = e.getMessage();
        return "网络异常：" + (message == null ? e.getClass().getSimpleName() : message);
    }
}
