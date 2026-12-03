package dev.triedge.common.etcd;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

class EtcdClientRetryTest {

    private final RestClient.Builder builder = RestClient.builder().baseUrl("http://etcd:2379");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final EtcdClient etcd = new EtcdClient(builder.build());

    @Test
    void aReadIsRetriedOnceAfterABrokenConnection() {
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/range"))
                .andRespond(withException(new IOException("connection reset")));
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/range"))
                .andRespond(withSuccess("{\"kvs\":[{\"key\":\"L2E=\",\"value\":\"MQ==\"}]}", MediaType.APPLICATION_JSON));

        assertThat(etcd.get("/a")).contains("1");
        server.verify();
    }

    @Test
    void aConditionalWriteThatLandedBeforeTheConnectionBrokeStillCountsAsWon() {
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/txn"))
                .andRespond(withException(new IOException("connection reset")));
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/txn"))
                .andRespond(withSuccess("{\"succeeded\":false}", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/range"))
                .andRespond(withSuccess("{\"kvs\":[{\"key\":\"L2E=\",\"value\":\"MQ==\"}]}", MediaType.APPLICATION_JSON));

        assertThat(etcd.putIfAbsent("/a", "1")).isTrue();
        server.verify();
    }

    @Test
    void aConditionalWriteLostToSomeoneElseIsStillLost() {
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/txn"))
                .andRespond(withException(new IOException("connection reset")));
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/txn"))
                .andRespond(withSuccess("{\"succeeded\":false}", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/range"))
                .andRespond(withSuccess("{\"kvs\":[{\"key\":\"L2E=\",\"value\":\"Mg==\"}]}", MediaType.APPLICATION_JSON));

        assertThat(etcd.putIfAbsent("/a", "1")).isFalse();
        server.verify();
    }

    @Test
    void aReadFromTheLocalMemberDoesNotWaitForTheLeader() {
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/range"))
                .andExpect(jsonPath("$.serializable").value(true))
                .andRespond(withSuccess("{\"kvs\":[{\"key\":\"L2E=\",\"value\":\"MQ==\"}]}", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/range"))
                .andExpect(jsonPath("$.serializable").doesNotExist())
                .andRespond(withSuccess("{\"kvs\":[{\"key\":\"L2E=\",\"value\":\"MQ==\"}]}", MediaType.APPLICATION_JSON));

        assertThat(etcd.getFromLocalMember("/a")).contains("1");
        assertThat(etcd.get("/a")).contains("1");
        server.verify();
    }

    @Test
    void aSecondBrokenConnectionIsReported() {
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/range"))
                .andRespond(withException(new IOException("connection reset")));
        server.expect(once(), requestTo("http://etcd:2379/v3/kv/range"))
                .andRespond(withException(new IOException("connection reset")));

        assertThatThrownBy(() -> etcd.get("/a")).isInstanceOf(ResourceAccessException.class);
        server.verify();
    }
}
