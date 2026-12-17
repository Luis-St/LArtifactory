package net.luis.artifactory.auth;

import io.javalin.http.Context;
import net.luis.artifactory.config.ServerConfig;
import net.luis.artifactory.http.Requests;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;

/**
 * The cookie that carries the session of the web ui.<br>
 * <p>
 *     The cookie is {@code HttpOnly}, so no script of the page can read the session, not even one injected through a cross site scripting flaw.
 *     It is {@code SameSite=Strict}, and a request is only authenticated by it if it carries {@code X-Requested-With: XMLHttpRequest},
 *     a header another site can not send without a cors preflight, which the server never allows, so a forged request of another site is anonymous (CSRF).
 *     Clients other than the web ui keep sending the session as {@code Authorization: Bearer <token>}, the cookie is only set for requests of the web ui.
 * </p>
 */
public final class SessionCookie {

	public static final String NAME = "las_session";
	private static final String UI_HEADER = "X-Requested-With";
	private static final String UI_HEADER_VALUE = "XMLHttpRequest";

	private SessionCookie() {}

	/**
	 * Whether the request comes from the web ui, which sends {@code X-Requested-With: XMLHttpRequest} with every request.<br>
	 */
	public static boolean fromUi(@NonNull Context ctx) {
		return UI_HEADER_VALUE.equals(ctx.header(UI_HEADER));
	}

	/**
	 * Returns the session secret of the cookie, null without a cookie or if the request does not come from the web ui.<br>
	 */
	@Nullable
	public static String read(@NonNull Context ctx) {
		if (!fromUi(ctx)) {
			return null;
		}
		String value = ctx.cookie(NAME);
		return value != null && value.startsWith(UserService.SESSION_PREFIX) ? value : null;
	}

	/**
	 * Sets the cookie of a new session.<br>
	 *
	 * @param persistent Whether the cookie outlives the browser session ("remember me"), it then expires with the session
	 */
	public static void set(@NonNull Context ctx, @NonNull ServerConfig config, @NonNull String secret, @NonNull Instant expiresAt, boolean persistent) {
		long maxAge = persistent ? Math.max(0, Duration.between(Instant.now(), expiresAt).toSeconds()) : -1;
		ctx.res().addHeader("Set-Cookie", format(ctx, config, secret, maxAge));
	}

	/**
	 * Removes the cookie from the browser.<br>
	 */
	public static void clear(@NonNull Context ctx, @NonNull ServerConfig config) {
		ctx.res().addHeader("Set-Cookie", format(ctx, config, "", 0));
	}

	@NonNull
	private static String format(@NonNull Context ctx, @NonNull ServerConfig config, @NonNull String value, long maxAge) {
		StringBuilder cookie = new StringBuilder(NAME).append('=').append(value).append("; Path=/; HttpOnly; SameSite=Strict");
		if (maxAge >= 0) {
			cookie.append("; Max-Age=").append(maxAge);
		}
		// Browsers refuse a secure cookie over plain http, it is only marked secure if the server is reached over https
		if (Requests.baseUrl(ctx, config).regionMatches(true, 0, "https:", 0, 6)) {
			cookie.append("; Secure");
		}
		return cookie.toString();
	}
}
