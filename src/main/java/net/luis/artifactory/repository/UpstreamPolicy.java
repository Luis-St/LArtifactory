package net.luis.artifactory.repository;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.net.*;
import java.net.spi.InetAddressResolver;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decides which urls a remote repository may request besides its upstream and where the upstream credentials may be sent.<br>
 * <p>
 *     The metadata of an upstream links artifacts on other hosts (PyPI files on {@code files.pythonhosted.org}, crates on {@code static.crates.io}),
 *     so a remote repository follows links and redirects to other hosts. A public upstream must not be able to make the server request an internal address
 *     (server side request forgery), so a host other than the upstream host may only resolve to an internal address if the upstream host does as well.
 *     An upstream inside the network is trusted to link other internal hosts, a public one is not.
 *     The checked addresses of a host are pinned for a minute, the {@link PinningResolverProvider} resolves the host of the connection to them,
 *     so a host can not answer the check with a public address and the connection with an internal one.
 * </p>
 */
public final class UpstreamPolicy {

	/**
	 * How long the checked addresses of a host are used for its connections, longer than a request takes to connect after its check.<br>
	 */
	private static final Duration PIN_DURATION = Duration.ofMinutes(1);
	private static final Map<String, Pin> PINS = new ConcurrentHashMap<>();
	/**
	 * Resolves a host for the check, the resolver of the JVM without the pins, replaceable by tests that simulate a DNS server.<br>
	 */
	static volatile Lookup lookup = UpstreamPolicy::lookup;

	private UpstreamPolicy() {}

	/**
	 * The addresses a host was checked with, null if it was not checked within {@link #PIN_DURATION}.<br>
	 */
	static InetAddress @Nullable [] pinned(@NonNull String host) {
		Pin pin = PINS.get(host.toLowerCase(Locale.ROOT));
		return pin == null || pin.until().isBefore(Instant.now()) ? null : pin.addresses().clone();
	}

	/**
	 * Pins the checked addresses of a host for its connections.<br>
	 */
	static void pin(@NonNull String host, InetAddress @NonNull [] addresses) {
		Instant now = Instant.now();
		PINS.values().removeIf(pin -> pin.until().isBefore(now));
		PINS.put(host.toLowerCase(Locale.ROOT), new Pin(addresses.clone(), now.plus(PIN_DURATION)));
	}

	private static InetAddress @NonNull [] lookup(@NonNull String host) throws UnknownHostException {
		InetAddressResolver builtin = PinningResolverProvider.builtin();
		if (builtin == null) {
			return InetAddress.getAllByName(host);
		}
		return builtin.lookupByName(host, InetAddressResolver.LookupPolicy.of(InetAddressResolver.LookupPolicy.IPV4 | InetAddressResolver.LookupPolicy.IPV6)).toArray(InetAddress[]::new);
	}

	/**
	 * Whether the url is an http or https url.<br>
	 */
	public static boolean isHttp(@NonNull URI uri) {
		String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
		return ("http".equals(scheme) || "https".equals(scheme)) && uri.getHost() != null;
	}

	/**
	 * Whether both urls have the same scheme, host and port, the upstream credentials are only sent to the origin of the upstream.<br>
	 */
	public static boolean sameOrigin(@NonNull URI first, @NonNull URI second) {
		if (!isHttp(first) || !isHttp(second)) {
			return false;
		}
		return first.getScheme().equalsIgnoreCase(second.getScheme()) && first.getHost().equalsIgnoreCase(second.getHost()) && port(first) == port(second);
	}

	private static int port(@NonNull URI uri) {
		if (uri.getPort() >= 0) {
			return uri.getPort();
		}
		return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
	}

	/**
	 * Whether a remote repository with the upstream may request the target, a link of its metadata or a redirect of the upstream.<br>
	 * The upstream host itself is always allowed, it was configured by an administrator.<br>
	 */
	public static boolean allows(@NonNull URI upstream, @NonNull URI target) {
		if (!isHttp(target)) {
			return false;
		}
		if (isHttp(upstream) && upstream.getHost().equalsIgnoreCase(target.getHost())) {
			return true;
		}
		InetAddress[] targetAddresses = resolve(target.getHost());
		if (targetAddresses == null) {
			return false;
		}
		InetAddress[] upstreamAddresses = isHttp(upstream) ? resolve(upstream.getHost()) : null;
		return allows(upstreamAddresses == null ? new InetAddress[0] : upstreamAddresses, targetAddresses);
	}

	/**
	 * Whether a target with the addresses may be requested for an upstream with the addresses.<br>
	 *
	 * @param upstream The addresses of the upstream host, empty if it can not be resolved
	 * @param target The addresses of the target host
	 */
	static boolean allows(@NonNull InetAddress[] upstream, @NonNull InetAddress[] target) {
		boolean internalTarget = false;
		for (InetAddress address : target) {
			internalTarget |= isInternal(address);
		}
		if (!internalTarget) {
			return target.length > 0;
		}
		for (InetAddress address : upstream) {
			if (isInternal(address)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Whether the address is not reachable from the internet: loopback, link local (including cloud metadata services), private,
	 * unique local (IPv6), carrier grade NAT, multicast or the wildcard address.<br>
	 */
	static boolean isInternal(@NonNull InetAddress address) {
		if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()) {
			return true;
		}
		byte[] bytes = address.getAddress();
		if (address instanceof Inet6Address) {
			// Unique local addresses fc00::/7, the IPv6 counterpart of the private IPv4 ranges
			return (bytes[0] & 0xFE) == 0xFC;
		}
		// Carrier grade NAT 100.64.0.0/10 and the "this network" range 0.0.0.0/8
		return ((bytes[0] & 0xFF) == 100 && (bytes[1] & 0xC0) == 64) || bytes[0] == 0;
	}

	/**
	 * Resolves a host for the check and pins the addresses for its connections, an address literal is not resolved.<br>
	 */
	private static InetAddress @Nullable [] resolve(@NonNull String host) {
		String name = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
		try {
			if (name.indexOf(':') >= 0 || name.chars().allMatch(c -> c == '.' || Character.isDigit(c))) {
				return new InetAddress[] { InetAddress.getByName(name) };
			}
			InetAddress[] addresses = lookup.resolve(name);
			if (addresses.length > 0) {
				pin(name, addresses);
			}
			return addresses;
		} catch (UnknownHostException e) {
			return null;
		}
	}

	/**
	 * Resolves a host name to its addresses.<br>
	 */
	@FunctionalInterface
	interface Lookup {

		InetAddress @NonNull [] resolve(@NonNull String host) throws UnknownHostException;
	}

	private record Pin(InetAddress @NonNull [] addresses, @NonNull Instant until) {}
}
