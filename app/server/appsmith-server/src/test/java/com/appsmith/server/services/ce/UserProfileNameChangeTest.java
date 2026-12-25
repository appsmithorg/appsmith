package com.appsmith.server.services.ce;

import com.appsmith.server.domains.LoginSource;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.UserUpdateDTO;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

/**
 * What a change of the name on the profile page keeps: the sign-in method of the account, its activation state and a
 * password reset that is in progress stay as they were.
 */
@SpringBootTest
class UserProfileNameChangeTest {

    private static final String NEW_NAME = "Renamed Account";

    @Autowired
    private UserService userService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ReactiveMongoTemplate mongoTemplate;

    private final String email = "name-change-" + UUID.randomUUID() + "@example.com";

    private String accountId;

    @AfterEach
    void tearDown() {
        StepVerifier.create(
                        mongoTemplate.remove(Query.query(Criteria.where("_id").is(accountId)), User.class))
                .assertNext(removed -> assertThat(removed.getDeletedCount()).isEqualTo(1))
                .verifyComplete();
    }

    @Test
    void should_keepTheOtherFieldsOfTheAccount_when_aUserChangesTheirOwnName() {
        // Given
        User account = accountThatSignsInThroughSsoAndIsNotActivated();
        UserUpdateDTO nameChange = new UserUpdateDTO();
        nameChange.setName(NEW_NAME);

        // When
        StepVerifier.create(userService
                        .updateCurrentUser(nameChange, null)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                                new UsernamePasswordAuthenticationToken(account, null, List.of()))))
                .expectNextCount(1)
                .verifyComplete();

        // Then
        StepVerifier.create(userRepository.findById(accountId))
                .assertNext(stored -> assertSoftly(softly -> {
                    softly.assertThat(stored.getName()).isEqualTo(NEW_NAME);
                    softly.assertThat(stored.getEmail()).isEqualTo(email);
                    softly.assertThat(stored.getSource()).isEqualTo(LoginSource.OIDC);
                    softly.assertThat(stored.getIsEnabled()).isFalse();
                    softly.assertThat(stored.getPasswordResetInitiated()).isTrue();
                }))
                .verifyComplete();
    }

    private User accountThatSignsInThroughSsoAndIsNotActivated() {
        User user = new User();
        user.setEmail(email);
        StepVerifier.create(userService.userCreate(user, false))
                .expectNextCount(1)
                .verifyComplete();
        StepVerifier.create(mongoTemplate.updateFirst(
                        Query.query(Criteria.where("email").is(email)),
                        new Update()
                                .set("source", LoginSource.OIDC)
                                .set("isEnabled", false)
                                .set("passwordResetInitiated", true),
                        User.class))
                .expectNextCount(1)
                .verifyComplete();
        AtomicReference<User> stored = new AtomicReference<>();
        StepVerifier.create(userRepository.findByEmail(email))
                .assertNext(found -> {
                    assertThat(found.getSource()).isEqualTo(LoginSource.OIDC);
                    assertThat(found.getIsEnabled()).isFalse();
                    assertThat(found.getPasswordResetInitiated()).isTrue();
                    stored.set(found);
                })
                .verifyComplete();
        accountId = stored.get().getId();
        return stored.get();
    }
}
