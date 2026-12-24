package com.appsmith.server.services.ce;

import com.appsmith.server.domains.SsoIdentityLink.LinkedVia;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.SsoSignIn;
import reactor.core.publisher.Mono;

import java.util.function.Function;
import java.util.function.Supplier;

public interface SsoIdentityLinkServiceCE {

    /**
     * The account an SSO sign-in reaches. A provider user who is linked reaches the linked account. Otherwise the
     * sign-in creates an account when none has its email, or links the account that has it when the email is trusted,
     * and fails with {@code SSO_ACCOUNT_LINK_REFUSED} when it is not.
     *
     * @param signIn what the sign-in says about its user
     * @param admit  whether an existing account may sign in, such as a seat check; runs before a link is written
     * @param create creates the account when no account has the email, under the sign-up rules
     */
    Mono<User> findOrCreateUser(SsoSignIn signIn, Function<User, Mono<User>> admit, Supplier<Mono<User>> create);

    /**
     * The account the sign-in's provider user is linked to; empty when there is no link, or when it names an account
     * that no longer exists, whose link is then deleted. For a sign-in that decides the account itself, such as native
     * SAML.
     */
    Mono<User> findLinkedAccount(SsoSignIn signIn);

    /**
     * Why a sign-in with no link may link the account that has its email; empty when it may not. The rules of
     * {@link #findOrCreateUser} for an existing account.
     */
    Mono<LinkedVia> trustToLink(SsoSignIn signIn, User account);

    /**
     * Links the sign-in's provider user to the account. For an account that existed before the sign-in, also does what
     * {@link #findOrCreateUser} does after it links one: the password of an account whose email was never verified is
     * removed, and the link is recorded for the audit log.
     *
     * @param existingAccount whether the account existed before this sign-in
     */
    Mono<User> link(SsoSignIn signIn, User account, LinkedVia linkedVia, boolean existingAccount);
}
