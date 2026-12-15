package net.luis.artifactory.repository;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.net.*;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.Arrays;
import java.util.stream.Stream;

/**
 * Resolves the hosts the {@link UpstreamPolicy} checked to the addresses it checked, every other host with the resolver of the JVM.<br>
 * <p>
 *     The policy resolves a host before the request and the http client resolves it again for the connection.
 *     A host whose DNS answers with a public address for the check and with an internal one for the connection (DNS rebinding)
 *     would pass the check otherwise, so the connection uses the addresses of the check while they are {@linkplain UpstreamPolicy#pin pinned}.
 *     The provider is installed for the whole JVM with {@code META-INF/services}, it is the only hook that the http client of the JDK offers.
 * </p>
 */
public final class PinningResolverProvider extends InetAddressResolverProvider {

	private static volatile @Nullable InetAddressResolver builtin;

	/**
	 * The resolver of the JVM without the pinned addresses, null if this provider is not installed.<br>
	 */
	@Nullable
	static InetAddressResolver builtin() {
		return builtin;
	}

	@Override
	public InetAddressResolver get(@NonNull Configuration configuration) {
		InetAddressResolver resolver = configuration.builtinResolver();
		builtin = resolver;
		return new InetAddressResolver() {
			@Override
			public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
				InetAddress[] pinned = UpstreamPolicy.pinned(host);
				if (pinned != null) {
					int characteristics = policy.characteristics();
					InetAddress[] matching = Arrays.stream(pinned).filter(address -> address instanceof Inet4Address ? (characteristics & LookupPolicy.IPV4) != 0
						: (characteristics & LookupPolicy.IPV6) != 0).toArray(InetAddress[]::new);
					if (matching.length > 0) {
						return Arrays.stream(matching);
					}
				}
				return resolver.lookupByName(host, policy);
			}

			@Override
			public String lookupByAddress(byte[] address) throws UnknownHostException {
				return resolver.lookupByAddress(address);
			}
		};
	}

	@Override
	public String name() {
		return "upstream-pinning";
	}
}
