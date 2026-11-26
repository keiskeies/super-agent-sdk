package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

final class InMemoryEmbedCredentialStore implements EmbedCredentialStore {
    private final Map<String, EmbedCredential> credentials = new ConcurrentHashMap<>();

    @Override
    public void save(EmbedCredential credential) {
        credentials.put(credential.tokenHash(), credential);
    }

    @Override
    public Optional<EmbedCredential> consumeExchangeToken(String tokenHash) {
        EmbedCredential credential = credentials.remove(tokenHash);
        return usable(credential, EmbedCredential.Kind.EXCHANGE);
    }

    @Override
    public Optional<EmbedCredential> findAccessToken(String tokenHash) {
        EmbedCredential credential = credentials.get(tokenHash);
        if (usable(credential, EmbedCredential.Kind.ACCESS).isEmpty()) credentials.remove(tokenHash, credential);
        return usable(credential, EmbedCredential.Kind.ACCESS);
    }

    @Override
    public void deleteExpired() {
        Instant now = Instant.now();
        credentials.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
    }

    private Optional<EmbedCredential> usable(EmbedCredential credential, EmbedCredential.Kind kind) {
        return credential != null && credential.kind() == kind && credential.expiresAt().isAfter(Instant.now())
                ? Optional.of(credential) : Optional.empty();
    }
}
