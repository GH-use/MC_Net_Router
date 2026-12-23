package dev.mcnr.mixin;

/**
 * 可选 HTTP 客户端 Mixin 清单说明：
 * 具体实现为 {@link OkHttpClientMixin} 与 {@link ApacheHttpClientMixin}，
 * 仅当运行环境存在对应客户端类时由 {@link McnrMixinPlugin} 动态启用。
 */
public final class OptionalHttpClientMixins {

    /** OkHttp 客户端目标类名。 */
    public static final String OKHTTP_TARGET_CLASS = "okhttp3.OkHttpClient";
    /** Apache HttpClient 构建器目标类名。 */
    public static final String APACHE_HTTP_TARGET_CLASS = "org.apache.http.impl.client.HttpClientBuilder";

    private OptionalHttpClientMixins() {
    }
}
