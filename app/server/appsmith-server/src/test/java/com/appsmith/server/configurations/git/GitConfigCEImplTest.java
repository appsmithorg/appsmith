package com.appsmith.server.configurations.git;

import com.appsmith.server.domains.Organization;
import com.appsmith.server.domains.OrganizationConfiguration;
import com.appsmith.server.services.OrganizationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GitConfigCEImplTest {

    @Mock
    private OrganizationService organizationService;

    @Test
    void should_returnFalse_when_atomicPushFlagIsUnset() {
        // Given
        Organization organization = new Organization();
        OrganizationConfiguration configuration = new OrganizationConfiguration();
        configuration.setIsAtomicPushAllowed(null);
        organization.setOrganizationConfiguration(configuration);
        when(organizationService.getOrganizationConfiguration()).thenReturn(Mono.just(organization));
        GitConfigCEImpl gitConfig = new GitConfigCEImpl(organizationService);

        // When
        Mono<Boolean> result = gitConfig.getIsAtomicPushAllowed();

        // Then
        StepVerifier.create(result).expectNext(false).verifyComplete();
    }
}
