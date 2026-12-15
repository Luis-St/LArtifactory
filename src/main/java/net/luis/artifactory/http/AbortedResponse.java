package net.luis.artifactory.http;

import io.javalin.http.Context;
import org.eclipse.jetty.ee10.servlet.ServletContextRequest;
import org.eclipse.jetty.io.EofException;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Ends a response whose body was already sent in part, the client has to see a failed transfer and never a complete one.<br>
 * <p>
 *     Once the status and the headers are sent, an error can not be answered any more. Ending the body normally is no option either:
 *     a response without {@code Content-Length} (chunked or HTTP/2) would then look complete to the client, with a truncated or unchecked body.
 *     The connection (or the HTTP/2 stream) is therefore aborted through Jetty, and no body is appended.
 *     A handler throws this exception after {@link #abort(Context, Throwable)}, its exception handler only logs it and writes nothing.
 * </p>
 */
public final class AbortedResponse extends RuntimeException {

	private static final Logger LOGGER = LoggerFactory.getLogger(AbortedResponse.class);

	private AbortedResponse(@NonNull String message) {
		super(message, null, false, false);
	}

	/**
	 * Fails a response: an error if nothing reached the client yet, otherwise the response is aborted.<br>
	 *
	 * @param status The status of the error if the response is not committed
	 * @return The exception to throw, an {@link HttpError} with the status or an {@link AbortedResponse}
	 */
	@NonNull
	public static RuntimeException fail(@NonNull Context ctx, int status, @NonNull String message) {
		if (!ctx.res().isCommitted()) {
			ctx.res().reset();
			return HttpError.of(status, message);
		}
		abort(ctx, new IOException(message));
		return new AbortedResponse(message);
	}

	/**
	 * Aborts the response through Jetty: an HTTP/1 connection is closed without the end of the body, an HTTP/2 stream is reset.<br>
	 * Everything written to the response afterwards is discarded.<br>
	 */
	public static void abort(@NonNull Context ctx, @NonNull Throwable cause) {
		ServletContextRequest request = ServletContextRequest.getServletContextRequest(ctx.req());
		if (request == null) {
			throw new IllegalStateException("The request is not served by Jetty, its response can not be aborted", cause);
		}
		if (request.getConnectionMetaData().getHttpVersion().getVersion() < 20) {
			// Jetty would abort an HTTP/1 response by closing its connection once the handler returned, while Javalin still expects a regular request state,
			// closing the connection right away ends the body without its last chunk as well
			request.getConnectionMetaData().getConnection().getEndPoint().close(cause);
		} else {
			// An HTTP/2 or HTTP/3 connection carries other requests, only the stream of this one is reset
			request.getServletChannel().abort(cause);
		}
	}

	/**
	 * Wraps the body of a response set as {@link Context#result(InputStream)}, a body that fails while it is sent aborts the response.<br>
	 * Javalin would otherwise log the failure and end the body normally.
	 * The failure is logged and rethrown as the {@link EofException} of a client that went away, which Javalin logs at debug level only.<br>
	 */
	@NonNull
	public static InputStream guard(@NonNull Context ctx, @NonNull InputStream body) {
		return new FilterInputStream(body) {

			@Override
			public int read() throws IOException {
				try {
					return super.read();
				} catch (IOException e) {
					throw this.aborted(e);
				}
			}

			@Override
			public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
				try {
					return super.read(buffer, offset, length);
				} catch (IOException e) {
					throw this.aborted(e);
				}
			}

			@NonNull
			private IOException aborted(@NonNull IOException failure) {
				LOGGER.warn("Aborted the response of {} {}: {}", ctx.method(), Requests.sanitizePath(ctx.path()), failure.getMessage());
				abort(ctx, failure);
				EofException eof = new EofException(failure.getMessage());
				eof.initCause(failure);
				return eof;
			}
		};
	}
}
