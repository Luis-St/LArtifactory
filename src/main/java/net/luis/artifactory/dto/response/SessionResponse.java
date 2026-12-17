package net.luis.artifactory.dto.response;

import net.luis.artifactory.auth.UserService;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A created session, the token is sent as {@code Authorization: Bearer <token>}.<br>
 *
 * @param token The session token, null for a request of the web ui, which gets the session as an {@code HttpOnly} cookie that no script can read
 */
public record SessionResponse(
	@NonNull String username,
	@Nullable String token,
	@NonNull Instant expiresAt
) {
	
	@NonNull
	public static SessionResponse of(UserService.@NonNull CreatedSession session) {
		return new SessionResponse(session.session().username(), session.secret(), session.session().expiresAt());
	}
	
	/**
	 * The response for the web ui, the token is only in the cookie.<br>
	 */
	@NonNull
	public static SessionResponse withoutToken(UserService.@NonNull CreatedSession session) {
		return new SessionResponse(session.session().username(), null, session.session().expiresAt());
	}
}
