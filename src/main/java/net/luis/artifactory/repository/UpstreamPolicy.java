package net.luis.artifactory.repository;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.net.*;
import java.util.Locale;

/**
 * Decides which urls a remote repository may request besides its upstream and where the upstream credentials may be sent.<br>
 * <p>
 *     The metadata of an upstream links artifacts on other hosts (PyPI files on {@code files.pythonhosted.org}, crates on {@code static.crates.io}),
 *     so a remote repository follows links and redirects to other hosts. A public upstream must not be able to make the server request an internal address
 *     (server side request forgery), so a host other than the upstream host may only resolve to an internal address if the upstream host does as well.
 *     An upstream inside the network is trusted to link other internal hosts, a public one is not.
 * </p>
 */
public final class UpstreamPolicy {

	private UpstreamPolicy() {}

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

	private static InetAddress @Nullable [] resolve(@NonNull String host) {
		try {
			return InetAddress.getAllByName(host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host);
		} catch (UnknownHostException e) {
			return null;
		}
	}
}
