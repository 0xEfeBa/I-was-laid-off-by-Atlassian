package dev.triedge.sidecar.directory;

import static org.assertj.core.api.Assertions.assertThat;

import dev.triedge.common.db.ClusterDataSources;
import dev.triedge.common.testing.TestDatabase;
import dev.triedge.sidecar.auth.PatValidator;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class PrimaryPatLookupIT {

    private final JdbcClient jdbc = JdbcClient.create(TestDatabase.dataSource());
    private final PrimaryPatLookup lookup = PrimaryPatLookup.of(
            new ClusterDataSources(Map.of("eu", TestDatabase.connection(2))), Duration.ofSeconds(5), 4,
            Duration.ofSeconds(5), Clock.systemUTC());

    @AfterEach
    void close() {
        lookup.close();
    }

    @Test
    void findsATokenAndItsOwnerStraightFromTheDatabase() {
        UUID userId = createUser();
        String token = "tep_" + UUID.randomUUID();
        UUID tokenId = createPat(userId, token);

        assertThat(lookup.find(PatValidator.hash(token))).hasValueSatisfying(found -> {
            assertThat(found.pat().id()).isEqualTo(tokenId);
            assertThat(found.pat().userId()).isEqualTo(userId);
            assertThat(found.pat().scopes()).containsExactly("edge:read", "edge:write");
            assertThat(found.user().homeRegion()).isEqualTo("eu");
            assertThat(found.user().banned()).isFalse();
        });
    }

    @Test
    void aRevokedTokenIsNotFound() {
        String token = "tep_" + UUID.randomUUID();
        UUID tokenId = createPat(createUser(), token);
        jdbc.sql("UPDATE identity.personal_access_tokens SET revoked_at = now() WHERE id = :id")
                .param("id", tokenId)
                .update();

        assertThat(lookup.find(PatValidator.hash(token))).isEmpty();
    }

    @Test
    void aBannedOwnerIsReported() {
        UUID userId = createUser();
        String token = "tep_" + UUID.randomUUID();
        createPat(userId, token);
        jdbc.sql("UPDATE identity.users SET banned_at = now() WHERE id = :id").param("id", userId).update();

        assertThat(lookup.find(PatValidator.hash(token)))
                .hasValueSatisfying(found -> assertThat(found.user().banned()).isTrue());
    }

    private UUID createUser() {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO identity.users (id, username, email, password_hash, home_region)
                VALUES (:id, :username, :email, 'x', 'eu')
                """)
                .param("id", id)
                .param("username", "lookup-" + id.toString().substring(0, 8))
                .param("email", id + "@example.com")
                .update();
        return id;
    }

    private UUID createPat(UUID userId, String token) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO identity.personal_access_tokens (id, user_id, name, token_hash, scopes)
                VALUES (:id, :userId, :name, decode(:hash, 'hex'), ARRAY['edge:read', 'edge:write'])
                """)
                .param("id", id)
                .param("userId", userId)
                .param("name", "lookup-" + id)
                .param("hash", PatValidator.hash(token))
                .update();
        return id;
    }
}
