package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

interface EmbedCredentialStore {
    void save(EmbedCredential credential);

    Optional<EmbedCredential> consumeExchangeToken(String tokenHash);

    Optional<EmbedCredential> findAccessToken(String tokenHash);

    void deleteExpired();

    record EmbedCredential(String tokenHash, Kind kind, Actor actor, String parentOrigin,
                           String entryAgent, Map<String, Object> context, String sessionId, Instant expiresAt) {
        enum Kind { EXCHANGE, ACCESS }
    }
}
