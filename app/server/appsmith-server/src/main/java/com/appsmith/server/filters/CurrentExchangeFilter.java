package com.appsmith.server.filters;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.reactive.ServerWebExchangeContextFilter;

/**
 * Puts the exchange of the request in the Reactor context, where {@link #getExchange} reads it. It runs before the
 * security filter chain, so code that a sign-in calls without the exchange, such as {@code SsoIdentityLinkService},
 * can name the session of the request in progress.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CurrentExchangeFilter extends ServerWebExchangeContextFilter {}
