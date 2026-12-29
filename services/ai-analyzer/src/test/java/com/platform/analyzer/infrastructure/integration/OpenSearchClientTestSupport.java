package com.platform.analyzer.infrastructure.integration;

import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.ssl.SSLContextBuilder;
import org.opensearch.spring.boot.autoconfigure.OpenSearchRestClientAutoConfiguration;
import org.opensearch.spring.boot.autoconfigure.OpenSearchRestHighLevelClientAutoConfiguration;
import org.opensearch.spring.boot.autoconfigure.RestClientBuilderCustomizer;
import org.opensearch.spring.boot.autoconfigure.data.OpenSearchDataAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.annotation.Id;
import org.springframework.data.elasticsearch.annotations.Document;
import org.springframework.data.elasticsearch.annotations.Field;
import org.springframework.data.elasticsearch.annotations.FieldType;
import org.springframework.data.elasticsearch.core.query.IndexQuery;
import org.springframework.data.elasticsearch.core.query.IndexQueryBuilder;
import org.springframework.data.elasticsearch.core.query.SeqNoPrimaryTerm;

/** Builds the service's real OpenSearch client stack (auto-configuration + {@code OpenSearchRestTemplate}). */
public final class OpenSearchClientTestSupport {

    private OpenSearchClientTestSupport() {
    }

    @Document(indexName = "characterization-idx")
    public static class Probe {
        @Id
        public String id;
        @Field(type = FieldType.Keyword)
        public String status;
        public SeqNoPrimaryTerm seqNoPrimaryTerm;

        public Probe() {
        }

        public Probe(String id, String status) {
            this.id = id;
            this.status = status;
        }
    }

    public static IndexQuery createQuery(String id) {
        return new IndexQueryBuilder().withId(id).withObject(new Probe(id, "PENDING"))
                .withOpType(IndexQuery.OpType.CREATE).build();
    }

    /** Same auto-configuration the service uses (RestClient + RestHighLevelClient + data template). */
    public static ApplicationContextRunner runner(String uri, String username, String password, boolean trustAllCertificates) {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        JacksonAutoConfiguration.class,
                        OpenSearchRestClientAutoConfiguration.class,
                        OpenSearchRestHighLevelClientAutoConfiguration.class,
                        OpenSearchDataAutoConfiguration.class))
                .withPropertyValues("opensearch.uris=" + uri);
        if (username != null) {
            runner = runner.withPropertyValues("opensearch.username=" + username, "opensearch.password=" + password);
        }
        if (trustAllCertificates) {
            runner = runner.withBean(RestClientBuilderCustomizer.class, () -> new RestClientBuilderCustomizer() {
                @Override
                public void customize(org.opensearch.client.RestClientBuilder builder) {
                }

                @Override
                public void customize(org.apache.http.impl.nio.client.HttpAsyncClientBuilder builder) {
                    try {
                        builder.setSSLContext(SSLContextBuilder.create()
                                .loadTrustMaterial(null, (chain, authType) -> true).build());
                        builder.setSSLHostnameVerifier(NoopHostnameVerifier.INSTANCE);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
        }
        return runner;
    }
}
