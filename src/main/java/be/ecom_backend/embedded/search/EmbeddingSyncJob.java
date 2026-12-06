package be.ecom_backend.embedded.search;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "search.sync.enabled", havingValue = "true", matchIfMissing = true)
public class EmbeddingSyncJob {
    private final EmbeddingSyncService sync;

    @Scheduled(fixedDelayString = "${search.sync.delay-ms:300000}")
    public void run() {
        long last = 0;
        while ((last = sync.embedNextBatch(last, 32)) != -1) { }
    }
}