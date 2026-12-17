package mx.quest.runway.api.job;

import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the admin API's jobs: the record store, the log capture and the scheduler. */
@Configuration(proxyBeanMethods = false)
public class ApiJobConfig {

    @Bean
    public ApiJobStore apiJobStore(StorageLayout layout, YamlStore yaml) {
        return new ApiJobStore(layout, yaml);
    }

    @Bean
    public JobLogCapture jobLogCapture() {
        return new JobLogCapture();
    }

    @Bean
    public ApiJobScheduler apiJobScheduler(ApiJobStore store, JobLogCapture capture,
                                           org.springframework.beans.factory.ObjectProvider<
                                                   mx.quest.runway.api.token.ApiTokenVerifier> verifier) {
        ApiJobScheduler scheduler = new ApiJobScheduler(store, capture);
        scheduler.setAdmission(tokenId -> verifier.getObject().recheck(tokenId));
        return scheduler;
    }
}
