package com.appsmith.server.services.ce;

import com.appsmith.server.acl.AclPermission;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.PasswordResetLink;
import com.appsmith.server.dtos.ResendEmailVerificationDTO;
import com.appsmith.server.dtos.ResetUserPasswordDTO;
import com.appsmith.server.dtos.UserProfileDTO;
import com.appsmith.server.dtos.UserSignupDTO;
import com.appsmith.server.dtos.UserUpdateDTO;
import com.appsmith.server.services.CrudService;
import org.springframework.data.mongodb.core.query.UpdateDefinition;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Set;

public interface UserServiceCE extends CrudService<User, String> {

    Mono<User> findByEmail(String email);

    Mono<User> findByEmailAndOrganizationId(String email, String organizationId);

    Mono<Boolean> forgotPasswordTokenGenerate(ResetUserPasswordDTO resetUserPasswordDTO);

    /**
     * Issues a reset token for the account and returns the link, without sending an email. The caller checks that
     * the administrator may do this and that the account is eligible.
     *
     * @param issuedBy who generates the link: the user id of an instance administrator, or the marker of the
     *                 emergency command.
     */
    Mono<PasswordResetLink> createPasswordResetLink(User user, String baseUrl, String issuedBy);

    /**
     * Issues a reset token that lets an instance administrator who signs in with single sign-on set a local
     * password, and returns the link. No email is sent. Only the emergency account recovery route may call this.
     * The caller checks that the account is an enabled instance administrator. The account is checked again when
     * the link is used. The issuer of the token is always the emergency command, and a token of this type with
     * another issuer is refused when it is used.
     */
    Mono<PasswordResetLink> createSsoLocalPasswordLink(User user, String baseUrl);

    Mono<Boolean> verifyPasswordResetToken(String token);

    Mono<Boolean> resetPasswordAfterForgotPassword(String token, User user);

    Mono<UserSignupDTO> createUser(User user);

    Mono<User> userCreate(User user, boolean isAdminUser);

    Mono<Integer> updateWithoutPermission(String id, UpdateDefinition updateObj);

    Mono<User> updateCurrentUser(UserUpdateDTO updates, ServerWebExchange exchange);

    /**
     * Reactor context key. {@code UserSignupCEImpl} sets it to true while the setup page creates the first account of an
     * instance. Signup can be off by then, and that account must still be created.
     */
    String FIRST_ACCOUNT_SETUP_CONTEXT_KEY = "firstAccountSetup";

    Mono<Boolean> isUsersEmpty();

    Mono<Boolean> claimSuperUserCreationSlot();

    Mono<Void> releaseSuperUserCreationSlot();

    Mono<UserProfileDTO> buildUserProfileDTO(User user);

    Flux<User> getAllByEmails(Set<String> emails, AclPermission permission);

    Mono<User> signupIfAllowed(User user);

    Mono<User> updateWithoutPermission(String id, User update);

    Mono<Boolean> resendEmailVerification(ResendEmailVerificationDTO resendEmailVerificationDTO, String redirectUrl);

    Mono<Void> verifyEmailVerificationToken(ServerWebExchange exchange);
}
